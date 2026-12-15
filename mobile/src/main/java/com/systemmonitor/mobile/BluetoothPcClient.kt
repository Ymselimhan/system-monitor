package com.systemmonitor.mobile

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.util.Log
import com.systemmonitor.model.BuildEvent
import com.systemmonitor.model.PcStats
import com.systemmonitor.model.PhoneStats
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID

class BluetoothPcClient(
    private val onPcStatsReceived: (PcStats) -> Unit,
    private val onBuildEventReceived: (BuildEvent) -> Unit
) {
    companion object {
        private const val TAG = "BluetoothPcClient"
        val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }

    private val bluetoothAdapter: BluetoothAdapter? = BluetoothAdapter.getDefaultAdapter()
    private var socket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected

    private val _targetDeviceName = MutableStateFlow<String?>(null)
    val targetDeviceName: StateFlow<String?> = _targetDeviceName

    private var workerScope: CoroutineScope? = null
    private var isRunning = false

    @SuppressLint("MissingPermission")
    fun getPairedPcDevices(): List<BluetoothDevice> {
        val adapter = bluetoothAdapter ?: return emptyList()
        return try {
            adapter.bondedDevices.filter { device ->
                val name = device.name?.lowercase() ?: ""
                name.contains("cachyos") || name.contains("linux") || name.contains("pc") || name.contains("desktop") || name.contains("yms")
            }.ifEmpty {
                adapter.bondedDevices.toList()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error reading bonded devices", e)
            emptyList()
        }
    }

    fun startConnecting(device: BluetoothDevice) {
        stopConnecting()
        isRunning = true
        _targetDeviceName.value = try { device.name } catch (e: SecurityException) { "PC" }
        workerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        workerScope?.launch {
            connectionLoop(device)
        }
    }

    fun stopConnecting() {
        isRunning = false
        workerScope?.cancel()
        workerScope = null
        closeSocket()
        _isConnected.value = false
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectionLoop(device: BluetoothDevice) {
        while (isRunning) {
            try {
                Log.d(TAG, "Attempting Bluetooth connection to ${device.name}...")
                val newSocket = try {
                    device.createRfcommSocketToServiceRecord(SPP_UUID)
                } catch (e: Exception) {
                    // Fallback to channel 4 reflection if standard SPP fails
                    val method = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    method.invoke(device, 4) as BluetoothSocket
                }

                bluetoothAdapter?.cancelDiscovery()
                newSocket.connect()

                socket = newSocket
                outputStream = newSocket.outputStream
                _isConnected.value = true
                Log.d(TAG, "Connected to PC Bluetooth!")

                val reader = BufferedReader(InputStreamReader(newSocket.inputStream))
                while (isRunning && newSocket.isConnected) {
                    val line = reader.readLine() ?: break
                    parseJsonLine(line)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Bluetooth connection failed/dropped: ${e.message}")
            } finally {
                _isConnected.value = false
                closeSocket()
            }

            if (isRunning) {
                delay(3000) // Wait before auto-reconnect
            }
        }
    }

    private fun parseJsonLine(line: String) {
        try {
            val json = JSONObject(line.trim())
            when (json.optString("type")) {
                "pc_stats" -> {
                    val stats = PcStats(
                        hostname = json.optString("hostname", "Linux PC"),
                        cpuPercent = json.optDouble("cpu_percent", 0.0),
                        cpuTemp = json.optDouble("cpu_temp", 0.0),
                        cpuCores = json.optInt("cpu_cores", 0),
                        ramPercent = json.optDouble("ram_percent", 0.0),
                        ramUsedGb = json.optDouble("ram_used_gb", 0.0),
                        ramTotalGb = json.optDouble("ram_total_gb", 0.0),
                        gpuAvailable = json.optBoolean("gpu_available", false),
                        gpuPercent = json.optDouble("gpu_percent", 0.0),
                        gpuTemp = json.optDouble("gpu_temp", 0.0),
                        timestamp = json.optLong("timestamp", System.currentTimeMillis() / 1000)
                    )
                    onPcStatsReceived(stats)
                }
                "build_event" -> {
                    val event = BuildEvent(
                        command = json.optString("command", ""),
                        durationSeconds = json.optLong("duration_seconds", 0),
                        exitCode = json.optInt("exit_code", 0),
                        status = json.optString("status", "success"),
                        timestamp = json.optLong("timestamp", System.currentTimeMillis() / 1000),
                        message = json.optString("message", "")
                    )
                    onBuildEventReceived(event)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing incoming JSON: $line", e)
        }
    }

    fun sendPhoneStatsToPc(phoneStats: PhoneStats) {
        val out = outputStream ?: return
        try {
            val json = JSONObject().apply {
                put("type", "phone_stats")
                put("battery_level", phoneStats.batteryLevel)
                put("is_charging", phoneStats.isCharging)
                put("charge_type", phoneStats.chargeType)
                put("battery_temperature", phoneStats.batteryTemperature)
                put("cpu_percent", phoneStats.cpuPercent)
                put("ram_percent", phoneStats.ramPercent)
                put("storage_free_gb", phoneStats.storageFreeGb)
                put("timestamp", phoneStats.timestamp)
            }
            val payload = (json.toString() + "\n").toByteArray(Charsets.UTF_8)
            synchronized(this) {
                out.write(payload)
                out.flush()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending phone stats to PC", e)
        }
    }

    private fun closeSocket() {
        try {
            outputStream?.close()
        } catch (ignored: Exception) {}
        try {
            socket?.close()
        } catch (ignored: Exception) {}
        outputStream = null
        socket = null
    }
}
