package dev.karooadjust.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.karooadjust.KarooAdjustApplication
import dev.karooadjust.axs.AdjustUiState
import dev.karooadjust.axs.BleLinkState
import dev.karooadjust.axs.MicroAdjustController
import dev.karooadjust.axs.ScannedAxsDevice
import io.hammerhead.karooext.KarooSystemService

private val KarooDarkColors = darkColorScheme(
    primary = Color(0xFFF04438),
    onPrimary = Color.White,
    secondary = Color(0xFF38BDF8),
    background = Color(0xFF0F141A),
    surface = Color(0xFF1A222C),
    onBackground = Color.White,
    onSurface = Color.White,
)

class MainActivity : ComponentActivity() {

    private val controller: MicroAdjustController
        get() = (application as KarooAdjustApplication).controller

    private val karooSystem by lazy { KarooSystemService(applicationContext) }

    override fun onStart() {
        super.onStart()
        karooSystem.connect { connected ->
            if (connected) controller.attachKarooSystem(karooSystem)
        }
    }

    override fun onStop() {
        karooSystem.disconnect()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = KarooDarkColors) {
                SetupAndProbeScreen(
                    controller = controller,
                    onOpenAdjuster = {
                        startActivity(Intent(this, InRideAdjustActivity::class.java))
                    },
                )
            }
        }
    }
}

@Composable
private fun SetupAndProbeScreen(
    controller: MicroAdjustController,
    onOpenAdjuster: () -> Unit,
) {
    val state by controller.state.collectAsState()
    var hasPerms by remember { mutableStateOf(controller.bleClient.hasBlePermissions()) }
    var showBondDialogHint by remember { mutableStateOf(false) }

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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Header row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column {
                Text(
                    text = "AXS MicroAdjust",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
                Text(
                    text = if (state.writeEnabled) "Active Write Mode" else "Phase 1 • Read & GATT Probe",
                    fontSize = 12.sp,
                    color = Color(0xFF98A2B3),
                )
            }
            OutlinedButton(
                onClick = onOpenAdjuster,
                modifier = Modifier.height(40.dp),
            ) {
                Text("Ride UI", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Status banner
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1D2939)),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val dotColor = when (state.linkState) {
                    BleLinkState.READY -> Color(0xFF12B76A)
                    BleLinkState.CONNECTING, BleLinkState.DISCOVERING -> Color(0xFFF79009)
                    BleLinkState.DISCONNECTED -> Color(0xFF667085)
                }
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(dotColor),
                )
                Text(
                    text = state.statusMessage,
                    fontSize = 13.sp,
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Permissions gate
        if (!hasPerms) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF3A1A1A)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "Bluetooth Permissions Required",
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        fontSize = 15.sp,
                    )
                    Text(
                        text = "Karoo Adjust connects directly to your SRAM AXS rear derailleur over BLE.",
                        fontSize = 13.sp,
                        color = Color(0xFFD0D5DD),
                    )
                    Button(
                        onClick = { permLauncher.launch(requiredPermissions) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("Grant Bluetooth Permissions", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Saved Derailleur & Live MicroAdjust Card
        state.savedDevice?.let { dev ->
            DerailleurStatusCard(
                state = state,
                showBondHint = showBondDialogHint,
                onConnectToggle = {
                    if (state.linkState == BleLinkState.READY) {
                        controller.disconnectNow()
                    } else {
                        controller.connectAndRead()
                    }
                },
                onRunProbe = { controller.runGattProbe() },
                onBondClick = {
                    if (!showBondDialogHint) {
                        showBondDialogHint = true
                    } else {
                        showBondDialogHint = false
                        controller.runOfflineBond()
                    }
                },
                onForget = { controller.forgetDevice() },
            )
        }

        // Scanner Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Discover SRAM AXS Derailleur",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                )
                if (state.karooPairedSerials.isNotEmpty()) {
                    Text(
                        text = "Karoo AXS serial(s): ${state.karooPairedSerials.joinToString(", ")}",
                        fontSize = 12.sp,
                        color = Color(0xFF38BDF8),
                    )
                }
                Button(
                    onClick = {
                        if (state.isScanning) controller.stopScan() else controller.startScan()
                    },
                    enabled = hasPerms && !state.isBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                ) {
                    Text(
                        text = if (state.isScanning) "Stop Scanning" else "Scan for SRAM AXS",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                    )
                }

                if (state.isScanning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                state.scannedDevices.forEach { scanned ->
                    ScannedDeviceRow(
                        device = scanned,
                        isKarooMatched = scanned.serial != null && scanned.serial in state.karooPairedSerials,
                        onSelect = { controller.selectAndConnect(scanned) },
                    )
                }
            }
        }

        // GATT Probe output viewer (Phase 1 discovery)
        state.gattProbeReport?.let { report ->
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF101828)),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "GATT Probe Dump",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF38BDF8),
                    )
                    state.gattProbeFilePath?.let { path ->
                        Text(
                            text = "Saved: $path",
                            fontSize = 11.sp,
                            color = Color(0xFF98A2B3),
                        )
                    }
                    Text(
                        text = report,
                        fontSize = 11.sp,
                        lineHeight = 14.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFFE4E7EC),
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

