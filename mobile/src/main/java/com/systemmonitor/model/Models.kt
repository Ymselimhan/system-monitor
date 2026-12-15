package com.systemmonitor.model

data class PcStats(
    val hostname: String = "PC",
    val cpuPercent: Double = 0.0,
    val cpuTemp: Double = 0.0,
    val cpuCores: Int = 0,
    val cpuHistory: List<Float> = emptyList(),
    val ramPercent: Double = 0.0,
    val ramUsedGb: Double = 0.0,
    val ramTotalGb: Double = 0.0,
    val gpuAvailable: Boolean = false,
    val gpuPercent: Double = 0.0,
    val gpuTemp: Double = 0.0,
    val gpus: List<GpuInfo> = emptyList(),
    val netDownMbps: Double = 0.0,
    val netUpMbps: Double = 0.0,
    val diskPercent: Double = 0.0,
    val diskFreeGb: Double = 0.0,
    val topProcesses: List<ProcessInfo> = emptyList(),
    val timestamp: Long = System.currentTimeMillis() / 1000
)

/** Tek bir ekran kartı (hibrit sistemlerde birden fazla olabilir). */
data class GpuInfo(
    val name: String = "GPU",
    val kind: String = "discrete",   // "discrete" | "integrated"
    val percent: Double = 0.0,
    val temp: Double = 0.0,
    val vramUsedMb: Double = 0.0,
    val vramTotalMb: Double = 0.0,
    val sleeping: Boolean = false
)

/** En çok kaynak tüketen süreç. */
data class ProcessInfo(
    val pid: Int,
    val name: String,
    val cpuPercent: Double,
    val memPercent: Double
)

data class PhoneStats(
    val batteryLevel: Int = 0,
    val isCharging: Boolean = false,
    val chargeType: String = "Battery",
    val batteryTemperature: Double = 0.0,
    val cpuPercent: Double = 0.0,
    val ramPercent: Double = 0.0,
    val storageFreeGb: Double = 0.0,
    val timestamp: Long = System.currentTimeMillis() / 1000
)

data class BuildEvent(
    val command: String = "",
    val durationSeconds: Long = 0,
    val exitCode: Int = 0,
    val status: String = "success",
    val timestamp: Long = System.currentTimeMillis() / 1000,
    val message: String = ""
)
