package com.ytloader.app

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/** Определяет состояние зарядки устройства для планировщика с условиями. */
internal object BatteryState {
    @Volatile
    internal var overrideChargingForTest: Boolean? = null

    fun isCharging(ctx: Context): Boolean {
        overrideChargingForTest?.let { return it }
        val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return true
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }
}
