package dev.karooadjust.ui

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.karooadjust.KarooAdjustApplication
import dev.karooadjust.axs.AdjustUiState
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustController
import dev.karooadjust.axs.ScannedAxsDevice
import io.hammerhead.karooext.KarooSystemService

/**
 * Main launcher UI sized for Hammerhead Karoo 3 (480x800 px @ 300dpi -> 256x426 dp).
 *
 * - First launch (unpaired): guides the rider cleanly through Bluetooth permission -> Scan -> Pair once.
 * - Normal launch (paired): jumps straight to a clean, high-contrast live MicroAdjust screen with
 *   automatic BLE refresh + a one-tap Refresh button. All device metadata & diagnostics are tucked
 *   behind the Settings icon in the top-right corner.
 */
class MainActivity : ComponentActivity() {

    private val controller: MicroAdjustController
        get() = (application as KarooAdjustApplication).controller

    private val karooSystem by lazy { KarooSystemService(applicationContext) }

    override fun onStart() {
        super.onStart()
        karooSystem.connect { connected ->
            if (connected) controller.attachKarooSystem(karooSystem)
        }
        val state = controller.state.value
        if (state.savedDevice?.isBonded == true && state.linkState == BleLinkState.DISCONNECTED) {
            controller.refreshNow()
        }
    }

    override fun onStop() {
        controller.stopScan()
        karooSystem.disconnect()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFF04438),
                    secondary = Color(0xFF38BDF8),
                    background = Color(0xFF0A0E14),
                    surface = Color(0xFF151C25),
                    onPrimary = Color.White,
                    onBackground = Color.White,
                    onSurface = Color.White,
                ),
            ) {
                KarooAdjustRoot(controller = controller)
            }
        }
    }
}

private val CompactPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)

@Composable
private fun KarooAdjustRoot(controller: MicroAdjustController) {
    val state by controller.state.collectAsState()
    val debugLogs by controller.bleClient.debugLogs.collectAsState()

    var hasPerms by remember { mutableStateOf(controller.bleClient.hasBlePermissions()) }
    var showSettings by remember { mutableStateOf(false) }

    val requiredPermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        hasPerms = controller.bleClient.hasBlePermissions()
    }

    // Automatically close Settings if the user forgets the derailleur
    LaunchedEffect(state.savedDevice) {
        if (state.savedDevice == null) {
            showSettings = false
        }
    }

    // System Back button inside Settings returns to the Live Trim view
    BackHandler(enabled = showSettings) {
        showSettings = false
    }

    val isPaired = state.savedDevice?.isBonded == true

    when {
        !hasPerms || !isPaired -> {
            SetupWizardScreen(
                state = state,
                hasPerms = hasPerms,
                onRequestPerms = { permLauncher.launch(requiredPermissions) },
                onStartScan = { controller.startScan() },
                onStopScan = { controller.stopScan() },
                onSelectDevice = { controller.selectDeviceForPairing(it) },
                onPairNow = { controller.runOfflineBond() },
                onChangeDevice = { controller.forgetDevice() },
            )
        }
        showSettings -> {
            SettingsAndDiagnosticsScreen(
                state = state,
                debugLogs = debugLogs,
                onBack = { showSettings = false },
                onRePair = { controller.runOfflineBond() },
                onDisconnect = { controller.disconnectNow() },
                onForget = {
                    showSettings = false
                    controller.forgetDevice()
                },
                onRunProbe = { controller.runGattProbe() },
                onClearLogs = { controller.bleClient.clearLogs() },
            )
        }
        else -> {
            LiveTrimScreen(
                state = state,
                onRefresh = { controller.refreshNow() },
                onOpenSettings = { showSettings = true },
            )
        }
    }
}

