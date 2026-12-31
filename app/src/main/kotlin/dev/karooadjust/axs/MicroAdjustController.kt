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
    val statusMessage: String = "Ready",
    val gattProbeReport: String? = null,
    val gattProbeFilePath: String? = null,
    /** True when `d905000b` BLE notifications are active and pushing live trim updates automatically. */
    val isAutoRefreshing: Boolean = false,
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
    private var liveNotifyJob: Job? = null
    private var cachedMaxTrim: Int? = null
    private var btRequested = false

    init {
        scope.launch {
            deviceStore.savedDerailleur.collect { saved ->
                saved?.cachedMicroAdjust?.max?.let { if (cachedMaxTrim == null) cachedMaxTrim = it }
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
                if (link == BleLinkState.DISCONNECTED) {
                    liveNotifyJob?.cancel()
                    liveNotifyJob = null
                }
                _state.update {
                    it.copy(
                        linkState = link,
                        isAutoRefreshing = if (link == BleLinkState.DISCONNECTED) false else it.isAutoRefreshing,
                    )
                }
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

    fun selectDeviceForPairing(device: ScannedAxsDevice) {
        stopScan()
        scope.launch {
            deviceStore.saveSelectedDevice(device.address, device.name, device.serial)
            val immediateSaved = SavedDerailleur(
                address = device.address,
                name = device.name,
                serial = device.serial,
                modelName = null,
                firmware = null,
                deviceKeyHex = null,
                cachedMicroAdjust = null,
            )
            _state.update {
                it.copy(
                    savedDevice = immediateSaved,
                    statusMessage = "Selected ${device.name} — ready to pair",
                )
            }
        }
    }

    fun selectAndConnect(device: ScannedAxsDevice) {
        selectDeviceForPairing(device)
    }

    /**
     * Refreshes live trim immediately: if already connected and bonded, performs a fast
     * single read of `d905000b` (~80ms) and ensures auto-refresh notifications are active;
     * otherwise reconnects cleanly and reads a fresh snapshot.
     */
    fun refreshNow(showRideAlert: Boolean = false) {
        scope.launch {
            opMutex.withLock {
                val saved = _state.value.savedDevice
                val key = saved?.deviceKeyBytes
                if (saved != null && key != null && bleClient.linkState.value == BleLinkState.READY) {
                    _state.update { it.copy(isBusy = true, statusMessage = "Refreshing…") }
                    val status = bleClient.readLiveDrivetrainStatus(key)
                    if (status?.trimRear != null) {
                        val trim = MicroAdjustState(
                            min = 1,
                            current = status.trimRear,
                            max = cachedMaxTrim ?: _state.value.microAdjust?.max ?: 29,
                        )
                        deviceStore.saveMicroAdjust(trim)
                        _state.update {
                            it.copy(
                                isBusy = false,
                                microAdjust = trim,
                                rearGearFromBle = status.gearRear ?: it.rearGearFromBle,
                                statusMessage = "Live • ${trim.current}/${trim.max}",
                            )
                        }
                        if (liveNotifyJob?.isActive != true) {
                            startLiveStateListenerLocked(key)
                        }
                        scheduleIdleDisconnect()
                        if (showRideAlert) {
                            notifyRide("${trim.current} / ${trim.max} (${trim.offsetLabel})", isError = false)
                        }
                        return@withLock
                    }
                    // Fall through to full reconnect if the fast read failed (stale connection)
                }

                val ok = connectAndReadLocked()
                if (showRideAlert) {
                    val trim = _state.value.microAdjust
                    if (ok && trim != null) {
                        notifyRide("${trim.current} / ${trim.max} (${trim.offsetLabel})", isError = false)
                    } else {
                        notifyRide("Wake bike & retry", isError = true)
                    }
                }
            }
        }
    }

    fun connectAndRead() {
        refreshNow(showRideAlert = false)
    }

    private suspend fun startLiveStateListenerLocked(deviceKey: ByteArray) {
        liveNotifyJob?.cancel()
        liveNotifyJob = null
        val channel = bleClient.enableLiveStateNotifications()
        if (channel == null) {
            _state.update { it.copy(isAutoRefreshing = false) }
            return
        }
        _state.update { it.copy(isAutoRefreshing = true) }
        liveNotifyJob = scope.launch {
            try {
                for (firstPayload in channel) {
                    // Coalesce rapid multi-click shifter bursts into one crisp read
                    delay(120L)
                    var latestPayload = firstPayload
                    while (true) {
                        val next = channel.tryReceive().getOrNull() ?: break
                        latestPayload = next
                    }

                    // Try decoding inline if RD sent a full encrypted frame; otherwise re-read d905000b
                    val status = if (latestPayload.size >= 33) {
                        runCatching {
                            ProtobufCodec.decodeDrivetrainStatus(SramBond.decryptFrame(deviceKey, latestPayload))
                        }.getOrNull()
                    } else {
                        null
                    } ?: bleClient.readLiveDrivetrainStatus(deviceKey)

                    if (status != null) {
                        val newTrim = status.trimRear?.let { currentTrim ->
                            MicroAdjustState(
                                min = 1,
                                current = currentTrim,
                                max = cachedMaxTrim ?: _state.value.microAdjust?.max ?: 29,
                            )
                        }
                        if (newTrim != null) {
                            deviceStore.saveMicroAdjust(newTrim)
                        }
                        Timber.i("Live notify update: gear=G${status.gearRear} trim=${newTrim?.current}/${newTrim?.max}")
                        _state.update { cur ->
                            cur.copy(
                                microAdjust = newTrim ?: cur.microAdjust,
                                rearGearFromBle = status.gearRear ?: cur.rearGearFromBle,
                                statusMessage = newTrim?.let { "Live • ${it.current}/${it.max}" } ?: cur.statusMessage,
                            )
                        }
                        scheduleIdleDisconnect()
                    }
                }
            } finally {
                _state.update { it.copy(isAutoRefreshing = false) }
            }
        }
    }

    private suspend fun connectAndReadLocked(overrideDevice: SavedDerailleur? = null): Boolean {
        val saved = overrideDevice ?: _state.value.savedDevice
        if (saved == null) {
            _state.update { it.copy(statusMessage = "No derailleur selected — scan first") }
            return false
        }
        if (!bleClient.hasBlePermissions()) {
            _state.update { it.copy(statusMessage = "Bluetooth permissions not granted") }
            return false
        }

        requestBluetoothIfNeeded()
        if (!bleClient.isBluetoothEnabled()) {
            // Give Karoo OS a moment after RequestBluetooth to bring up the adapter
            delay(500L)
        }
        _state.update { it.copy(isBusy = true, statusMessage = "Connecting to ${saved.name}…") }

        val result = try {
            bleClient.connect(saved.address)
        } catch (e: Exception) {
            Timber.w(e, "BLE connect failed")
            _state.update { it.copy(isBusy = false, statusMessage = "Connect error: ${e.message}") }
            return false
        }

        if (!result.success) {
            _state.update {
                it.copy(
                    isBusy = false,
                    statusMessage = "Connect failed: ${result.detail}",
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
        snapshot.microAdjust?.let {
            cachedMaxTrim = it.max
            deviceStore.saveMicroAdjust(it)
        }

        val summary = buildString {
            append("Connected")
            snapshot.microAdjust?.let { append(" • Trim ${it.current}/${it.max}") }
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
        saved.deviceKeyBytes?.let { startLiveStateListenerLocked(it) }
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
     *
     * Connects cleanly WITHOUT running `readSnapshot()` first (some AXS derailleurs do not
     * answer `d905000a` while in pairing mode, which would leave Android's BluetoothGatt busy).
     */
    fun runOfflineBond() {
        scope.launch {
            opMutex.withLock {
                val saved = _state.value.savedDevice
                if (saved == null) {
                    _state.update { it.copy(statusMessage = "No derailleur selected — scan first") }
                    return@withLock
                }
                requestBluetoothIfNeeded()
                _state.update { it.copy(isBusy = true, statusMessage = "Connecting for SRAMBond…") }

                // Always start from a fresh GATT handle so no prior stalled read can block writes
                bleClient.disconnect()
                delay(250L)

                val conn = try {
                    bleClient.connect(saved.address)
                } catch (e: Exception) {
                    _state.update { it.copy(isBusy = false, statusMessage = "Bond connect error: ${e.message}") }
                    return@withLock
                }
                if (!conn.success) {
                    _state.update { it.copy(isBusy = false, statusMessage = "Bond connect failed: ${conn.detail}") }
                    return@withLock
                }

                _state.update { it.copy(statusMessage = "Starting SRAMBond v1 handshake…") }
                try {
                    val key = bleClient.performCreateBond(
                        onStep = { step ->
                            _state.update { it.copy(statusMessage = step) }
                        },
                    )
                    deviceStore.saveDeviceKey(key)
                    // Give the derailleur a moment to leave pairing mode, then read snapshot + encrypted d905000b
                    delay(400L)
                    val snapshot = bleClient.readSnapshot(key)
                    deviceStore.updateIdentity(
                        serial = snapshot.serial,
                        modelName = snapshot.modelName,
                        firmware = snapshot.firmware?.versionText,
                    )
                    snapshot.microAdjust?.let {
                        cachedMaxTrim = it.max
                        deviceStore.saveMicroAdjust(it)
                    }
                    _state.update {
                        it.copy(
                            isBusy = false,
                            microAdjust = snapshot.microAdjust ?: it.microAdjust,
                            batteryPercent = snapshot.batteryPercent ?: it.batteryPercent,
                            rearGearFromBle = snapshot.drivetrainStatus?.gearRear,
                            statusMessage = snapshot.microAdjust?.let { t -> "Paired • Trim ${t.current}/${t.max}" } ?: "Paired!",
                        )
                    }
                    startLiveStateListenerLocked(key)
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

                val deviceKey = _state.value.savedDevice?.deviceKeyBytes
                // Always read current position fresh from encrypted d905000b before computing target
                val current = bleClient.readMicroAdjust(deviceKey) ?: _state.value.microAdjust
                if (current != null) {
                    deviceStore.saveMicroAdjust(current)
                    _state.update { it.copy(microAdjust = current) }
                }

                if (deviceKey == null) {
                    val posText = current?.let { "${it.current} / ${it.max}" } ?: "--"
                    val msg = "Pair (SRAMBond) first to adjust (Trim $posText)"
                    _state.update { it.copy(statusMessage = msg) }
                    notifyRide(detail = "Pair SRAMBond first", isError = true)
                    playBeep(isError = true)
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

                _state.update {
                    it.copy(
                        isBusy = true,
                        statusMessage = "Adjusting ${current.current} → $target…",
                    )
                }
                val writeResult = bleClient.writeMicroAdjust(deviceKey, target)
                writeResult.confirmedState?.let { confirmed ->
                    deviceStore.saveMicroAdjust(confirmed)
                }
                _state.update {
                    it.copy(
                        isBusy = false,
                        microAdjust = writeResult.confirmedState ?: it.microAdjust,
                        statusMessage = writeResult.detail,
                    )
                }
                if (writeResult.success) {
                    val after = writeResult.confirmedState
                    notifyRide(
                        detail = "${current.current} → ${after?.current ?: target} / ${current.max}",
                        isError = false,
                    )
                    playBeep(direction = direction)
                } else {
                    notifyRide(detail = writeResult.detail, isError = true)
                    playBeep(isError = true)
                }
                scheduleIdleDisconnect()
            }
        }
    }

    fun disconnectNow() {
        idleDisconnectJob?.cancel()
        idleDisconnectJob = null
        liveNotifyJob?.cancel()
        liveNotifyJob = null
        scope.launch {
            bleClient.disconnect()
            releaseBluetoothIfHeld()
            _state.update { it.copy(isAutoRefreshing = false, statusMessage = "Sleeping — tap Refresh") }
        }
    }

    fun forgetDevice() {
        liveNotifyJob?.cancel()
        liveNotifyJob = null
        cachedMaxTrim = null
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
                    isAutoRefreshing = false,
                    statusMessage = "Ready to scan",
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
        private const val IDLE_DISCONNECT_MS = 90_000L
    }
}
