package dev.karooadjust.axs

import android.content.Context
import dev.karooadjust.R
import dev.karooadjust.storage.DeviceStore
import dev.karooadjust.storage.SavedDerailleur
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.models.InRideAlert
import io.hammerhead.karooext.models.PlayBeepPattern
import io.hammerhead.karooext.models.ReleaseBluetooth
import io.hammerhead.karooext.models.RequestBluetooth
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.io.File

data class AdjustUiState(
    val savedDevice: SavedDerailleur? = null,
    val linkState: BleLinkState = BleLinkState.DISCONNECTED,
    val isScanning: Boolean = false,
    val isBusy: Boolean = false,
    val scannedDevices: List<ScannedAxsDevice> = emptyList(),
    val karooPairedSerials: Set<String> = emptySet(),
    val microAdjust: MicroAdjustState? = null,
    val batteryPercent: Int? = null,
    val rearGearFromBle: Int? = null,
    val rearGearFromKaroo: Int? = null,
    val rearGearMaxFromKaroo: Int? = null,
    val statusMessage: String = "Idle — select a derailleur to connect",
    val gattProbeReport: String? = null,
    val gattProbeFilePath: String? = null,
    /**
     * Phase 1 safety gate: MicroAdjust BLE write encoding is verified in Phase 0/1
     * via the on-device GATT probe before enabling active writes.
     */
    val writeEnabled: Boolean = false,
)

enum class MicroAdjustDirection {
    OUTBOARD,
    INBOARD,
}

/**
 * Central state coordinator bridging SRAM AXS BLE, DataStore persistence,
 * KarooSystemService radio arbitration/alerts, and all UI entry points.
 */
