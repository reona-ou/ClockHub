package com.reona.clockhub.ha

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.reona.clockhub.model.PhoneBatterySnapshot
import kotlin.math.roundToInt

/**
 * Reads the host phone's battery level, temperature and plug state from the sticky
 * `ACTION_BATTERY_CHANGED` broadcast without requiring any extra permissions.
 */
class AndroidBatteryReader(context: Context) {

    private val appContext = context.applicationContext

    fun read(): PhoneBatterySnapshot {
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull() ?: return PhoneBatterySnapshot()

        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)

        val percent = if (level >= 0) {
            (level * 100f / scale).roundToInt().coerceIn(0, 100)
        } else {
            null
        }
        val tempC = if (tempTenths >= 0) tempTenths / 10.0 else null

        return PhoneBatterySnapshot(
            percent = percent,
            temperatureC = tempC,
            charging = plugged != 0,
            plugged = plugged
        )
    }
}