@Composable
private fun LiveTrimScreen(
    state: AdjustUiState,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val isConnecting = state.linkState == BleLinkState.CONNECTING ||
        state.linkState == BleLinkState.DISCOVERING ||
        state.isBusy
    val isLive = state.linkState == BleLinkState.READY

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Minimal top status row + tucked-away Settings gear
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val dotColor = when {
                    isLive -> Color(0xFF12B76A)
                    isConnecting -> Color(0xFFF79009)
                    else -> Color(0xFF667085)
                }
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = when {
                        isLive && state.isAutoRefreshing -> "LIVE"
                        isLive -> "CONNECTED"
                        isConnecting -> "CONNECTING…"
                        else -> "SLEEPING"
                    },
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                    color = when {
                        isLive -> Color(0xFF32D583)
                        isConnecting -> Color(0xFFFEC84B)
                        else -> Color(0xFF98A2B3)
                    },
                    maxLines = 1,
                )
            }

            IconButton(
                onClick = onOpenSettings,
                modifier = Modifier.size(34.dp),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Settings,
                    contentDescription = "Settings",
                    tint = Color(0xFF667085),
                    modifier = Modifier.size(20.dp),
                )
            }
        }

        // Center hero: trim counter + directional badge + 29-point dotted scale
        TrimReadoutHero(
            trim = state.microAdjust,
            modifier = Modifier.padding(vertical = 8.dp),
        )

        // Bottom: crisp gloved-finger Refresh button + tiny live-status hint
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = when {
                    isLive && state.isAutoRefreshing -> "Auto-updates when you trim"
                    isConnecting -> "Waking derailleur…"
                    else -> "Wake bike & tap Refresh"
                },
                fontSize = 11.sp,
                color = Color(0xFF667085),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )

            Button(
                onClick = onRefresh,
                enabled = !isConnecting,
                contentPadding = CompactPadding,
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (isLive) Color(0xFF1D2939) else Color(0xFFF04438),
                    contentColor = Color.White,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                if (isConnecting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.2.dp,
                        color = Color.White,
                    )
                } else {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            text = "Refresh",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupWizardScreen(
    state: AdjustUiState,
    hasPerms: Boolean,
    onRequestPerms: () -> Unit,
    onStartScan: () -> Unit,
    onStopScan: () -> Unit,
    onSelectDevice: (ScannedAxsDevice) -> Unit,
    onPairNow: () -> Unit,
    onChangeDevice: () -> Unit,
) {
    val step = when {
        !hasPerms -> 1
        state.savedDevice == null -> 2
        else -> 3
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Step pills
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "AXS Adjust",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (i in 1..3) {
                    Box(
                        modifier = Modifier
                            .size(width = if (i == step) 18.dp else 7.dp, height = 7.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    i < step -> Color(0xFF12B76A)
                                    i == step -> Color(0xFFF04438)
                                    else -> Color(0xFF344054)
                                },
                            ),
                    )
                }
            }
        }

        when (step) {
            1 -> {
                SetupCard(
                    title = "Bluetooth Access",
                    body = "Allow Bluetooth so Karoo can read live MicroAdjust directly from your rear derailleur.",
                ) {
                    Button(
                        onClick = onRequestPerms,
                        contentPadding = CompactPadding,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Text("Allow Bluetooth", fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }

            2 -> {
                SetupCard(
                    title = "Find Rear Derailleur",
                    body = "Bounce your bike or tap a shifter to wake your derailleur, then scan.",
                ) {
                    Button(
                        onClick = { if (state.isScanning) onStopScan() else onStartScan() },
                        enabled = !state.isBusy,
                        contentPadding = CompactPadding,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                    ) {
                        Text(
                            text = if (state.isScanning) "Stop Scan" else "Scan for AXS",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                        )
                    }

                    if (state.isScanning) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    if (state.scannedDevices.isEmpty() && !state.isScanning) {
                        Text(
                            text = "Make sure the SRAM AXS phone app is closed.",
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = Color(0xFF98A2B3),
                        )
                    }

                    state.scannedDevices.forEach { dev ->
                        val isKarooMatch = dev.serial != null && dev.serial in state.karooPairedSerials
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onSelectDevice(dev) },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = dev.name,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (isKarooMatch) {
                                        Text(
                                            text = "Paired on Karoo",
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = Color(0xFF32D583),
                                        )
                                    }
                                }
                                Text(
                                    text = "Select ›",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF38BDF8),
                                )
                            }
                        }
                    }
                }
            }

            3 -> {
                SetupCard(
                    title = "Pair Once",
                    body = "1. Hold the AXS button on your rear derailleur until the LED blinks.\n2. Tap Pair below.",
                ) {
                    Button(
                        onClick = onPairNow,
                        enabled = !state.isBusy,
                        contentPadding = CompactPadding,
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(46.dp),
                    ) {
                        if (state.isBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.2.dp,
                                color = Color.White,
                            )
                        } else {
                            Text("Pair Derailleur", fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                        }
                    }

                    if (state.isBusy || state.statusMessage.contains("failed", ignoreCase = true) ||
                        state.statusMessage.contains("error", ignoreCase = true)
                    ) {
                        Text(
                            text = state.statusMessage,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            color = if (state.isBusy) Color(0xFFFEC84B) else Color(0xFFF97066),
                        )
                    }

                    TextButton(
                        onClick = onChangeDevice,
                        enabled = !state.isBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Choose another derailleur",
                            fontSize = 11.sp,
                            color = Color(0xFF98A2B3),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SetupCard(
    title: String,
    body: String,
    content: @Composable () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF151C25)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            Text(
                text = body,
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = Color(0xFFD0D5DD),
            )
            content()
        }
    }
}

