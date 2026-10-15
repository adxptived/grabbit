package com.ytloader.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.ytloader.app.ui.MainActivity

/** Плитка в шторке: открыть Grabbit и сразу взять ссылку из буфера обмена. */
class PasteTileService : TileService() {

    override fun onStartListening() {
        qsTile?.apply {
            state = Tile.STATE_INACTIVE
            label = str(R.string.tile_skachat_ssylku)
            updateTile()
        }
    }

    override fun onClick() {
        // буфер обмена можно прочитать только из открытого окна — его читает MainActivity
        val intent = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_PASTE, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(this, 51, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
