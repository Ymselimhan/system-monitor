package com.systemmonitor.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.systemmonitor.model.BuildEvent
import com.systemmonitor.model.PcStats
import com.systemmonitor.model.PhoneStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var bridgeService by mutableStateOf<CompanionBridgeService?>(null)
    private var isBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as CompanionBridgeService.LocalBinder
            bridgeService = localBinder.getService()
            isBound = true
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bridgeService = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        startAndBindService()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        checkAndRequestPermissions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(
                background = Color(0xFF0C0E14),
                surface = Color(0xFF141724),
                primary = Color(0xFF00F0FF),
                secondary = Color(0xFF38BDF8),
                tertiary = Color(0xFFC084FC)
            )) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    MainScreen(bridgeService)
                }
            }
        }
    }

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }

        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            startAndBindService()
        }
    }

    private fun hasBluetoothPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
    }

    private fun startAndBindService() {
        if (!hasBluetoothPermissions()) return
        val intent = Intent(this, CompanionBridgeService::class.java)
        ContextCompat.startForegroundService(this, intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
    }
}

@SuppressLint("MissingPermission")
@Composable
fun MainScreen(bridgeService: CompanionBridgeService?) {
    val defaultPcFlow = remember { MutableStateFlow(PcStats()) }
    val defaultPhoneFlow = remember { MutableStateFlow(PhoneStats()) }
    val defaultBuildFlow = remember { MutableStateFlow<BuildEvent?>(null) }
    val defaultConnectedFlow = remember { MutableStateFlow(false) }
    val defaultDeviceNameFlow = remember { MutableStateFlow<String?>(null) }

    val pcStats by (bridgeService?.pcStats ?: defaultPcFlow).collectAsState()
    val phoneStats by (bridgeService?.phoneStats ?: defaultPhoneFlow).collectAsState()
    val lastBuild by (bridgeService?.lastBuildEvent ?: defaultBuildFlow).collectAsState()

    val isConnected by (bridgeService?.bluetoothPcClient?.isConnected ?: defaultConnectedFlow).collectAsState()
    val targetDeviceName by (bridgeService?.bluetoothPcClient?.targetDeviceName ?: defaultDeviceNameFlow).collectAsState()
    val isWifiConnected by (bridgeService?.wifiPcClient?.isConnected ?: defaultConnectedFlow).collectAsState()

    val pairedDevices = remember(bridgeService) {
        bridgeService?.bluetoothPcClient?.getPairedPcDevices() ?: emptyList()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // Çentik / durum çubuğu ve gezinme çubuğu ile çakışmayı önle
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "System Monitor",
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "CachyOS ↔ Phone ↔ Galaxy Watch",
                    fontSize = 12.sp,
                    color = Color(0xFF8892B0)
                )
            }
            StatusPill(isConnected = isConnected, isWifi = isWifiConnected)
        }

        // Bluetooth Control Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF141724)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                SectionTitle(icon = Icons.Default.Bluetooth, title = "Bluetooth Bağlantısı")

                Spacer(modifier = Modifier.height(10.dp))

                if (pairedDevices.isEmpty()) {
                    Text("Eşleşmiş CachyOS/Linux bilgisayar bulunamadı. Lütfen önce Bluetooth ayarlarından eşleştirin.", color = Color(0xFF8892B0), fontSize = 13.sp)
                } else {
                    pairedDevices.forEach { device ->
                        val devName = try { device.name } catch (e: SecurityException) { "PC" }
                        val isThisDeviceConnected = isConnected && targetDeviceName == devName

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(devName, color = Color.White, fontWeight = FontWeight.SemiBold)
                                Text(device.address, color = Color(0xFF64748B), fontSize = 11.sp)
                            }
                            Button(
                                onClick = {
                                    if (isThisDeviceConnected) {
                                        bridgeService?.disconnect()
                                    } else {
                                        bridgeService?.connectToDevice(device)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (isThisDeviceConnected) Color(0xFFEF4444) else Color(0xFF00F0FF),
                                    contentColor = if (isThisDeviceConnected) Color.White else Color.Black
                                ),
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Text(if (isThisDeviceConnected) "Bağlantıyı Kes" else "Bağlan")
                            }
                        }
                    }
                }
            }
        }

        // PC System Status Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF141724)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                SectionTitle(icon = Icons.Default.Computer, title = "Masaüstü: ${pcStats.hostname}")

                Spacer(modifier = Modifier.height(14.dp))

                MetricRow(label = "CPU Yükü", value = "${pcStats.cpuPercent}%", sub = "${pcStats.cpuTemp}°C", progress = (pcStats.cpuPercent / 100).toFloat(), accentColor = Color(0xFF00F0FF))
                if (pcStats.cpuHistory.size >= 2) {
                    Spacer(modifier = Modifier.height(6.dp))
                    SparklineGraph(values = pcStats.cpuHistory, modifier = Modifier.fillMaxWidth().height(34.dp))
                }
                Spacer(modifier = Modifier.height(10.dp))
                MetricRow(label = "RAM Bellek", value = "${pcStats.ramPercent}%", sub = "${pcStats.ramUsedGb} / ${pcStats.ramTotalGb} GB", progress = (pcStats.ramPercent / 100).toFloat(), accentColor = Color(0xFFC084FC))
                Spacer(modifier = Modifier.height(10.dp))
                if (pcStats.gpus.isEmpty()) {
                    MetricRow(label = "GPU (Ekran Kartı)", value = "${pcStats.gpuPercent}%", sub = "${pcStats.gpuTemp}°C", progress = (pcStats.gpuPercent / 100).toFloat(), accentColor = Color(0xFF38BDF8))
                } else {
                    pcStats.gpus.forEachIndexed { i, gpu ->
                        if (i > 0) Spacer(modifier = Modifier.height(10.dp))
                        val kindLabel = if (gpu.kind == "integrated") "Dahili" else "Harici"
                        val sub = buildList {
                            if (gpu.temp > 0) add("${gpu.temp}°C")
                            if (gpu.vramTotalMb > 0) add("${gpu.vramUsedMb.toInt()} / ${gpu.vramTotalMb.toInt()} MB")
                        }.joinToString(" • ")
                        MetricRow(
                            label = "${gpu.name} ($kindLabel)",
                            value = if (gpu.sleeping) "Uyku" else "${gpu.percent}%",
                            sub = sub,
                            progress = if (gpu.sleeping) 0f else (gpu.percent / 100).toFloat(),
                            accentColor = if (gpu.kind == "integrated") Color(0xFF7DD3FC) else Color(0xFF38BDF8)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                MetricRow(
                    label = "Disk (/)",
                    value = "${pcStats.diskPercent}%",
                    sub = "${pcStats.diskFreeGb} GB Boş",
                    progress = (pcStats.diskPercent / 100).toFloat(),
                    accentColor = Color(0xFF34D399)
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("Ağ Hızı (Canlı)", color = Color(0xFF94A3B8), fontSize = 12.sp)
                    Text("↓ ${pcStats.netDownMbps} MB/s   ↑ ${pcStats.netUpMbps} MB/s", color = Color(0xFF00F0FF), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
            }
        }

        // Top Processes & Killer Card
        val scope = rememberCoroutineScope()
        var killFeedback by remember { mutableStateOf<String?>(null) }
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF141724)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SectionTitle(icon = Icons.Default.Close, title = "En Çok Tüketen Süreçler (Kill)")
                    TextButton(
                        onClick = {
                            scope.launch {
                                killFeedback = bridgeService?.wifiPcClient?.killProcess(-999)
                            }
                        }
                    ) {
                        Text("⚡ Gradle Durdur", color = Color(0xFFF87171), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                killFeedback?.let {
                    Text(it, color = Color(0xFF34D399), fontSize = 12.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                }
                if (pcStats.topProcesses.isEmpty()) {
                    Text("Süreç listesi bekleniyor…", color = Color(0xFF64748B), fontSize = 12.sp)
                } else {
                    pcStats.topProcesses.forEach { proc ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .background(Color(0xFF090A10), RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("${proc.name} (PID ${proc.pid})", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                Text("CPU: ${proc.cpuPercent}% • RAM: ${proc.memPercent}%", color = Color(0xFF8892B0), fontSize = 11.sp)
                            }
                            Button(
                                onClick = {
                                    scope.launch {
                                        killFeedback = bridgeService?.wifiPcClient?.killProcess(proc.pid)
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7F1D1D), contentColor = Color(0xFFFCA5A5)),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Text("Sonlandır", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }

        // Build Notifier Card
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF141724)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                SectionTitle(icon = Icons.Default.Terminal, title = "Son Derleme Bildirimi")

                Spacer(modifier = Modifier.height(10.dp))

                val currentBuild = lastBuild
                if (currentBuild != null) {
                    val isSuccess = currentBuild.status == "success"
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF090A10), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(currentBuild.command, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                            Text("Süre: ${currentBuild.durationSeconds} saniye", color = Color(0xFF8892B0), fontSize = 12.sp)
                        }
                        Surface(
                            color = if (isSuccess) Color(0xFF064E3B) else Color(0xFF7F1D1D),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = if (isSuccess) "BAŞARILI ✅" else "HATA ❌",
                                color = if (isSuccess) Color(0xFF34D399) else Color(0xFFF87171),
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                } else {
                    Text("Henüz bir derleme bildirimi alınmadı.", color = Color(0xFF64748B), fontSize = 12.sp)
                }
            }
        }

        // Phone Telemetry & Watch Bridge Status
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF141724)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                SectionTitle(icon = Icons.Default.PhoneAndroid, title = "Telefon Durumu (Galaxy Watch'a Aktarılıyor)")

                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("Batarya Seviyesi", color = Color(0xFF8892B0), fontSize = 12.sp)
                        Text("${phoneStats.batteryLevel}% 🔋", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text(phoneStats.chargeType, color = Color(0xFF34D399), fontSize = 12.sp)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("CPU Yükü", color = Color(0xFF8892B0), fontSize = 12.sp)
                        Text("${phoneStats.cpuPercent.toInt()}%", color = Color(0xFF00F0FF), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("RAM: ${phoneStats.ramPercent.toInt()}%", color = Color(0xFFC084FC), fontSize = 12.sp)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Text("Pil Sıcaklığı", color = Color(0xFF8892B0), fontSize = 12.sp)
                        Text("${phoneStats.batteryTemperature}°C", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("Boş: ${phoneStats.storageFreeGb} GB", color = Color(0xFF8892B0), fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
fun SectionTitle(icon: ImageVector, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, contentDescription = null, tint = Color(0xFF00F0FF), modifier = Modifier.size(18.dp))
        Text(title, color = Color(0xFFE2E8F0), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun StatusPill(isConnected: Boolean, isWifi: Boolean = false) {
    val online = isConnected || isWifi
    Surface(
        color = if (online) Color(0xFF052E16) else Color(0xFF311018),
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (online) Color(0xFF22C55E) else Color(0xFFEF4444))
            )
            Text(
                text = when {
                    isConnected -> "BT Bağlı"
                    isWifi -> "Wi-Fi Bağlı"
                    else -> "Bağlı Değil"
                },
                color = if (online) Color(0xFF86EFAC) else Color(0xFFFCA5A5),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
fun SparklineGraph(values: List<Float>, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        if (values.size < 2) return@Canvas
        val path = Path()
        val step = size.width / (values.size - 1).coerceAtLeast(1)
        values.forEachIndexed { i, v ->
            val x = i * step
            val y = size.height - (v.coerceIn(0f, 100f) / 100f) * size.height
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path = path, color = Color(0xFF00E5FF), style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
fun MetricRow(label: String, value: String, sub: String, progress: Float, accentColor: Color) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = Color(0xFF94A3B8), fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(sub, color = Color(0xFF64748B), fontSize = 12.sp)
                Text(value, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        LinearProgressIndicator(
            progress = { progress.coerceIn(0f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = accentColor,
            trackColor = Color(0xFF0B0D14)
        )
    }
}
