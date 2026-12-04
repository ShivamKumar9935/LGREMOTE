package com.lgmagicremote.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

class MainActivity : ComponentActivity(), SensorEventListener {
    private lateinit var tvClient: LgWebOsClient
    private lateinit var sensorManager: SensorManager
    private var gyroSensor: Sensor? = null
    private var gyroActive by mutableStateOf(false)

    // Sub-integer gyro movement is accumulated instead of being rounded away.
    private var accX = 0f
    private var accY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // App UI is always dark, so keep system-bar icons light regardless of the phone theme.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        tvClient = LgWebOsClient(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFA50034),
                    onPrimary = Color.White,      // text/icons on every Button
                    onSurface = Color.White,
                    onSurfaceVariant = Color(0xFFE2E8F0),
                    onBackground = Color.White
                )
            ) {
                MagicRemoteScreen(
                    client = tvClient,
                    gyroActive = gyroActive,
                    gyroAvailable = gyroSensor != null,
                    onToggleGyro = {
                        if (gyroActive) {
                            stopGyro()
                        } else if (gyroSensor != null) {
                            gyroActive = true
                            accX = 0f
                            accY = 0f
                            sensorManager.registerListener(this, gyroSensor, SensorManager.SENSOR_DELAY_GAME)
                        }
                    }
                )
            }
        }
    }

    private fun stopGyro() {
        sensorManager.unregisterListener(this)
        gyroActive = false
    }

    override fun onStart() {
        super.onStart()
        // Already paired with this TV before? Reconnect automatically (no prompt needed).
        tvClient.autoConnect()
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (!gyroActive || event == null) return
        // Portrait: yaw (z) -> horizontal, pitch (x) -> vertical.
        accX += -event.values[2] * 18f
        accY += -event.values[0] * 18f
        val dx = accX.toInt()
        val dy = accY.toInt()
        if (dx != 0 || dy != 0) {
            accX -= dx
            accY -= dy
            tvClient.sendMove(dx, dy)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onPause() {
        super.onPause()
        stopGyro()
    }

    override fun onDestroy() {
        super.onDestroy()
        tvClient.onStatusChange = null
        tvClient.onAudioState = null
        tvClient.onMacDiscovered = null
        tvClient.disconnect()
        tvClient.shutdown()
    }
}

@Composable
fun MagicRemoteScreen(
    client: LgWebOsClient,
    gyroActive: Boolean,
    gyroAvailable: Boolean,
    onToggleGyro: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current

    var tvIp by remember { mutableStateOf(client.getSavedIp()) }
    var tvMac by remember { mutableStateOf(client.getSavedMac()) }
    var statusText by remember { mutableStateOf("Disconnected") }
    var isPaired by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var tvVolume by remember { mutableStateOf(-1) }
    var showNumPad by remember { mutableStateOf(false) }
    var kbText by remember { mutableStateOf("") }

    DisposableEffect(client) {
        client.onStatusChange = { paired, msg ->
            isPaired = paired
            statusText = msg
        }
        client.onAudioState = { muted, volume ->
            isMuted = muted
            tvVolume = volume
        }
        // The TV knows its own MAC; fill the Wake-on-LAN field automatically after pairing.
        client.onMacDiscovered = { mac -> tvMac = mac }
        onDispose {
            client.onStatusChange = null
            client.onAudioState = null
            client.onMacDiscovered = null
        }
    }

    val tfColors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Color.White,
        unfocusedTextColor = Color.White,
        cursorColor = Color.White,
        focusedBorderColor = Color(0xFFE2E8F0),
        unfocusedBorderColor = Color(0xFF64748B),
        focusedPlaceholderColor = Color(0xFFCBD5E1),
        unfocusedPlaceholderColor = Color(0xFFCBD5E1)
    )

    fun tapHaptic() = haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)

    val bg = Color(0xFF0B0D12)
    val cardBg = Color(0xFF171B26)
    val keyBg = Color(0xFF232938)
    val lgRed = Color(0xFFA50034)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(bg)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    modifier = Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).background(lgRed),
                    contentAlignment = Alignment.Center
                ) {
                    Text("LG", color = Color.White, fontWeight = FontWeight.ExtraBold, fontSize = 11.sp)
                }
                Text("MAGIC REMOTE", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            }
            Surface(
                shape = RoundedCornerShape(999.dp),
                color = if (isPaired) Color(0x2E10B981) else Color(0xFF232938)
            ) {
                Text(
                    text = statusText,
                    color = if (isPaired) Color(0xFF6EE7B7) else Color(0xFFF1F5F9),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                )
            }
        }

        // Connection Card
        Column(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(cardBg).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    colors = tfColors,
                    value = tvIp,
                    onValueChange = { tvIp = it },
                    placeholder = { Text("TV IP (e.g. 192.168.1.50)", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        tapHaptic()
                        statusText = "Scanning Wi-Fi (a few seconds)..."
                        scope.launch {
                            val tvs = runCatching { client.discoverTvs() }.getOrElse {
                                statusText = "Scan failed: ${it.localizedMessage ?: "Wi-Fi unavailable"}"
                                return@launch
                            }
                            if (tvs.isNotEmpty()) {
                                tvIp = tvs.first().ip
                                statusText = "Found ${tvs.size} TV(s)"
                            } else {
                                statusText = "No TV found - check Wi-Fi & LG Connect Apps, or enter IP"
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = keyBg)
                ) { Text("Scan", fontSize = 12.sp) }
                Button(
                    onClick = {
                        tapHaptic()
                        if (tvIp.isNotBlank()) {
                            client.cancelWake()
                            client.saveConnectionInfo(tvIp.trim(), tvMac.trim())
                            client.connect(tvIp.trim())
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = lgRed)
                ) { Text("Pair", fontSize = 12.sp, color = Color.White) }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    colors = tfColors,
                    value = tvMac,
                    onValueChange = { tvMac = it },
                    placeholder = { Text("TV MAC (Wake-on-LAN)", fontSize = 12.sp) },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = {
                        tapHaptic()
                        client.saveConnectionInfo(tvIp.trim(), tvMac.trim())
                        // Sends the magic packet, then reconnects automatically once the TV is up.
                        client.wakeAndConnect(tvMac.trim(), tvIp.trim())
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = keyBg)
                ) { Text("Wake", fontSize = 12.sp) }
                Button(
                    onClick = { tapHaptic(); showNumPad = !showNumPad },
                    colors = ButtonDefaults.buttonColors(containerColor = keyBg)
                ) { Text("123", fontSize = 12.sp) }
            }
        }

        // Streaming App Launchers
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            val appButtonModifier = Modifier.weight(1f)
            val appPadding = PaddingValues(horizontal = 4.dp, vertical = 10.dp)

            Button(
                onClick = {
                    tapHaptic()
                    client.launchAppById("ZEE5", "com.zee5.app", listOf("zee5", "zee 5", "zee"))
                },
                modifier = appButtonModifier,
                contentPadding = appPadding,
                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
            ) { Text("ZEE5", fontSize = 11.sp, color = Color.White) }

            Button(
                onClick = {
                    tapHaptic()
                    client.launchAppByTitle("Disney+ Hotstar", listOf("hotstar"), listOf("hotstar"))
                },
                modifier = appButtonModifier,
                contentPadding = appPadding,
                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
            ) { Text("Hotstar", fontSize = 11.sp, color = Color.White) }

            Button(
                onClick = {
                    tapHaptic()
                    client.sendSsap("ssap://system.launcher/launch", JSONObject().put("id", "youtube.leanback.v4"))
                },
                modifier = appButtonModifier,
                contentPadding = appPadding,
                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
            ) { Text("YouTube", fontSize = 11.sp, color = Color.White) }

            Button(
                onClick = {
                    tapHaptic()
                    client.sendSsap("ssap://system.launcher/launch", JSONObject().put("id", "com.webos.app.browser"))
                },
                modifier = appButtonModifier,
                contentPadding = appPadding,
                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
            ) { Text("Browser", fontSize = 11.sp, color = Color.White) }
        }

        if (showNumPad) {
            Column(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(cardBg).padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9")).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                        row.forEach { d ->
                            Button(
                                onClick = { tapHaptic(); client.sendButton(d) },
                                modifier = Modifier.weight(1f),
                                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
                            ) { Text(d) }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { tapHaptic(); client.sendButton("0") },
                        modifier = Modifier.weight(2f),
                        colors = ButtonDefaults.buttonColors(containerColor = keyBg)
                    ) { Text("0") }
                    Button(
                        onClick = { tapHaptic(); showNumPad = false },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = lgRed)
                    ) { Text("Done", color = Color.White) }
                }
            }
        }

        // Top Control Row
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { tapHaptic(); client.sendSsap("ssap://system/turnOff") },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF991B1B))
            ) { Icon(Icons.Default.PowerSettingsNew, contentDescription = "Power", tint = Color.White) }
            Button(
                onClick = { tapHaptic(); client.sendButton("HOME") },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
            ) { Icon(Icons.Default.Home, contentDescription = "Home") }
            Button(
                onClick = { tapHaptic(); client.sendButton("BACK") },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = keyBg)
            ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") }
            Button(
                onClick = {
                    tapHaptic()
                    if (gyroAvailable) onToggleGyro() else statusText = "No gyroscope on this phone"
                },
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColors(containerColor = if (gyroActive) lgRed else keyBg)
            ) { Text("Gyro", fontSize = 12.sp, color = Color.White) }
        }

        // Air Mouse Touchpad
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(160.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.radialGradient(listOf(Color(0xFF252C3E), Color(0xFF131722))))
                .border(1.dp, Color(0xFF333C52), RoundedCornerShape(22.dp))
                .pointerInput(Unit) {
                    detectTapGestures(onTap = {
                        tapHaptic()
                        client.sendClick()
                    })
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        client.sendMove((dragAmount.x * 1.4f).roundToInt(), (dragAmount.y * 1.4f).roundToInt())
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("AIR MOUSE TOUCHPAD", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                Text("Drag to move pointer • Tap to click", color = Color(0xFFE2E8F0), fontSize = 11.sp)
            }
        }

        // 5-Way D-Pad
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { tapHaptic(); client.sendButton("INFO") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("Info", fontSize = 12.sp) }
                Button(onClick = { tapHaptic(); client.sendButton("UP") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = "Up") }
                Button(onClick = { tapHaptic(); client.sendButton("MENU") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Icon(Icons.Default.Settings, contentDescription = "Settings") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { tapHaptic(); client.sendButton("LEFT") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, contentDescription = "Left") }
                Button(
                    onClick = { tapHaptic(); client.sendButton("ENTER") },
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = lgRed)
                ) { Text("OK", fontWeight = FontWeight.ExtraBold, color = Color.White) }
                Button(onClick = { tapHaptic(); client.sendButton("RIGHT") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = "Right") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { tapHaptic(); client.sendScroll(-10) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("Scr -", fontSize = 12.sp) }
                Button(onClick = { tapHaptic(); client.sendButton("DOWN") }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Down") }
                Button(onClick = { tapHaptic(); client.sendScroll(10) }, modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("Scr +", fontSize = 12.sp) }
            }
        }

        // Volume / Mute / Channel Rockers
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { tapHaptic(); client.sendSsap("ssap://audio/volumeUp") }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("VOL +", fontSize = 12.sp) }
                Text(
                    text = if (tvVolume >= 0) "$tvVolume" else "-",
                    color = Color(0xFFE2E8F0),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center
                )
                Button(onClick = { tapHaptic(); client.sendSsap("ssap://audio/volumeDown") }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("VOL -", fontSize = 12.sp) }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(
                    onClick = {
                        tapHaptic()
                        // Optimistic flip; the TV's subscription update confirms/corrects it.
                        val target = !isMuted
                        isMuted = target
                        client.sendSsap("ssap://audio/setMute", JSONObject().put("mute", target))
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = if (isMuted) lgRed else keyBg)
                ) {
                    Icon(
                        if (isMuted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
                        contentDescription = if (isMuted) "Unmute" else "Mute"
                    )
                }
                Button(onClick = { tapHaptic(); client.sendSsap("ssap://media.controls/play") }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Icon(Icons.Default.PlayArrow, contentDescription = "Play") }
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Button(onClick = { tapHaptic(); client.sendSsap("ssap://tv/channelUp") }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("CH ▲", fontSize = 12.sp) }
                Button(onClick = { tapHaptic(); client.sendSsap("ssap://tv/channelDown") }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = keyBg)) { Text("CH ▼", fontSize = 12.sp) }
            }
        }

        // Color Keys
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            listOf(
                "RED" to Color(0xFFDC2626),
                "GREEN" to Color(0xFF16A34A),
                "YELLOW" to Color(0xFFCA8A04),
                "BLUE" to Color(0xFF2563EB)
            ).forEach { (name, col) ->
                Button(
                    onClick = { tapHaptic(); client.sendButton(name) },
                    modifier = Modifier.weight(1f).height(20.dp),
                    contentPadding = PaddingValues(0.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = col)
                ) {}
            }
        }

        // TV Keyboard Text Sender
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                colors = tfColors,
                value = kbText,
                onValueChange = { kbText = it },
                placeholder = { Text("Type text to TV...", fontSize = 12.sp) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Button(
                onClick = {
                    tapHaptic()
                    if (kbText.isNotBlank()) {
                        client.sendSsap("ssap://com.webos.service.ime/insertText", JSONObject().put("text", kbText).put("replace", 0))
                        kbText = ""
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = lgRed)
            ) { Text("Send", color = Color.White) }
        }
    }
}