@Composable
private fun SettingsAndDiagnosticsScreen(
    state: AdjustUiState,
    debugLogs: List<String>,
    onBack: () -> Unit,
    onRePair: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
    onRunProbe: () -> Unit,
    onClearLogs: () -> Unit,
) {
    var showRePairPrompt by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    val dev = state.savedDevice

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0E14))
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(34.dp)) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    tint = Color.White,
                    modifier = Modifier.size(20.dp),
                )
            }
            Text(
                text = "Settings",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }

        // Derailleur details (hidden from main screen)
        if (dev != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF151C25)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = dev.modelName ?: dev.name,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    val meta = buildList {
                        dev.serial?.let { add("S/N $it") }
                        dev.firmware?.let { add("FW $it") }
                        state.batteryPercent?.let { add("Battery $it%") }
                    }.joinToString(" • ")
                    if (meta.isNotEmpty()) {
                        Text(text = meta, fontSize = 11.sp, color = Color(0xFF98A2B3))
                    }
                    Text(
                        text = state.statusMessage,
                        fontSize = 11.sp,
                        color = Color(0xFF667085),
                    )
                }
            }
        }

        // Re-pair (useful if the rider opened the SRAM AXS phone app and rotated the key)
        if (showRePairPrompt) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2B2111)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Hold the AXS button on your rear derailleur until the LED blinks, then tap Start Pair.",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Color(0xFFFEDF89),
                    )
                    Button(
                        onClick = {
                            showRePairPrompt = false
                            onRePair()
                        },
                        enabled = !state.isBusy,
                        contentPadding = CompactPadding,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp),
                    ) {
                        Text("Start Pair", fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
        } else {
            OutlinedButton(
                onClick = { showRePairPrompt = true },
                enabled = !state.isBusy,
                contentPadding = CompactPadding,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp),
            ) {
                Text("Re-pair Derailleur", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }

        if (state.linkState == BleLinkState.READY) {
            OutlinedButton(
                onClick = onDisconnect,
                contentPadding = CompactPadding,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(38.dp),
            ) {
                Text("Disconnect BLE", fontSize = 12.sp, maxLines = 1)
            }
        }

        OutlinedButton(
            onClick = onForget,
            enabled = !state.isBusy,
            contentPadding = CompactPadding,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(38.dp),
        ) {
            Text(
                text = "Forget Derailleur",
                fontSize = 12.sp,
                color = Color(0xFFF97066),
                maxLines = 1,
            )
        }

        // Collapsible Diagnostics (completely tucked away)
        TextButton(
            onClick = { showDiagnostics = !showDiagnostics },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = if (showDiagnostics) "Hide Diagnostics ▲" else "Diagnostics ▼",
                fontSize = 11.sp,
                color = Color(0xFF667085),
                textAlign = TextAlign.Center,
            )
        }

        if (showDiagnostics) {
            OutlinedButton(
                onClick = onRunProbe,
                enabled = !state.isBusy,
                contentPadding = CompactPadding,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp),
            ) {
                Text("Run GATT Probe", fontSize = 11.sp, maxLines = 1)
            }

            state.gattProbeReport?.let { report ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF101828)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = report,
                        fontSize = 9.sp,
                        lineHeight = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFD0D5DD),
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }

            if (debugLogs.isNotEmpty()) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF101828)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("BLE Log", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
                            TextButton(onClick = onClearLogs, contentPadding = PaddingValues(4.dp)) {
                                Text("Clear", fontSize = 10.sp)
                            }
                        }
                        Text(
                            text = debugLogs.takeLast(14).joinToString("\n"),
                            fontSize = 9.sp,
                            lineHeight = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFF98A2B3),
                        )
                    }
                }
            }
        }
    }
}
