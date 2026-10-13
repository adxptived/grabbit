package com.ytloader.app.ui

import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.AppUpdater
import com.ytloader.app.BuildConfig
import com.ytloader.app.Prefs

/** Диалог «Доступна новая версия» со списком изменений. */
object UpdateDialog {
    fun show(a: AppCompatActivity, rel: AppUpdater.Release) {
        if (a.isFinishing) return
        val notes = rel.notes.lines()
            .filter { it.isNotBlank() }
            .take(12)
            .joinToString("\n") { it.replace("**", "").replace(Regex("^[-*]\\s*"), "• ") }
        MaterialAlertDialogBuilder(a)
            .setTitle("Доступна версия ${rel.version}")
            .setMessage("У вас ${BuildConfig.VERSION_NAME}.\n\n$notes")
            .setPositiveButton("Обновить") { _, _ ->
                AppUpdater.downloadAndInstall(a, rel)
                android.widget.Toast.makeText(a, "Скачиваю обновление — установка откроется автоматически", android.widget.Toast.LENGTH_LONG).show()
            }
            .setNeutralButton("Пропустить") { _, _ -> Prefs.skippedVersion = rel.version }
            .setNegativeButton("Позже", null)
            .show()
    }
}