@Composable
private fun DerailleurStatusCard(
    state: AdjustUiState,
    showBondHint: Boolean,
    onConnectToggle: () -> Unit,
    onRunProbe: () -> Unit,
    onBondClick: () -> Unit,
    onForget: () -> Unit,
) {
    val dev = state.savedDevice ?: return
    val isConnected = state.linkState == BleLinkState.READY

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = dev.modelName ?: dev.name,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    Text(
                        text = buildString {
                            append(dev.serial?.let { "S/N $it" } ?: dev.address)
                            dev.firmware?.let { append(" • FW $it") }
                            state.batteryPercent?.let { append(" • $it%") }
                        },
                        fontSize = 12.sp,
                        color = Color(0xFF98A2B3),
                    )
                }
                TextButton(onClick = onForget) {
                    Text("Forget", fontSize = 12.sp, color = Color(0xFFF97066))
                }
            }

            // Live MicroAdjust Display
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFF101828))
                    .padding(12.dp),
            ) {
                val trim = state.microAdjust
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "MICROADJUST (d905000a)",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF98A2B3),
                    )
                    Text(
                        text = trim?.let { "${it.current} / ${it.max}" } ?: "--",
                        fontSize = 36.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                    )
                    if (trim != null) {
                        LinearProgressIndicator(
                            progress = { trim.fraction },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("Outboard (${trim.min})", fontSize = 11.sp, color = Color(0xFF98A2B3))
                            Text(
                                text = buildString {
                                    append(if (dev.isBonded) "Bonded" else "Unbonded")
                                    val gear = state.rearGearFromKaroo ?: state.rearGearFromBle
                                    if (gear != null) append(" • Gear $gear")
                                },
                                fontSize = 11.sp,
                                color = Color(0xFF38BDF8),
                            )
                            Text("Inboard (${trim.max})", fontSize = 11.sp, color = Color(0xFF98A2B3))
                        }
                    }
                }
            }

            // Action Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = onConnectToggle,
                    enabled = !state.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp),
                ) {
                    Text(
                        text = if (isConnected) "Disconnect" else "Connect & Read",
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp,
                    )
                }
                OutlinedButton(
                    onClick = onRunProbe,
                    enabled = !state.isBusy,
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp),
                ) {
                    Text("GATT Probe", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
            }

            if (showBondHint) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF2B2111)),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "1. Hold the physical AXS button on the rear derailleur until its green LED blinks rapidly.\n2. Tap 'Start Bond Now' below.",
                            fontSize = 12.sp,
                            color = Color(0xFFFEDF89),
                        )
                        Button(
                            onClick = onBondClick,
                            enabled = !state.isBusy,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF79009)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp),
                        ) {
                            Text("Start Bond Now (SRAMBond v1)", color = Color.Black, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else {
                OutlinedButton(
                    onClick = onBondClick,
                    enabled = !state.isBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                ) {
                    Text(
                        text = if (dev.isBonded) "Re-Bond (SRAMBond v1)" else "Pair Offline (SRAMBond v1)",
                        fontSize = 13.sp,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannedDeviceRow(
    device: ScannedAxsDevice,
    isKarooMatched: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isKarooMatched) Color(0xFF102A43) else Color(0xFF101828))
            .clickable(onClick = onSelect)
            .padding(12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = device.name,
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                color = Color.White,
            )
            Text(
                text = buildString {
                    append(device.address)
                    if (isKarooMatched) append(" • Matched Karoo AXS")
                },
                fontSize = 12.sp,
                color = if (isKarooMatched) Color(0xFF38BDF8) else Color(0xFF98A2B3),
            )
        }
        Text(
            text = "${device.rssi} dBm",
            fontSize = 12.sp,
            color = Color(0xFFD0D5DD),
        )
    }
}
