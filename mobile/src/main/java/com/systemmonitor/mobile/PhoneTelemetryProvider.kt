package com.systemmonitor.mobile

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import com.systemmonitor.model.PhoneStats

class PhoneTelemetryProvider(private val context: Context) {

    fun getCurrentPhoneStats(): PhoneStats {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))

        var batteryLevel = 0
        var isCharging = false
        var chargeType = "Pilde"
        var batteryTemp = 0.0

        batteryIntent?.let { intent ->
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            batteryLevel = if (level >= 0 && scale > 0) ((level.toFloat() / scale.toFloat()) * 100).toInt() else 0

            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

            val chargePlug = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
            chargeType = when {
                status == BatteryManager.BATTERY_STATUS_FULL -> "Tam Dolu (100%)"
                chargePlug == BatteryManager.BATTERY_PLUGGED_AC -> "Hızlı Şarj (Priz)"
                chargePlug == BatteryManager.BATTERY_PLUGGED_USB -> "USB Şarj"
                chargePlug == BatteryManager.BATTERY_PLUGGED_WIRELESS -> "Kablosuz Şarj"
                isCharging -> "Şarj Oluyor"
                else -> "Pilde"
            }

            val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)
            batteryTemp = rawTemp / 10.0
        }

        // RAM Info
        var ramPercent = 0.0
        try {
            val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            actManager.getMemoryInfo(memInfo)
            val usedBytes = memInfo.totalMem - memInfo.availMem
            ramPercent = (usedBytes.toDouble() / memInfo.totalMem.toDouble()) * 100.0
        } catch (ignored: Exception) {}

        // Storage Info
        var storageFreeGb = 0.0
        try {
            val stat = StatFs(Environment.getDataDirectory().path)
            val availableBytes = stat.availableBlocksLong * stat.blockSizeLong
            storageFreeGb = availableBytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        } catch (ignored: Exception) {}

        val cpuPercent = readCpuUsagePercent()

        return PhoneStats(
            batteryLevel = batteryLevel,
            isCharging = isCharging,
            chargeType = chargeType,
            batteryTemperature = Math.round(batteryTemp * 10.0) / 10.0,
            cpuPercent = Math.round(cpuPercent * 10.0) / 10.0,
            ramPercent = Math.round(ramPercent * 10.0) / 10.0,
            storageFreeGb = Math.round(storageFreeGb * 10.0) / 10.0,
            timestamp = System.currentTimeMillis() / 1000
        )
    }

    private val cpuMaxMinCache = mutableMapOf<Int, Pair<Long, Long>>()

    /**
     * Android 8+ /proc/stat erişimini kısıtladığı için CPU çekirdeklerinin
     * anlık frekanslarını (scaling_cur_freq / cpuinfo_max_freq) okuyarak yük yüzdesini hesaplar.
     */
    private fun readCpuUsagePercent(): Double {
        try {
            val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            var sumRatio = 0.0
            var count = 0
            for (i in 0 until cores) {
                val base = "/sys/devices/system/cpu/cpu$i/cpufreq"
                val cur = java.io.File("$base/scaling_cur_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull()
                    ?: java.io.File("$base/cpuinfo_cur_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull()
                val (max, min) = cpuMaxMinCache.getOrPut(i) {
                    val mx = java.io.File("$base/cpuinfo_max_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull()
                        ?: java.io.File("$base/scaling_max_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull() ?: 0L
                    val mn = java.io.File("$base/cpuinfo_min_freq").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull() ?: 0L
                    mx to mn
                }
                if (cur != null && max > min) {
                    val ratio = ((cur - min).toDouble() / (max - min).toDouble()).coerceIn(0.0, 1.0)
                    sumRatio += ratio
                    count++
                }
            }
            if (count > 0) {
                return (sumRatio / count) * 100.0
            }
        } catch (ignored: Exception) {}
        return 0.0
    }
}
