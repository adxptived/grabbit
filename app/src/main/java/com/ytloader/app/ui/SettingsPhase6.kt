package com.ytloader.app.ui

import android.net.Uri
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.AccountProfiles
import com.ytloader.app.Engine
import com.ytloader.app.Prefs
import com.ytloader.app.QualityRules
import com.ytloader.app.R
import com.ytloader.app.SettingsBackup
import com.ytloader.app.str
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Обработчики новых настроек Фазы 6 (правила, аккаунты сайтов, откат yt-dlp, бэкап настроек). */
internal fun SettingsFragment.bindPhase6Preferences(
    exportSettings: () -> Unit,
    importSettings: () -> Unit,
) {
    findPreference<Preference>("quality_rules")?.setOnPreferenceClickListener {
        if (!parentFragmentManager.isStateSaved && parentFragmentManager.findFragmentByTag("quality_rules_sheet") == null) {
            QualityRulesSheet().apply { onChanged = { refreshQualityRulesSummary() } }
                .show(parentFragmentManager, "quality_rules_sheet")
        }
        true
    }
    findPreference<Preference>("account_profiles")?.setOnPreferenceClickListener {
        if (!parentFragmentManager.isStateSaved && parentFragmentManager.findFragmentByTag("account_profiles_sheet") == null) {
            AccountProfilesSheet().apply { onChanged = { refreshAccountProfilesSummary() } }
                .show(parentFragmentManager, "account_profiles_sheet")
        }
        true
    }
    findPreference<Preference>("ytdlp_rollback")?.setOnPreferenceClickListener {
        confirmEngineRollback()
        true
    }
    findPreference<Preference>("settings_export")?.setOnPreferenceClickListener {
        exportSettings()
        true
    }
    findPreference<Preference>("settings_import")?.setOnPreferenceClickListener {
        importSettings()
        true
    }
}

internal fun SettingsFragment.refreshPhase6Summaries() {
    refreshQualityRulesSummary()
    refreshAccountProfilesSummary()
    refreshRollbackSummary()
}

internal fun SettingsFragment.refreshQualityRulesSummary() {
    val n = QualityRules.parse().count { it.enabled }
    findPreference<Preference>("quality_rules")?.summary = if (n > 0) {
        resources.getQuantityString(R.plurals.rules_summary_count, n, n)
    } else {
        str(R.string.rules_summary_none)
    }
}

internal fun SettingsFragment.refreshAccountProfilesSummary() {
    val ctx = context ?: return
    val n = AccountProfiles.list(ctx).size
    findPreference<Preference>("account_profiles")?.summary = if (n > 0) {
        resources.getQuantityString(R.plurals.acc_profiles_summary_count, n, n)
    } else {
        str(R.string.acc_profiles_summary_none)
    }
}

internal fun SettingsFragment.refreshRollbackSummary() {
    val ctx = context ?: return
    val pref = findPreference<Preference>("ytdlp_rollback") ?: return
    val can = Engine.canRollback(ctx)
    pref.isEnabled = can
    pref.summary = if (can) str(R.string.pref_ytdlp_rollback_ready, Engine.backupVersion())
    else str(R.string.pref_ytdlp_rollback_none)
}

private fun SettingsFragment.confirmEngineRollback() {
    val ctx = requireContext()
    if (!Engine.canRollback(ctx)) {
        Toast.makeText(ctx, str(R.string.engine_rollback_no_backup), Toast.LENGTH_SHORT).show()
        return
    }
    val backupVer = Engine.backupVersion()
    MaterialAlertDialogBuilder(ctx)
        .setTitle(str(R.string.pref_ytdlp_rollback))
        .setMessage(str(R.string.pref_ytdlp_rollback_confirm, backupVer))
        .setPositiveButton(str(R.string.pref_ytdlp_rollback)) { _, _ -> runEngineRollback() }
        .setNegativeButton(str(R.string.dl_otmena), null)
        .show()
}

private fun SettingsFragment.runEngineRollback() {
    val ctx = context ?: return
    val app = ctx.applicationContext
    lifecycleScope.launch {
        val res = withContext(Dispatchers.IO) { runCatching { Engine.rollback(app) } }
        val activeCtx = context ?: return@launch
        if (!isAdded) return@launch
        res.onSuccess { ver ->
            Toast.makeText(activeCtx, str(R.string.engine_rollback_done, ver), Toast.LENGTH_SHORT).show()
            findPreference<Preference>("update_now")?.summary =
                str(R.string.settings_tekuschaya_versiya_yt_dlp, ver)
        }.onFailure { err ->
            Toast.makeText(activeCtx, err.message ?: str(R.string.engine_rollback_corrupt), Toast.LENGTH_LONG).show()
        }
        refreshRollbackSummary()
    }
}

internal fun SettingsFragment.performSettingsExport(uri: Uri) {
    val app = context?.applicationContext ?: return
    lifecycleScope.launch {
        val count = withContext(Dispatchers.IO) {
            val json = SettingsBackup.exportJson(Prefs.sharedPrefs())
            app.contentResolver.openOutputStream(uri)?.use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
            }
            SettingsBackup.parsePayload(json)?.length() ?: 0
        }
        val activeCtx = context ?: return@launch
        if (!isAdded) return@launch
        val cnt = resources.getQuantityString(R.plurals.backup_keys_count, count, count)
        Toast.makeText(activeCtx, str(R.string.backup_exported, cnt), Toast.LENGTH_SHORT).show()
    }
}

internal fun SettingsFragment.performSettingsImportPreview(uri: Uri) {
    val app = context?.applicationContext ?: return
    lifecycleScope.launch {
        val raw = withContext(Dispatchers.IO) {
            runCatching {
                app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
            }.getOrNull()
        } ?: return@launch
        val activeCtx = context ?: return@launch
        if (!isAdded) return@launch
        val diffs = SettingsBackup.parseAndDiff(raw, Prefs.sharedPrefs())
        if (diffs.isEmpty()) {
            Toast.makeText(activeCtx, str(R.string.backup_no_changes), Toast.LENGTH_SHORT).show()
            return@launch
        }
        val preview = diffs.take(15).joinToString("\n") { d ->
            "• ${d.key}: ${d.oldValue.take(24)} → ${d.newValue.take(24)}"
        }
        val cnt = resources.getQuantityString(R.plurals.backup_keys_count, diffs.size, diffs.size)
        MaterialAlertDialogBuilder(activeCtx)
            .setTitle(str(R.string.backup_diff_title, cnt))
            .setMessage(preview)
            .setPositiveButton(str(R.string.backup_apply_btn)) { _, _ ->
                val applied = SettingsBackup.applyImport(raw, Prefs.sharedPrefs())
                val appliedText = resources.getQuantityString(R.plurals.backup_keys_count, applied, applied)
                Toast.makeText(activeCtx, str(R.string.backup_applied, appliedText), Toast.LENGTH_SHORT).show()
                refreshPhase6Summaries()
            }
            .setNegativeButton(str(R.string.dl_otmena), null)
            .show()
    }
}
