package com.ytloader.app.ui

import com.ytloader.app.R

import com.ytloader.app.str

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
        val message = if (notes.isNotBlank()) str(R.string.update_u_vas_n_n, BuildConfig.VERSION_NAME, notes)
        else str(R.string.update_u_vas_only, BuildConfig.VERSION_NAME)
        MaterialAlertDialogBuilder(a)
            .setTitle(str(R.string.settings_dostupna_versiya, rel.version))
            .setMessage(message)
            .setPositiveButton(str(R.string.update_obnovit)) { _, _ ->
                AppUpdater.downloadAndInstall(a, rel)
                // U4: разрешение на установку просим заранее, пока файл качается
                if (!AppUpdater.canInstall(a)) askInstallPermission(a)
                else android.widget.Toast.makeText(a, str(R.string.update_skachivayu_obnovlenie_ustanovka_otkroetsya), android.widget.Toast.LENGTH_LONG).show()
            }
            .setNeutralButton(str(R.string.update_propustit)) { _, _ -> AppUpdater.dismiss(rel.version) }
            .setNegativeButton(str(R.string.update_pozzhe), null)
            .show()
    }

    private fun askInstallPermission(a: AppCompatActivity) {
        if (a.isFinishing) return
        MaterialAlertDialogBuilder(a)
            .setTitle(str(R.string.update_perm_title))
            .setMessage(str(R.string.update_perm_text))
            .setPositiveButton(str(R.string.update_ready_allow)) { _, _ ->
                runCatching { a.startActivity(AppUpdater.installPermissionIntent(a)) }
            }
            .setNegativeButton(str(R.string.update_pozzhe), null)
            .show()
    }
}
