package com.ytloader.app

import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : AppCompatActivity() {

    /** Вариант качества: подпись + формат yt-dlp */
    private data class Quality(val label: String, val format: String, val audioOnly: Boolean = false)

    private lateinit var urlInput: TextInputEditText
    private lateinit var fetchBtn: MaterialButton
    private lateinit var pasteBtn: MaterialButton
    private lateinit var downloadBtn: MaterialButton
    private lateinit var cancelBtn: MaterialButton
    private lateinit var updateBtn: MaterialButton
    private lateinit var titleText: TextView
    private lateinit var qualityLabel: TextView
    private lateinit var qualityGroup: RadioGroup
    private lateinit var progress: LinearProgressIndicator
    private lateinit var statusText: TextView

    private var engineReady = false
    private var qualities: List<Quality> = emptyList()
    private var currentProcessId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        fetchBtn = findViewById(R.id.fetchBtn)
        pasteBtn = findViewById(R.id.pasteBtn)
        downloadBtn = findViewById(R.id.downloadBtn)
        cancelBtn = findViewById(R.id.cancelBtn)
        updateBtn = findViewById(R.id.updateBtn)
        titleText = findViewById(R.id.titleText)
        qualityLabel = findViewById(R.id.qualityLabel)
        qualityGroup = findViewById(R.id.qualityGroup)
        progress = findViewById(R.id.progress)
        statusText = findViewById(R.id.statusText)

        pasteBtn.setOnClickListener { pasteFromClipboard() }
        fetchBtn.setOnClickListener { fetchInfo() }
        downloadBtn.setOnClickListener { startDownload() }
        cancelBtn.setOnClickListener { cancelDownload() }
        updateBtn.setOnClickListener { updateEngine() }

        initEngine()
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    // ---------- Инициализация ----------

    private fun initEngine() {
        setStatus("Подготовка движка… (первый запуск может занять до минуты)")
        lifecycleScope.launch {
            val error = withContext(Dispatchers.IO) {
                try {
                    YoutubeDL.getInstance().init(applicationContext)
                    FFmpeg.getInstance().init(applicationContext)
                    null
                } catch (e: Exception) {
                    e
                }
            }
            if (error == null) {
                engineReady = true
                setStatus("Готово. Вставьте ссылку.")
                if (!urlInput.text.isNullOrBlank() && qualities.isEmpty()) fetchInfo()
            } else {
                setStatus("Ошибка запуска: ${error.message}")
            }
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = extractUrl(text) ?: return
            urlInput.setText(url)
            if (engineReady) fetchInfo()
        }
    }

    private fun extractUrl(text: String): String? =
        Regex("https?://\\S+").find(text)?.value

    private fun pasteFromClipboard() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        val url = text?.let { extractUrl(it) }
        if (url != null) urlInput.setText(url) else toast("В буфере нет ссылки")
    }

    // ---------- Получение информации о видео ----------

    private fun fetchInfo() {
        val url = urlInput.text?.toString()?.trim().orEmpty()
        if (url.isEmpty()) { toast("Вставьте ссылку"); return }
        if (!engineReady) { toast("Движок ещё запускается…"); return }

        setBusy(true)
        setStatus("Получаю информацию о видео…")
        qualityGroup.removeAllViews()
        downloadBtn.isEnabled = false

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { YoutubeDL.getInstance().getInfo(url) }
            }
            setBusy(false)
            result.onSuccess { info ->
                val title = (info.title as String?) ?: "Видео"
                val formats = (info.formats as List<*>?) ?: emptyList<Any>()

                // Собираем все доступные высоты (1080, 720, 480…)
                val heights = formats.mapNotNull { f ->
                    val h = ((f as? com.yausername.youtubedl_android.mapper.VideoFormat)?.height as Int?) ?: 0
                    if (h > 0) h else null
                }.distinct().sortedDescending()

                val list = mutableListOf<Quality>()
                heights.forEach { h ->
                    list += Quality(
                        label = "${h}p" + qualityHint(h),
                        format = "bv*[height<=$h][ext=mp4]+ba[ext=m4a]/bv*[height<=$h]+ba/b[height<=$h]/b"
                    )
                }
                if (list.isEmpty()) {
                    list += Quality("Лучшее доступное", "bv*+ba/b")
                }
                list += Quality("Только звук (M4A)", "ba[ext=m4a]/ba", audioOnly = true)
                list += Quality("Только звук (MP3)", "ba/b", audioOnly = true)

                qualities = list
                showQualities(title)
                setStatus("Выберите качество и нажмите «Скачать»")
            }.onFailure {
                setStatus("Не удалось получить видео: ${it.message?.take(300)}\n\nПопробуйте «Обновить движок yt-dlp».")
            }
        }
    }

    private fun qualityHint(h: Int) = when {
        h >= 2160 -> "  · 4K"
        h >= 1440 -> "  · 2K"
        h >= 1080 -> "  · Full HD"
        h >= 720 -> "  · HD"
        else -> ""
    }

    private fun showQualities(title: String) {
        titleText.text = title
        titleText.visibility = View.VISIBLE
        qualityLabel.visibility = View.VISIBLE
        qualityGroup.removeAllViews()
        qualities.forEachIndexed { i, q ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = q.label
                textSize = 16f
                setTextColor(0xFFFFFFFF.toInt())
                tag = i
            }
            qualityGroup.addView(rb)
            // по умолчанию выбираем 720p или ближайшее ниже
            if (i == 0) rb.isChecked = true
        }
        qualities.indexOfFirst { it.label.startsWith("720p") }.takeIf { it >= 0 }?.let {
            (qualityGroup.getChildAt(it) as RadioButton).isChecked = true
        }
        downloadBtn.isEnabled = true
    }

    // ---------- Скачивание ----------

    private fun startDownload() {
        val url = urlInput.text?.toString()?.trim().orEmpty()
        val checked = qualityGroup.findViewById<RadioButton>(qualityGroup.checkedRadioButtonId) ?: return
        val q = qualities[checked.tag as Int]
        val isMp3 = q.label.contains("MP3")

        val tmpDir = File(cacheDir, "dl").apply { deleteRecursively(); mkdirs() }
        val request = YoutubeDLRequest(url).apply {
            addOption("-f", q.format)
            addOption("-o", tmpDir.absolutePath + "/%(title).150B.%(ext)s")
            addOption("--no-playlist")
            addOption("--no-mtime")
            if (!q.audioOnly) addOption("--merge-output-format", "mp4")
            if (isMp3) {
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "0")
            }
        }

        val pid = UUID.randomUUID().toString()
        currentProcessId = pid
        setDownloading(true)
        setStatus("Начинаю загрузку…")
        progress.isIndeterminate = true

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    YoutubeDL.getInstance().execute(request, processId = pid, callback = { p: Float, eta: Long, _: String ->
                        runOnUiThread {
                            if (p > 0f) {
                                progress.isIndeterminate = false
                                progress.setProgressCompat(p.toInt(), true)
                                setStatus("Загрузка: ${"%.1f".format(p)}%   осталось ~${formatEta(eta)}")
                            }
                        }
                    })
                    val file = tmpDir.listFiles()
                        ?.filter { it.isFile && !it.name.endsWith(".part") }
                        ?.maxByOrNull { it.length() }
                        ?: error("Файл не найден после загрузки")
                    setStatusAsync("Сохраняю в «Загрузки»…")
                    val saved = saveToDownloads(file)
                    tmpDir.deleteRecursively()
                    saved
                }
            }
            currentProcessId = null
            setDownloading(false)
            result.onSuccess { path ->
                progress.setProgressCompat(100, true)
                setStatus("✅ Готово!\nСохранено: $path")
                toast("Видео сохранено")
            }.onFailure {
                setStatus("Ошибка: ${it.message?.take(300)}")
            }
        }
    }

    private fun cancelDownload() {
        currentProcessId?.let { YoutubeDL.getInstance().destroyProcessById(it) }
        currentProcessId = null
        setDownloading(false)
        setStatus("Загрузка отменена")
    }

    /** Копирует файл в Download/YTLoader (видно в галерее и файловом менеджере). */
    private fun saveToDownloads(src: File): String {
        val ext = src.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val folder = "YTLoader"

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, src.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: error("Не удалось создать файл")
            contentResolver.openOutputStream(uri)!!.use { out -> src.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
            "Download/$folder/${src.name}"
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), folder)
            dir.mkdirs()
            val dst = File(dir, src.name)
            src.copyTo(dst, overwrite = true)
            dst.absolutePath
        }
    }

    // ---------- Обновление yt-dlp ----------

    private fun updateEngine() {
        if (!engineReady) { toast("Движок ещё запускается…"); return }
        updateBtn.isEnabled = false
        setStatus("Обновляю yt-dlp…")
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching { YoutubeDL.getInstance().updateYoutubeDL(applicationContext) }
            }
            updateBtn.isEnabled = true
            r.onSuccess { setStatus("yt-dlp: ${it?.name ?: "готово"}") }
                .onFailure { setStatus("Ошибка обновления: ${it.message}") }
        }
    }

    // ---------- UI-помощники ----------

    private fun setBusy(busy: Boolean) {
        fetchBtn.isEnabled = !busy
        progress.visibility = if (busy) View.VISIBLE else View.GONE
        progress.isIndeterminate = true
    }

    private fun setDownloading(active: Boolean) {
        downloadBtn.isEnabled = !active
        fetchBtn.isEnabled = !active
        cancelBtn.visibility = if (active) View.VISIBLE else View.GONE
        progress.visibility = View.VISIBLE
        for (i in 0 until qualityGroup.childCount) qualityGroup.getChildAt(i).isEnabled = !active
    }

    private fun formatEta(sec: Long): String =
        if (sec <= 0) "—" else if (sec < 60) "${sec} с" else "${sec / 60} мин ${sec % 60} с"

    private fun setStatus(s: String) { statusText.text = s }
    private fun setStatusAsync(s: String) = runOnUiThread { setStatus(s) }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
