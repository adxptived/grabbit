package com.ytloader.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.ytloader.app.Prefs
import com.ytloader.app.R
import com.ytloader.app.str

/**
 * Общий координатор разрешения на уведомления (U-09):
 * объяснение → системный запрос → фиксация ответа строго в callback → при отказе ссылка в настройки.
 */
internal class NotificationPermissionCoordinator(
    private val activity: ComponentActivity,
    private val onDeniedNotice: (message: String, actionLabel: String, openSettings: () -> Unit) -> Unit,
) {
    private var declinedThisSession = false

    private val launcher = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Prefs.notifAsked = true
        if (!granted && !activity.isFinishing && !activity.isDestroyed) {
            onDeniedNotice(
                str(R.string.notif_denied_settings),
                str(R.string.notif_action_settings),
                ::openNotificationSettings,
            )
        }
    }

    fun isGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    /** Спросить с пояснением при старте загрузки (один раз), либо напомнить о настройках при расписании. */
    fun requestIfNeeded(explicitSchedule: Boolean = false) {
        if (Build.VERSION.SDK_INT < 33 || activity.isFinishing || activity.isDestroyed) return
        if (isGranted()) return
        if (!Prefs.notifAsked && !declinedThisSession) {
            showRationale()
            return
        }
        if (explicitSchedule) {
            onDeniedNotice(
                str(R.string.notif_denied_settings),
                str(R.string.notif_action_settings),
                ::openNotificationSettings,
            )
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun showRationale() {
        MaterialAlertDialogBuilder(activity)
            .setIcon(R.drawable.ic_notify)
            .setTitle(str(R.string.notif_ask_title))
            .setMessage(str(R.string.notif_ask_text))
            .setPositiveButton(str(R.string.notif_ask_ok)) { _, _ ->
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            .setNegativeButton(str(R.string.notif_ask_no)) { _, _ ->
                declinedThisSession = true
            }
            .setOnCancelListener {
                declinedThisSession = true
            }
            .show()
    }

    fun openNotificationSettings() {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
        }
        runCatching { activity.startActivity(intent) }
    }
}
