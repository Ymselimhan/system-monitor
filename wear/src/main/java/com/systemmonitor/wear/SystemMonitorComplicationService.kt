package com.systemmonitor.wear

import android.app.PendingIntent
import android.content.Intent
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Saat kadranı (Watch Face) komplikasyonu:
 * Kadran üzerindeki küçük yuvarlak/uzun alanlarda PC CPU % ve Sıcaklığını gösterir.
 */
class SystemMonitorComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        return createComplicationData(type, cpuPct = 24, cpuTemp = 52, phoneBatt = 85)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        if (System.currentTimeMillis() / 1000 - WearDataRepository.pcStats.value.timestamp > 10) {
            withContext(Dispatchers.IO) {
                runCatching { WifiPcPoller.getInstance(applicationContext).fetchImmediate(triggerAlerts = false) }
            }
        }
        val pc = WearDataRepository.pcStats.value
        val ph = WearDataRepository.phoneStats.value
        return createComplicationData(
            type = request.complicationType,
            cpuPct = pc.cpuPercent.toInt(),
            cpuTemp = pc.cpuTemp.toInt(),
            phoneBatt = ph.batteryLevel
        )
    }

    private fun createComplicationData(
        type: ComplicationType,
        cpuPct: Int,
        cpuTemp: Int,
        phoneBatt: Int
    ): ComplicationData? {
        val tapIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val shortTitle = PlainComplicationText.Builder("${cpuTemp}°C").build()
        val shortText = PlainComplicationText.Builder("${cpuPct}%").build()
        val desc = PlainComplicationText.Builder("PC CPU ${cpuPct}% ${cpuTemp}°C").build()

        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = shortText,
                contentDescription = desc
            )
                .setTitle(shortTitle)
                .setTapAction(tapIntent)
                .build()

            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = cpuPct.toFloat().coerceIn(0f, 100f),
                min = 0f,
                max = 100f,
                contentDescription = desc
            )
                .setText(shortText)
                .setTitle(shortTitle)
                .setTapAction(tapIntent)
                .build()

            ComplicationType.LONG_TEXT -> LongTextComplicationData.Builder(
                text = PlainComplicationText.Builder("PC ${cpuPct}% (${cpuTemp}°C) • 📱${phoneBatt}%").build(),
                contentDescription = desc
            )
                .setTapAction(tapIntent)
                .build()

            else -> null
        }
    }
}
