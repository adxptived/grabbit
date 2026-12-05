package com.ytloader.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract as Docs
import java.io.IOException

/** Потеря доступа не должна незаметно менять выбранное пользователем назначение. */
internal class DestinationFailure(cause: Throwable? = null) : IOException(str(R.string.audit_folder_no_access), cause)

internal object SaverSaf {
    data class Entry(val id: String, val name: String, val mime: String)

    fun isDestinationError(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.any { it is DestinationFailure }

    fun childUri(tree: Uri, id: String): Uri = Docs.buildDocumentUriUsingTree(tree, id)

    /** Совпадение с обычным файлом — ошибка, а не создание «Папка (1)». */
    fun folder(entries: List<Entry>, name: String): Entry? {
        val found = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return null
        if (found.mime != Docs.Document.MIME_TYPE_DIR) throw DestinationFailure()
        return found
    }

    fun requireCreated(uri: Uri?): Uri = uri ?: throw DestinationFailure()

    private fun children(ctx: Context, tree: Uri, dir: Uri): List<Entry> {
        val uri = Docs.buildChildDocumentsUriUsingTree(tree, Docs.getDocumentId(dir))
        val cursor = ctx.contentResolver.query(uri, arrayOf(Docs.Document.COLUMN_DOCUMENT_ID,
            Docs.Document.COLUMN_DISPLAY_NAME, Docs.Document.COLUMN_MIME_TYPE), null, null, null)
            ?: throw DestinationFailure()
        return cursor.use { c ->
            buildList { while (c.moveToNext()) add(Entry(c.getString(0), c.getString(1), c.getString(2))) }
        }
    }

    /** Не оборачиваем child URI в fromTreeUri: documentfile 1.0.1 возвращает корень дерева. */
    fun directory(ctx: Context, tree: Uri, path: List<String>): Uri {
        var dir = childUri(tree, Docs.getTreeDocumentId(tree))
        for (part in path) {
            val entry = folder(children(ctx, tree, dir), part)
            dir = if (entry != null) childUri(tree, entry.id) else {
                requireCreated(Docs.createDocument(ctx.contentResolver, dir, Docs.Document.MIME_TYPE_DIR, part))
            }
        }
        return dir
    }

    fun create(ctx: Context, tree: Uri, dir: Uri, name: String, mime: String): Uri {
        val unique = SaverNames.unique(name, children(ctx, tree, dir).map { it.name }.toSet())
        return requireCreated(Docs.createDocument(ctx.contentResolver, dir, mime, unique))
    }
}