class MicroAdjustController(
    private val context: Context,
    val bleClient: AxsBleClient,
    val deviceStore: DeviceStore,
) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val opMutex = Mutex()

    private val _state = MutableStateFlow(AdjustUiState())
    val state: StateFlow<AdjustUiState> = _state.asStateFlow()

    @Volatile private var karooSystem: KarooSystemService? = null
    private var scanJob: Job? = null
    private var idleDisconnectJob: Job? = null
    private var btRequested = false

    init {
        scope.launch {
            deviceStore.savedDerailleur.collect { saved ->
                _state.update { cur ->
                    cur.copy(
                        savedDevice = saved,
                        microAdjust = cur.microAdjust ?: saved?.cachedMicroAdjust,
                    )
                }
            }
        }
        scope.launch {
            bleClient.linkState.collect { link ->
                _state.update { it.copy(linkState = link) }
            }
        }
    }

    fun attachKarooSystem(service: KarooSystemService?) {
        karooSystem = service
    }

    fun updateKarooPairedSerials(serials: Set<String>) {
        _state.update { it.copy(karooPairedSerials = serials) }
    }

    fun updateKarooRearGear(gear: Int?, maxGears: Int?) {
        _state.update {
            it.copy(
                rearGearFromKaroo = gear,
                rearGearMaxFromKaroo = maxGears ?: it.rearGearMaxFromKaroo,
            )
        }
    }

    private fun requestBluetoothIfNeeded() {
        val ks = karooSystem
        if (ks != null && ks.connected && !btRequested) {
            ks.dispatch(RequestBluetooth(BT_RESOURCE_ID))
            btRequested = true
        }
    }

    private fun releaseBluetoothIfHeld() {
        val ks = karooSystem
        if (ks != null && ks.connected && btRequested) {
            ks.dispatch(ReleaseBluetooth(BT_RESOURCE_ID))
            btRequested = false
        }
    }

    private fun scheduleIdleDisconnect() {
        idleDisconnectJob?.cancel()
        idleDisconnectJob = scope.launch {
            delay(IDLE_DISCONNECT_MS)
            Timber.i("Idle timeout reached — disconnecting AXS BLE to preserve derailleur battery")
            disconnectNow()
        }
    }

    fun startScan(durationMs: Long = 15_000L) {
        if (!bleClient.hasBlePermissions()) {
            _state.update { it.copy(statusMessage = "Grant Bluetooth permissions first") }
            return
        }
        scanJob?.cancel()
        requestBluetoothIfNeeded()
        _state.update {
            it.copy(
                isScanning = true,
                scannedDevices = emptyList(),
                statusMessage = "Scanning for SRAM AXS… (bounce bike or tap shifter to wake RD)",
            )
        }
        scanJob = scope.launch {
            val found = linkedMapOf<String, ScannedAxsDevice>()
            val timeoutJob = launch {
                delay(durationMs)
                stopScan()
            }
            try {
                bleClient.scanSramDevices()
                    .catch { err ->
                        _state.update {
                            it.copy(isScanning = false, statusMessage = "Scan error: ${err.message}")
                        }
                    }
                    .collect { device ->
                        found[device.address] = device
                        val sorted = found.values.sortedWith(
                            compareByDescending<ScannedAxsDevice> {
                                it.serial != null && it.serial in _state.value.karooPairedSerials
                            }.thenByDescending { it.rssi },
                        )
                        _state.update {
                            it.copy(
                                scannedDevices = sorted,
                                statusMessage = "Found ${sorted.size} SRAM device(s)",
                            )
                        }
                    }
            } finally {
                timeoutJob.cancel()
                _state.update { it.copy(isScanning = false) }
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        _state.update { it.copy(isScanning = false) }
    }

    fun selectAndConnect(device: ScannedAxsDevice) {
        stopScan()
        scope.launch {
            deviceStore.saveSelectedDevice(device.address, device.name, device.serial)
            connectAndRead()
        }
    }

    fun connectAndRead() {
        scope.launch {
            opMutex.withLock {
                connectAndReadLocked()
            }
        }
    }

    private suspend fun connectAndReadLocked(): Boolean {
        val saved = _state.value.savedDevice
        if (saved == null) {
            _state.update { it.copy(statusMessage = "No derailleur selected — scan first") }
            return false
        }
        if (!bleClient.hasBlePermissions()) {
            _state.update { it.copy(statusMessage = "Bluetooth permissions not granted") }
            return false
        }

        requestBluetoothIfNeeded()
        _state.update { it.copy(isBusy = true, statusMessage = "Connecting to ${saved.name}…") }

        val ok = try {
            bleClient.connect(saved.address)
        } catch (e: Exception) {
            Timber.w(e, "BLE connect failed")
            _state.update { it.copy(isBusy = false, statusMessage = "Connect failed: ${e.message}") }
            return false
        }

        if (!ok) {
            _state.update {
                it.copy(
                    isBusy = false,
                    statusMessage = "Could not connect — wake derailleur (move bike / shift)",
                )
            }
            return false
        }

        val snapshot = bleClient.readSnapshot(saved.deviceKeyBytes)
        deviceStore.updateIdentity(
            serial = snapshot.serial,
            modelName = snapshot.modelName,
            firmware = snapshot.firmware?.versionText,
        )
        snapshot.microAdjust?.let { deviceStore.saveMicroAdjust(it) }

        val summary = buildString {
            append("Connected")
            snapshot.microAdjust?.let { append(" • Trim ${it.current}/${it.max}") }
            snapshot.batteryPercent?.let { append(" • $it%") }
        }
        _state.update {
            it.copy(
                isBusy = false,
                microAdjust = snapshot.microAdjust ?: it.microAdjust,
                batteryPercent = snapshot.batteryPercent ?: it.batteryPercent,
                rearGearFromBle = snapshot.drivetrainStatus?.gearRear ?: it.rearGearFromBle,
                statusMessage = summary,
            )
        }
        scheduleIdleDisconnect()
        return true
    }

    /**
     * Phase 1 on-device GATT probe: connects if needed, dumps all services, characteristics,
     * property flags (highlighting WRITABLE non-DFU targets), and decoded reads, and writes
     * a copy to app external files dir (`gatt_probe.txt`) for easy inspection via `adb pull`.
     */
    fun runGattProbe() {
        scope.launch {
            opMutex.withLock {
                val ready = if (bleClient.linkState.value == BleLinkState.READY) {
                    true
                } else {
                    connectAndReadLocked()
                }
                if (!ready) return@withLock

                _state.update { it.copy(isBusy = true, statusMessage = "Running read-only GATT probe…") }
                val report = bleClient.dumpGattReport(_state.value.savedDevice?.deviceKeyBytes)

                val outFile = runCatching {
                    val dir = context.getExternalFilesDir(null) ?: context.filesDir
                    File(dir, "gatt_probe.txt").apply { writeText(report) }
                }.getOrNull()

                Timber.i("GATT probe complete (${report.length} chars) saved=${outFile?.absolutePath}")
                _state.update {
                    it.copy(
                        isBusy = false,
                        gattProbeReport = report,
                        gattProbeFilePath = outFile?.absolutePath,
                        statusMessage = "GATT probe complete (${outFile?.name ?: "in memory"})",
                    )
                }
                scheduleIdleDisconnect()
            }
        }
    }

    /**
     * Runs offline SRAMBond v1 pairing (`d905ee52`). User must first hold the derailleur's
     * physical AXS button until its LED blinks.
     */
    fun runOfflineBond() {
        scope.launch {
            opMutex.withLock {
                val ready = if (bleClient.linkState.value == BleLinkState.READY) {
                    true
                } else {
                    connectAndReadLocked()
                }
                if (!ready) return@withLock

                _state.update { it.copy(isBusy = true, statusMessage = "Starting SRAMBond v1 handshake…") }
                try {
                    val key = bleClient.performCreateBond(
                        onStep = { step ->
                            _state.update { it.copy(statusMessage = step) }
                        },
                    )
                    deviceStore.saveDeviceKey(key)
                    // Immediately verify by reading encrypted d905000b
                    val snapshot = bleClient.readSnapshot(key)
                    snapshot.microAdjust?.let { deviceStore.saveMicroAdjust(it) }
                    _state.update {
                        it.copy(
                            isBusy = false,
                            microAdjust = snapshot.microAdjust ?: it.microAdjust,
                            rearGearFromBle = snapshot.drivetrainStatus?.gearRear,
                            statusMessage = "Bonded! Live gear=${snapshot.drivetrainStatus?.gearRear ?: "?"}",
                        )
                    }
                    scheduleIdleDisconnect()
                } catch (e: Exception) {
                    Timber.w(e, "SRAMBond failed")
                    _state.update {
                        it.copy(isBusy = false, statusMessage = "Bond failed: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Called from data field taps, full-screen adjuster buttons, or AXS Bonus Actions.
     */
    fun stepMicroAdjust(direction: MicroAdjustDirection) {
        scope.launch {
            opMutex.withLock {
                val ready = if (bleClient.linkState.value == BleLinkState.READY) {
                    true
                } else {
                    connectAndReadLocked()
                }
                if (!ready) {
                    notifyRide(
                        detail = "RD not connected — wake bike & retry",
                        isError = true,
                    )
                    playBeep(isError = true)
                    return@withLock
                }

                // Always read current position fresh before computing target
                val current = bleClient.readMicroAdjust() ?: _state.value.microAdjust
                if (current != null) {
                    deviceStore.saveMicroAdjust(current)
                    _state.update { it.copy(microAdjust = current) }
                }

                if (!_state.value.writeEnabled) {
                    val posText = current?.let { "${it.current} / ${it.max}" } ?: "--"
                    val msg = "Phase 1 Probe: Trim $posText (writes locked until GATT probe verified)"
                    _state.update { it.copy(statusMessage = msg) }
                    notifyRide(detail = "Trim $posText (probe mode)", isError = false)
                    playBeep(direction = direction)
                    scheduleIdleDisconnect()
                    return@withLock
                }

                if (current == null) {
                    notifyRide(detail = "Could not read d905000a", isError = true)
                    playBeep(isError = true)
                    return@withLock
                }

                val target = when (direction) {
                    MicroAdjustDirection.OUTBOARD -> current.current - 1
                    MicroAdjustDirection.INBOARD -> current.current + 1
                }
                if (target !in current.min..current.max) {
                    val limitLabel = if (direction == MicroAdjustDirection.OUTBOARD) "Min" else "Max"
                    _state.update { it.copy(statusMessage = "$limitLabel limit reached (${current.current}/${current.max})") }
                    notifyRide(detail = "$limitLabel limit (${current.current}/${current.max})", isError = true)
                    playBeep(isError = true)
                    scheduleIdleDisconnect()
                    return@withLock
                }

                // Phase 2 verified write hook will execute here and read back d905000a to confirm.
                scheduleIdleDisconnect()
            }
        }
    }

    fun disconnectNow() {
        idleDisconnectJob?.cancel()
        idleDisconnectJob = null
        scope.launch {
            bleClient.disconnect()
            releaseBluetoothIfHeld()
            _state.update { it.copy(statusMessage = "Disconnected (battery save)") }
        }
    }

    fun forgetDevice() {
        scope.launch {
            bleClient.disconnect()
            releaseBluetoothIfHeld()
            deviceStore.forgetDevice()
            _state.update {
                it.copy(
                    microAdjust = null,
                    batteryPercent = null,
                    rearGearFromBle = null,
                    gattProbeReport = null,
                    gattProbeFilePath = null,
                    statusMessage = "Device forgotten — scan to select a derailleur",
                )
            }
        }
    }

    private fun notifyRide(detail: String, isError: Boolean) {
        val ks = karooSystem ?: return
        if (!ks.connected) return
        ks.dispatch(
            InRideAlert(
                id = "karoo-adjust-feedback",
                icon = R.drawable.ic_adjust,
                title = context.getString(R.string.alert_title),
                detail = detail,
                autoDismissMs = 2_500L,
                backgroundColor = if (isError) R.color.alert_bg_error else R.color.alert_bg,
                textColor = R.color.alert_text,
            ),
        )
    }

    private fun playBeep(direction: MicroAdjustDirection? = null, isError: Boolean = false) {
        val ks = karooSystem ?: return
        if (!ks.connected) return
        val tones = when {
            isError -> listOf(
                PlayBeepPattern.Tone(320, 120),
                PlayBeepPattern.Tone(null, 60),
                PlayBeepPattern.Tone(240, 180),
            )
            direction == MicroAdjustDirection.INBOARD -> listOf(
                PlayBeepPattern.Tone(660, 70),
                PlayBeepPattern.Tone(880, 90),
            )
            else -> listOf(
                PlayBeepPattern.Tone(880, 70),
                PlayBeepPattern.Tone(660, 90),
            )
        }
        ks.dispatch(PlayBeepPattern(tones))
    }

    companion object {
        const val BT_RESOURCE_ID = "karoo-adjust-ble"
        private const val IDLE_DISCONNECT_MS = 60_000L
    }
}
