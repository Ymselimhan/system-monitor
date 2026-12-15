package com.systemmonitor.wear

import android.content.ComponentName
import android.content.Context
import androidx.wear.tiles.TileService
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import com.systemmonitor.wear.model.BuildEvent
import com.systemmonitor.wear.model.PcStats
import com.systemmonitor.wear.model.PhoneStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

object WearDataRepository {

    private val _pcStats = MutableStateFlow(PcStats())
    val pcStats: StateFlow<PcStats> = _pcStats

    private val _phoneStats = MutableStateFlow(PhoneStats())
    val phoneStats: StateFlow<PhoneStats> = _phoneStats

    private val _lastBuild = MutableStateFlow<BuildEvent?>(null)
    val lastBuild: StateFlow<BuildEvent?> = _lastBuild

    /** Aktif bağlantı açıklaması (ör. "Wi-Fi • 192.168.1.111"), bağlantı yoksa null. */
    private val _connection = MutableStateFlow<String?>(null)
    val connection: StateFlow<String?> = _connection

    fun setConnection(value: String?) {
        _connection.value = value
    }

    private var lastSurfaceUpdateMs = 0L
    private var lastAlertedBuildKey: String? = null

    @Synchronized
    fun shouldAlertBuild(event: BuildEvent): Boolean {
        if (event.timestamp <= 0L) return false
        val key = "${event.timestamp}:${event.command}:${event.status}"
        if (key == lastAlertedBuildKey) return false
        lastAlertedBuildKey = key
        return true
    }

    fun updatePcStats(context: Context, stats: PcStats) {
        _pcStats.value = stats
        requestTileAndComplicationUpdateThrottled(context)
    }

    fun updatePhoneStats(context: Context, stats: PhoneStats) {
        _phoneStats.value = stats
        requestTileAndComplicationUpdateThrottled(context)
    }

    fun updateBuildEvent(context: Context, event: BuildEvent) {
        _lastBuild.value = event
        requestTileAndComplicationUpdate(context)
    }

    private fun requestTileAndComplicationUpdateThrottled(context: Context) {
        val now = System.currentTimeMillis()
        if (now - lastSurfaceUpdateMs >= 30_000L) {
            lastSurfaceUpdateMs = now
            requestTileAndComplicationUpdate(context)
        }
    }

    private fun requestTileAndComplicationUpdate(context: Context) {
        try {
            TileService.getUpdater(context).requestUpdate(SystemMonitorTileService::class.java)
        } catch (ignored: Exception) {}
        try {
            ComplicationDataSourceUpdateRequester.create(
                context,
                ComponentName(context, SystemMonitorComplicationService::class.java)
            ).requestUpdateAll()
        } catch (ignored: Exception) {}
    }
}
