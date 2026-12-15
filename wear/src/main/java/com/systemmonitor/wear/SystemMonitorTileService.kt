package com.systemmonitor.wear

import android.content.Context
import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders.*
import androidx.wear.protolayout.ModifiersBuilders.*
import androidx.wear.protolayout.ResourceBuilders.Resources
import androidx.wear.protolayout.TimelineBuilders.Timeline
import androidx.wear.protolayout.TimelineBuilders.TimelineEntry
import androidx.wear.tiles.RequestBuilders.ResourcesRequest
import androidx.wear.tiles.RequestBuilders.TileRequest
import androidx.wear.tiles.TileBuilders.Tile
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import java.util.concurrent.Executors

class SystemMonitorTileService : TileService() {

    companion object {
        private val bgExecutor = Executors.newSingleThreadExecutor()
    }

    override fun onTileRequest(requestParams: TileRequest): ListenableFuture<Tile> {
        return Futures.submit<Tile>({
            if (System.currentTimeMillis() / 1000 - WearDataRepository.pcStats.value.timestamp > 10) {
                runCatching { WifiPcPoller.getInstance(applicationContext).fetchImmediate(triggerAlerts = false) }
            }
            val pcStats = WearDataRepository.pcStats.value
            val phoneStats = WearDataRepository.phoneStats.value

            val timelineEntry = TimelineEntry.Builder()
                .setLayout(
                    Layout.Builder()
                        .setRoot(buildTileLayout(this, pcStats.cpuPercent, pcStats.cpuTemp, pcStats.ramPercent, phoneStats.batteryLevel, phoneStats.isCharging))
                        .build()
                )
                .build()

            Tile.Builder()
                .setResourcesVersion("1")
                .setTileTimeline(Timeline.Builder().addTimelineEntry(timelineEntry).build())
                .setFreshnessIntervalMillis(15000)
                .build()
        }, bgExecutor)
    }

    override fun onTileResourcesRequest(requestParams: ResourcesRequest): ListenableFuture<Resources> {
        return Futures.immediateFuture(Resources.Builder().setVersion("1").build())
    }

    private fun buildTileLayout(
        context: Context,
        cpuPercent: Double,
        cpuTemp: Double,
        ramPercent: Double,
        phoneBattery: Int,
        phoneCharging: Boolean
    ): LayoutElement {
        val clickAction = Clickable.Builder()
            .setOnClick(
                ActionBuilders.LaunchAction.Builder()
                    .setAndroidActivity(
                        ActionBuilders.AndroidActivity.Builder()
                            .setPackageName(context.packageName)
                            .setClassName("${context.packageName}.MainActivity")
                            .build()
                    )
                    .build()
            )
            .build()

        val column = Column.Builder()
            .setWidth(wrap())
            .setHeight(wrap())
            .setHorizontalAlignment(HORIZONTAL_ALIGN_CENTER)
            .setModifiers(Modifiers.Builder().setClickable(clickAction).build())

        // Top PC Title
        column.addContent(
            Text.Builder()
                .setText("🖥️ CachyOS PC")
                .setFontStyle(FontStyle.Builder().setSize(sp(11f)).setColor(argb(0xFF00F0FF.toInt())).build())
                .build()
        )

        // PC CPU & Temp
        column.addContent(
            Text.Builder()
                .setText("${cpuPercent.toInt()}% CPU • ${cpuTemp.toInt()}°C")
                .setFontStyle(FontStyle.Builder().setSize(sp(16f)).setWeight(FONT_WEIGHT_BOLD).setColor(argb(0xFFFFFFFF.toInt())).build())
                .build()
        )

        // PC RAM
        column.addContent(
            Text.Builder()
                .setText("RAM: ${ramPercent.toInt()}%")
                .setFontStyle(FontStyle.Builder().setSize(sp(12f)).setColor(argb(0xFFC084FC.toInt())).build())
                .build()
        )

        column.addContent(Spacer.Builder().setHeight(dp(6f)).build())

        // Bottom Phone Battery
        val chargeSymbol = if (phoneCharging) "⚡" else "🔋"
        column.addContent(
            Text.Builder()
                .setText("📱 S21 FE: $phoneBattery% $chargeSymbol")
                .setFontStyle(FontStyle.Builder().setSize(sp(14f)).setWeight(FONT_WEIGHT_BOLD).setColor(argb(0xFF38BDF8.toInt())).build())
                .build()
        )

        return Box.Builder()
            .setWidth(wrap())
            .setHeight(wrap())
            .setHorizontalAlignment(HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(VERTICAL_ALIGN_CENTER)
            .addContent(column.build())
            .build()
    }
}
