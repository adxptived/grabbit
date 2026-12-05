package com.ytloader.app

import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import java.io.File
import java.security.MessageDigest

/** Private, cross-launch cache of subscription metadata and the actual avatar image. */
internal class SubscriptionPreviewCache(private val context: Context) {
    private val directory = File(context.filesDir, "subscription_avatars")
    private val metadata = context.getSharedPreferences("subscription_previews", Context.MODE_PRIVATE)

    data class Preview(val title: String?, val avatar: File?)

    fun read(url: String): Preview = Preview(
        metadata.getString("title:$url", null),
        avatarFile(url).takeIf { it.isFile && it.length() > 0 },
    )

    /** Called off the main thread. A cache hit does not request the page or its image. */
    suspend fun fill(url: String): Preview {
        val cached = read(url)
        if (cached.avatar != null) return cached
        val page = if (metadata.contains("image:$url")) null else PageImages.fetch(url)
        val title = page?.title ?: cached.title
        val imageUrl = page?.images?.firstOrNull() ?: metadata.getString("image:$url", null)
        metadata.edit().putString("title:$url", title).putString("image:$url", imageUrl).apply()
        if (imageUrl == null) return cached.copy(title = title)
        val result = context.imageLoader.execute(
            ImageRequest.Builder(context).data(imageUrl).size(160).allowHardware(false).build(),
        ) as? SuccessResult ?: return cached.copy(title = title)
        val bitmap = result.drawable.toBitmap(160, 160)
        val file = avatarFile(url)
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            atomic.finishWrite(output)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
        return Preview(title, file)
    }

    fun remove(url: String) {
        AtomicFile(avatarFile(url)).delete()
        metadata.edit().remove("title:$url").remove("image:$url").apply()
    }

    private fun avatarFile(url: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return File(directory, "$key.png")
    }
}
