package dev.karooadjust.axs

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ScannedAxsDevice(
    val address: String,
    val name: String,
    val serial: String?,
    val rssi: Int,
    val hasSramCompanyId: Boolean,
    val isConnectable: Boolean = true,
    val advertisedServices: List<String> = emptyList(),
    val lastSeenMs: Long = System.currentTimeMillis(),
)

data class ConnectResult(
    val success: Boolean,
    val detail: String,
    val lastGattStatus: Int? = null,
    val serviceCount: Int = 0,
)

data class MicroAdjustWriteResult(
    val success: Boolean,
    val confirmedState: MicroAdjustState?,
    val detail: String,
)

data class AxsSnapshot(
    val serial: String?,
    val modelId: Int?,
    val modelName: String?,
    val firmware: AxsFirmwareInfo?,
    val batteryPercent: Int?,
    val microAdjust: MicroAdjustState?,
    val usageRecord: AxsUsageRecord?,
    val drivetrainStatus: DrivetrainStatus?,
)

enum class BleLinkState {
    DISCONNECTED,
    CONNECTING,
    DISCOVERING,
    READY,
}

/**
 * Coroutine-serialized Android BLE GATT client tailored for SRAM AXS components.
 *
 * Key Android 12 / Nordic nRF52 reliability details handled here:
 *  - Caches and connects using the live [BluetoothDevice] from [ScanResult] (so the stack
 *    knows its Random Static address type rather than assuming Public via getRemoteDevice).
 *  - Runs a brief scan-before-connect when no fresh ScanResult is cached.
 *  - Waits briefly after stopping BLE scans before calling connectGatt (avoids GATT status 133).
 *  - Runs discoverServices() BEFORE optional requestMtu(247) so MTU negotiation cannot block discovery.
 *  - Retries transient GATT errors (133 / 8 / 62) with clean gatt.close() between attempts.
 */
class AxsBleClient(private val context: Context) {

    private val bluetoothManager: BluetoothManager?
        get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val _linkState = MutableStateFlow(BleLinkState.DISCONNECTED)
    val linkState: StateFlow<BleLinkState> = _linkState.asStateFlow()

    private val _debugLogs = MutableStateFlow<List<String>>(emptyList())
    val debugLogs: StateFlow<List<String>> = _debugLogs.asStateFlow()

    private val gattMutex = Mutex()
    private var gatt: BluetoothGatt? = null
    private var connectedAddress: String? = null

    /** Live BluetoothDevice objects seen in recent BLE scans (preserves Random Static address type). */
    private val scannedDeviceCache = ConcurrentHashMap<String, Pair<BluetoothDevice, Long>>()

    @Volatile private var pendingConnect: CompletableDeferred<Pair<Boolean, Int>>? = null
    @Volatile private var pendingDiscover: CompletableDeferred<Pair<Boolean, Int>>? = null
    @Volatile private var pendingMtu: CompletableDeferred<Int>? = null
    @Volatile private var pendingRead: CompletableDeferred<Pair<UUID, ByteArray?>>? = null
    @Volatile private var pendingWrite: CompletableDeferred<Pair<UUID, Int>>? = null
    @Volatile private var pendingDescriptorWrite: CompletableDeferred<Int>? = null

    private val notificationChannels = mutableMapOf<UUID, Channel<ByteArray>>()

    private fun logBle(msg: String) {
        Timber.i("[AXS-BLE] %s", msg)
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        _debugLogs.update { prev -> (prev + "$ts $msg").takeLast(40) }
    }

    fun clearLogs() {
        _debugLogs.value = emptyList()
    }

    fun hasBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    /**
     * Scans for SRAM AXS BLE devices (Company ID `0x0933`, local name `"SRAM ..."`,
     * or SRAM vendor services). Emits updates as devices are seen.
     */
    @SuppressLint("MissingPermission")
    fun scanSramDevices(): Flow<ScannedAxsDevice> = callbackFlow {
        val btAdapter = adapter
        val scanner = btAdapter?.bluetoothLeScanner
        if (btAdapter == null || !btAdapter.isEnabled) {
            logBle("Scan aborted: Bluetooth adapter disabled")
            close(IllegalStateException("Bluetooth is turned off"))
            return@callbackFlow
        }
        if (scanner == null || !hasBlePermissions()) {
            logBle("Scan aborted: scanner unavailable or permissions missing")
            close(IllegalStateException("BLE permissions missing"))
            return@callbackFlow
        }

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                parseSramScanResult(result)?.let { trySend(it) }
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { r -> parseSramScanResult(r)?.let { trySend(it) } }
            }

            override fun onScanFailed(errorCode: Int) {
                logBle("Scan failed: errorCode=$errorCode")
                close(IllegalStateException("BLE scan failed (code $errorCode)"))
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        logBle("Starting BLE scan (adapter enabled=${btAdapter.isEnabled})")
        scanner.startScan(null, settings, callback)

        awaitClose {
            logBle("Stopping BLE scan")
            runCatching { scanner.stopScan(callback) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun parseSramScanResult(result: ScanResult): ScannedAxsDevice? {
        val record = result.scanRecord
        val hasCompanyId = record?.getManufacturerSpecificData(AxsUuids.SRAM_COMPANY_ID) != null
        val name = record?.deviceName ?: result.device.name ?: ""
        val nameLooksSram = name.startsWith("SRAM", ignoreCase = true) ||
            name.contains("AXS", ignoreCase = true)
        val services = record?.serviceUuids?.map { AxsUuids.shortLabel(it.uuid) } ?: emptyList()
        val hasSramService = record?.serviceUuids?.any { parcelUuid ->
            val u = parcelUuid.uuid
            u == AxsUuids.SRAM_DEVICE_SERVICE || u == AxsUuids.SRAM_PRIMARY_SERVICE || AxsUuids.isSramVendorUuid(u)
        } == true

        if (!hasCompanyId && !nameLooksSram && !hasSramService) return null

        val connectable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            result.isConnectable
        } else {
            true
        }

        val now = System.currentTimeMillis()
        val prev = scannedDeviceCache[result.device.address]
        scannedDeviceCache[result.device.address] = result.device to now
        if (prev == null) {
            logBle("Found '$name' ${result.device.address} rssi=${result.rssi} conn=$connectable svcs=$services")
        }

        val serial = Regex("^SRAM\\s+(\\d+)$", RegexOption.IGNORE_CASE)
            .find(name.trim())
            ?.groupValues
            ?.getOrNull(1)

        return ScannedAxsDevice(
            address = result.device.address,
            name = name.ifBlank { "SRAM ${result.device.address.takeLast(5)}" },
            serial = serial,
            rssi = result.rssi,
            hasSramCompanyId = hasCompanyId,
            isConnectable = connectable,
            advertisedServices = services,
            lastSeenMs = now,
        )
    }

    /**
     * Scans briefly for a specific BLE address so the Bluetooth controller refreshes
     * its Random Static address type and verifies the peripheral is awake & connectable.
     */
    @SuppressLint("MissingPermission")
    private suspend fun scanForDevice(address: String, timeoutMs: Long = 6_000L): Pair<BluetoothDevice?, Boolean> {
        val btAdapter = adapter ?: return null to false
        val scanner = btAdapter.bluetoothLeScanner ?: return null to false
        if (!btAdapter.isEnabled || !hasBlePermissions()) return null to false

        logBle("Pre-connect scan for $address (${timeoutMs}ms)…")
        val found = withTimeoutOrNull(timeoutMs) {
            callbackFlow {
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (result.device.address.equals(address, ignoreCase = true)) {
                            val connectable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                result.isConnectable
                            } else {
                                true
                            }
                            scannedDeviceCache[address] = result.device to System.currentTimeMillis()
                            trySend(result.device to connectable)
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        logBle("Pre-connect scan failed code=$errorCode")
                        close()
                    }
                }
                val settings = ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build()
                scanner.startScan(null, settings, cb)
                awaitClose { runCatching { scanner.stopScan(cb) } }
            }.filter { (_, connectable) -> connectable }.firstOrNull()
        }

        if (found != null) {
            logBle("Pre-connect hit $address connectable=${found.second}")
            // Give the Android BLE controller time to finish tearing down the scan
            delay(350L)
            return found
        }

        // Check if we saw it as non-connectable or cached earlier
        val cached = scannedDeviceCache[address]?.first
        logBle("Pre-connect scan timed out for $address (cached=${cached != null})")
        return cached to false
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            logBle("onConnectionStateChange: status=$status (${gattStatusName(status)}) newState=$newState")
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                _linkState.value = BleLinkState.DISCOVERING
                pendingConnect?.complete(true to status)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                _linkState.value = BleLinkState.DISCONNECTED
                pendingConnect?.complete(false to status)
                pendingDiscover?.complete(false to status)
                pendingRead?.complete(UUID(0, 0) to null)
                pendingWrite?.complete(UUID(0, 0) to status)
                pendingDescriptorWrite?.complete(status)
                if (this@AxsBleClient.gatt === gatt) {
                    synchronized(notificationChannels) {
                        notificationChannels.values.forEach { it.close() }
                        notificationChannels.clear()
                    }
                    runCatching { gatt.close() }
                    this@AxsBleClient.gatt = null
                    connectedAddress = null
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            logBle("onServicesDiscovered: status=$status (${gattStatusName(status)}) services=${gatt.services.size}")
            val ok = status == BluetoothGatt.GATT_SUCCESS
            if (ok) _linkState.value = BleLinkState.READY
            pendingDiscover?.complete(ok to status)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            logBle("onMtuChanged: mtu=$mtu status=$status")
            pendingMtu?.complete(mtu)
        }

        // API 33+ read callback
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            val payload = if (status == BluetoothGatt.GATT_SUCCESS) value.copyOf() else null
            pendingRead?.complete(characteristic.uuid to payload)
        }

        // Pre-API-33 read callback (Karoo 3 API 31, Karoo 2 API 27)
        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicRead(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            val payload = if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value?.copyOf() else null
            pendingRead?.complete(characteristic.uuid to payload)
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            pendingWrite?.complete(characteristic.uuid to status)
        }

        override fun onDescriptorWrite(
            gatt: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            pendingDescriptorWrite?.complete(status)
        }

        // API 33+ notify callback
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            synchronized(notificationChannels) {
                notificationChannels[characteristic.uuid]?.trySend(value.copyOf())
            }
        }

        // Pre-API-33 notify callback (Karoo 3 API 31, Karoo 2 API 27)
        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in API 33")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            val bytes = characteristic.value?.copyOf() ?: return
            synchronized(notificationChannels) {
                notificationChannels[characteristic.uuid]?.trySend(bytes)
            }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun connect(address: String, timeoutMs: Long = 12_000L): ConnectResult = gattMutex.withLock {
        if (connectedAddress == address && gatt != null && _linkState.value == BleLinkState.READY) {
            return@withLock ConnectResult(true, "Already connected", 0, gatt?.services?.size ?: 0)
        }
        closeLocked()

        val btAdapter = adapter
            ?: return@withLock ConnectResult(false, "Bluetooth adapter unavailable")
        if (!btAdapter.isEnabled) {
            logBle("Connect aborted: Bluetooth adapter disabled")
            return@withLock ConnectResult(false, "Bluetooth is OFF on Karoo")
        }
        if (!hasBlePermissions()) {
            return@withLock ConnectResult(false, "Missing BLE permissions")
        }

        var lastError = "Connection failed"
        var lastStatus: Int? = null

        for (attempt in 1..3) {
            if (attempt > 1) {
                logBle("Retry attempt $attempt/3 for $address…")
                delay(700L)
            }

            // Ensure we have a fresh ScanResult BluetoothDevice so the stack knows its Random Static address type
            val cachedEntry = scannedDeviceCache[address]
            val cacheFresh = cachedEntry != null && (System.currentTimeMillis() - cachedEntry.second) < 10_000L
            val device: BluetoothDevice = if (cacheFresh && attempt == 1) {
                // Brief settle delay in case user just stopped an active UI scan
                delay(300L)
                cachedEntry!!.first
            } else {
                val (scannedDev, _) = scanForDevice(address, timeoutMs = 6_000L)
                scannedDev ?: btAdapter.getRemoteDevice(address)
            }

            _linkState.value = BleLinkState.CONNECTING
            val connectDef = CompletableDeferred<Pair<Boolean, Int>>()
            pendingConnect = connectDef

            logBle("Attempt $attempt: connectGatt(addr=$address, autoConnect=false, TRANSPORT_LE)")
            val newGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            if (newGatt == null) {
                _linkState.value = BleLinkState.DISCONNECTED
                pendingConnect = null
                lastError = "connectGatt returned null"
                continue
            }
            gatt = newGatt
            connectedAddress = address

            val connectOutcome = try {
                withTimeout(timeoutMs) { connectDef.await() }
            } catch (_: TimeoutCancellationException) {
                logBle("Attempt $attempt: connectGatt timed out after ${timeoutMs}ms")
                null
            } finally {
                pendingConnect = null
            }

            if (connectOutcome == null || !connectOutcome.first) {
                lastStatus = connectOutcome?.second
                lastError = if (connectOutcome == null) {
                    "Connect timed out (check phone AXS app is closed & RD is awake)"
                } else {
                    "GATT connect failed: status=${connectOutcome.second} (${gattStatusName(connectOutcome.second)})"
                }
                closeLocked()
                continue
            }

            // Brief settle delay before service discovery (helps Android 12 + Nordic BLE)
            delay(250L)

            val discoverDef = CompletableDeferred<Pair<Boolean, Int>>()
            pendingDiscover = discoverDef
            logBle("Attempt $attempt: discoverServices()")
            if (!newGatt.discoverServices()) {
                pendingDiscover = null
                lastError = "discoverServices() returned false"
                closeLocked()
                continue
            }

            val discoverOutcome = try {
                withTimeout(10_000L) { discoverDef.await() }
            } catch (_: TimeoutCancellationException) {
                logBle("Attempt $attempt: discoverServices timed out")
                null
            } finally {
                pendingDiscover = null
            }

            if (discoverOutcome == null || !discoverOutcome.first) {
                lastStatus = discoverOutcome?.second
                lastError = if (discoverOutcome == null) {
                    "Service discovery timed out"
                } else {
                    "Service discovery failed: status=${discoverOutcome.second} (${gattStatusName(discoverOutcome.second)})"
                }
                closeLocked()
                continue
            }

            val svcCount = newGatt.services.size
            logBle("Connected & ready: $svcCount services discovered")
            return@withLock ConnectResult(
                success = true,
                detail = "Connected ($svcCount services)",
                lastGattStatus = 0,
                serviceCount = svcCount,
            )
        }

        ConnectResult(success = false, detail = lastError, lastGattStatus = lastStatus)
    }

    @SuppressLint("MissingPermission")
    suspend fun disconnect() = gattMutex.withLock {
        closeLocked()
    }

    @SuppressLint("MissingPermission")
    private fun closeLocked() {
        val current = gatt
        gatt = null
        connectedAddress = null
        _linkState.value = BleLinkState.DISCONNECTED
        synchronized(notificationChannels) {
            notificationChannels.values.forEach { it.close() }
            notificationChannels.clear()
        }
        if (current != null) {
            runCatching { current.disconnect() }
            runCatching { current.close() }
        }
    }

    private fun findCharacteristic(uuid: UUID, serviceUuid: UUID? = null): BluetoothGattCharacteristic? {
        val current = gatt ?: return null
        return if (serviceUuid != null) {
            current.getService(serviceUuid)?.getCharacteristic(uuid)
        } else {
            current.services.firstNotNullOfOrNull { it.getCharacteristic(uuid) }
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun readCharacteristic(
        charUuid: UUID,
        serviceUuid: UUID? = null,
        timeoutMs: Long = 4_000L,
    ): ByteArray? = gattMutex.withLock {
        readCharacteristicLocked(charUuid, serviceUuid, timeoutMs)
    }

    @SuppressLint("MissingPermission")
    private suspend fun readCharacteristicLocked(
        charUuid: UUID,
        serviceUuid: UUID? = null,
        timeoutMs: Long = 4_000L,
    ): ByteArray? {
        val current = gatt ?: return null
        val ch = findCharacteristic(charUuid, serviceUuid) ?: return null
        if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) == 0) return null

        val def = CompletableDeferred<Pair<UUID, ByteArray?>>()
        pendingRead = def
        if (!current.readCharacteristic(ch)) {
            pendingRead = null
            return null
        }
        return try {
            val (uuid, value) = withTimeout(timeoutMs) { def.await() }
            if (uuid == charUuid) value else null
        } catch (_: TimeoutCancellationException) {
            logBle("Timed out reading ${AxsUuids.shortLabel(charUuid)}")
            null
        } finally {
            pendingRead = null
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun writeCharacteristic(
        charUuid: UUID,
        payload: ByteArray,
        serviceUuid: UUID? = null,
        withResponse: Boolean = true,
        timeoutMs: Long = 5_000L,
    ): Boolean = gattMutex.withLock {
        writeCharacteristicLocked(charUuid, payload, serviceUuid, withResponse, timeoutMs)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun writeCharacteristicLocked(
        charUuid: UUID,
        payload: ByteArray,
        serviceUuid: UUID? = null,
        withResponse: Boolean = true,
        timeoutMs: Long = 5_000L,
    ): Boolean {
        // Hard safety check — never allow writes to Nordic DFU / bootloader paths
        AxsUuids.assertSafeToWrite(charUuid)

        val current = gatt ?: return false
        val ch = findCharacteristic(charUuid, serviceUuid) ?: return false
        val writeType = if (withResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        }

        val def = CompletableDeferred<Pair<UUID, Int>>()
        pendingWrite = def

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            current.writeCharacteristic(ch, payload, writeType) == BluetoothGatt.GATT_SUCCESS
        } else {
            ch.writeType = writeType
            ch.value = payload
            current.writeCharacteristic(ch)
        }

        if (!started) {
            pendingWrite = null
            logBle("writeCharacteristic(${AxsUuids.shortLabel(charUuid)}, ${payload.size}B) returned false (stack busy?)")
            return false
        }

        return try {
            val (uuid, status) = withTimeout(timeoutMs) { def.await() }
            logBle("onCharacteristicWrite(${AxsUuids.shortLabel(uuid)}): status=$status (${gattStatusName(status)})")
            uuid == charUuid && status == BluetoothGatt.GATT_SUCCESS
        } catch (_: TimeoutCancellationException) {
            logBle("Timed out writing ${AxsUuids.shortLabel(charUuid)}")
            false
        } finally {
            pendingWrite = null
        }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun setNotificationsLocked(
        charUuid: UUID,
        serviceUuid: UUID?,
        enable: Boolean,
    ): Channel<ByteArray>? {
        val current = gatt ?: return null
        val ch = findCharacteristic(charUuid, serviceUuid) ?: return null

        val channel = if (enable) {
            Channel<ByteArray>(capacity = Channel.UNLIMITED).also {
                synchronized(notificationChannels) { notificationChannels[charUuid] = it }
            }
        } else {
            synchronized(notificationChannels) { notificationChannels.remove(charUuid)?.close() }
            null
        }

        current.setCharacteristicNotification(ch, enable)

        val cccd = ch.getDescriptor(AxsUuids.CCCD_DESCRIPTOR)
        if (cccd != null) {
            val value = when {
                !enable -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ->
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            }
            val def = CompletableDeferred<Int>()
            pendingDescriptorWrite = def
            val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                current.writeDescriptor(cccd, value) == BluetoothGatt.GATT_SUCCESS
            } else {
                cccd.value = value
                current.writeDescriptor(cccd)
            }
            if (started) {
                val status = withTimeoutOrNull(4_000L) { def.await() }
                logBle("CCCD ${AxsUuids.shortLabel(charUuid)} enable=$enable status=$status")
            } else {
                logBle("writeDescriptor CCCD ${AxsUuids.shortLabel(charUuid)} returned false")
            }
            pendingDescriptorWrite = null
        }
        if (enable) delay(100L)
        return channel
    }

    /**
     * Reads all verified plaintext telemetry + optional encrypted drivetrain state (if `deviceKey` supplied).
     */
    suspend fun readSnapshot(deviceKey: ByteArray?): AxsSnapshot = gattMutex.withLock {
        val serialBytes = readCharacteristicLocked(AxsUuids.SERIAL_NUMBER_CHAR)
        val modelBytes = readCharacteristicLocked(AxsUuids.MODEL_ID_CHAR)
        val fwBytes = readCharacteristicLocked(AxsUuids.DEVICE_RECORD_CHAR)
        val batteryBytes = readCharacteristicLocked(AxsUuids.BATTERY_LEVEL_CHAR)
        val microAdjustBytes = readCharacteristicLocked(AxsUuids.MICRO_ADJUST_CHAR)
        val usageBytes = readCharacteristicLocked(AxsUuids.USAGE_RECORD_CHAR)

        val modelId = modelBytes?.let { ProtobufCodec.decodeModelId(it) }
        val status = if (deviceKey != null) {
            readCharacteristicLocked(AxsUuids.LIVE_STATE_CHAR)?.let { frame ->
                runCatching {
                    val plaintext = SramBond.decryptFrame(deviceKey, frame)
                    ProtobufCodec.decodeDrivetrainStatus(plaintext)
                }.onFailure {
                    logBle("Failed decrypting d905000b: ${it.message}")
                }.getOrNull()
            }
        } else {
            null
        }

        val config = microAdjustBytes?.let { ProtobufCodec.decodeDrivetrainConfigPlaintext(it) }
        val liveTrim = ProtobufCodec.combineMicroAdjust(config, status)
        logBle(
            "Snapshot: serial=${serialBytes?.let { ProtobufCodec.decodeSerial(it) }} model=$modelId " +
                "cfg=${config?.totalFront}x${config?.totalRear}(maxTrim=${config?.trimCount}) " +
                "live=G${status?.gearRear} trim=${status?.trimRear}",
        )

        AxsSnapshot(
            serial = serialBytes?.let { ProtobufCodec.decodeSerial(it)?.toString() },
            modelId = modelId,
            modelName = modelId?.let { AxsUuids.modelName(it) ?: "Model #$it" },
            firmware = fwBytes?.let { ProtobufCodec.decodeFirmwareRecord(it) },
            batteryPercent = batteryBytes?.firstOrNull()?.let { it.toInt() and 0xFF },
            microAdjust = liveTrim,
            usageRecord = usageBytes?.let { ProtobufCodec.decodeUsageRecord(it) },
            drivetrainStatus = status,
        )
    }

    /** Reads live MicroAdjust (`rd_trim` from encrypted `d905000b` + max trim from `d905000a`). */
    suspend fun readMicroAdjust(deviceKey: ByteArray? = null): MicroAdjustState? = gattMutex.withLock {
        readLiveMicroAdjustLocked(deviceKey)
    }

    /** Fast single read of encrypted `d905000b` (`drivetrain_status`: gear + live trim). */
    suspend fun readLiveDrivetrainStatus(deviceKey: ByteArray): DrivetrainStatus? = gattMutex.withLock {
        val frame = readCharacteristicLocked(AxsUuids.LIVE_STATE_CHAR) ?: return@withLock null
        runCatching {
            ProtobufCodec.decodeDrivetrainStatus(SramBond.decryptFrame(deviceKey, frame))
        }.onFailure {
            logBle("Failed decrypting d905000b: ${it.message}")
        }.getOrNull()
    }

    /**
     * Subscribes to `d905000b` (`drivetrain_status`) notifications so the derailleur
     * pushes an immediate ping whenever the rider shifts or clicks MicroAdjust on the shifters.
     */
    suspend fun enableLiveStateNotifications(): Channel<ByteArray>? = gattMutex.withLock {
        setNotificationsLocked(AxsUuids.LIVE_STATE_CHAR, serviceUuid = null, enable = true)
    }

    suspend fun disableLiveStateNotifications() = gattMutex.withLock {
        setNotificationsLocked(AxsUuids.LIVE_STATE_CHAR, serviceUuid = null, enable = false)
    }

    private suspend fun readLiveMicroAdjustLocked(deviceKey: ByteArray?): MicroAdjustState? {
        val cfg = readCharacteristicLocked(AxsUuids.MICRO_ADJUST_CHAR)
            ?.let { ProtobufCodec.decodeDrivetrainConfigPlaintext(it) }
        if (deviceKey == null) return null
        val frame = readCharacteristicLocked(AxsUuids.LIVE_STATE_CHAR) ?: return null
        val status = runCatching {
            ProtobufCodec.decodeDrivetrainStatus(SramBond.decryptFrame(deviceKey, frame))
        }.getOrNull() ?: return null
        return ProtobufCodec.combineMicroAdjust(cfg, status)
    }

    /** Preferred payload shape once verified on hardware for this session. */
    @Volatile private var preferredTrimFullMessage: Boolean? = null

    /**
     * Writes a new MicroAdjust trim step to encrypted `d905000b` (`drivetrain_status`,
     * properties `[R,W,N]`) sealed with `deviceKey` via AES-128-EAX, then verifies the
     * change by reading back plaintext `d905000a`.
     */
    suspend fun writeMicroAdjust(
        deviceKey: ByteArray,
        targetTrim: Int,
    ): MicroAdjustWriteResult = gattMutex.withLock {
        val before = readLiveMicroAdjustLocked(deviceKey)
            ?: return@withLock MicroAdjustWriteResult(false, null, "Could not read current MicroAdjust (d905000b)")

        if (targetTrim !in before.min..before.max) {
            return@withLock MicroAdjustWriteResult(
                false,
                before,
                "Target $targetTrim outside bounds ${before.min}..${before.max}",
            )
        }
        if (targetTrim == before.current) {
            return@withLock MicroAdjustWriteResult(true, before, "Already at $targetTrim")
        }

        // Read current drivetrain_status so full-message fallback preserves exact gearFront & gearRear
        val currentStatus = readCharacteristicLocked(AxsUuids.LIVE_STATE_CHAR)?.let { frame ->
            runCatching {
                ProtobufCodec.decodeDrivetrainStatus(SramBond.decryptFrame(deviceKey, frame))
            }.getOrNull()
        }

        suspend fun tryWrite(label: String, plaintext: ByteArray): Pair<Boolean, MicroAdjustState?> {
            val sealed = SramBond.encryptFrame(deviceKey, plaintext)
            logBle("Write MicroAdjust ($label) pt=${ByteUtils.bytesToHex(plaintext)} (${sealed.size}B) -> d905000b")
            val writeOk = writeCharacteristicLocked(
                charUuid = AxsUuids.LIVE_STATE_CHAR,
                payload = sealed,
                serviceUuid = null,
                withResponse = true,
            )
            logBle("Write MicroAdjust ($label) gattOk=$writeOk")
            if (!writeOk) return false to null

            // Allow derailleur motor/state machine to apply step, then read back d905000b
            delay(350L)
            val after = readLiveMicroAdjustLocked(deviceKey)
            logBle("Readback d905000b after $label: before=${before.current} after=${after?.current}")
            return (after?.current == targetTrim) to after
        }

        val tryOrder = when (preferredTrimFullMessage) {
            true -> listOf(true, false)
            false -> listOf(false, true)
            null -> listOf(false, true) // Try minimal field-22-only first, then full status
        }

        var lastAfter: MicroAdjustState? = before
        for (useFull in tryOrder) {
            val plaintext = if (useFull && currentStatus != null) {
                ProtobufCodec.encodeDrivetrainStatus(currentStatus.copy(trimRear = targetTrim))
            } else if (!useFull) {
                ProtobufCodec.encodeDrivetrainTrimOnly(targetTrim)
            } else {
                continue
            }
            val label = if (useFull) "full-status" else "trim-only"
            val (moved, after) = tryWrite(label, plaintext)
            if (after != null) lastAfter = after
            if (moved) {
                preferredTrimFullMessage = useFull
                return@withLock MicroAdjustWriteResult(
                    success = true,
                    confirmedState = after,
                    detail = "Trim ${before.current} -> ${after?.current}/${before.max} ($label)",
                )
            }
        }

        MicroAdjustWriteResult(
            success = false,
            confirmedState = lastAfter,
            detail = "d905000b write did not move trim (stayed ${lastAfter?.current}/${before.max})",
        )
    }

    /**
     * Performs the verified offline SRAMBond v1 pairing handshake on `d905ee52`
     * (PROTOCOL.md §6). Component must be in pairing mode (AXS button held until blinking).
     */
    suspend fun performCreateBond(
        onStep: (String) -> Unit = {},
        timeoutMs: Long = 6_000L,
    ): ByteArray = gattMutex.withLock {
        val svc = AxsUuids.SRAMBOND_V1_SERVICE
        val chr = AxsUuids.SRAMBOND_V1_BOND_CHAR

        val channel = setNotificationsLocked(chr, svc, enable = true)
            ?: throw IllegalStateException("SRAMBond v1 characteristic d905ee52 not found on device")

        suspend fun nextResponse(): ByteArray {
            val notified = withTimeoutOrNull(timeoutMs) { channel.receive() }
            if (notified != null) {
                logBle("SRAMBond notify (${notified.size}B): ${ByteUtils.bytesToHex(notified)}")
                return notified
            }
            return readCharacteristicLocked(chr, svc, timeoutMs)
                ?: throw IllegalStateException(
                    "No response on d905ee52 within ${timeoutMs}ms. Make sure the AXS LED is blinking (pairing mode).",
                )
        }

        try {
            onStep("Sending SRAMBond init…")
            check(writeCharacteristicLocked(chr, SramBond.INIT_PAYLOAD, svc, withResponse = true)) {
                "Failed writing SRAMBond INIT to d905ee52"
            }

            val privateKey = SramBond.generatePrivateKey()
            val publicKey = SramBond.computePublicKey(privateKey)
            onStep("Sending client DH public key…")
            check(writeCharacteristicLocked(chr, publicKey, svc, withResponse = true)) {
                "Failed writing client DH public key to d905ee52"
            }

            onStep("Waiting for derailleur DH key & bond blob…")
            // The derailleur streams devicePublicKey(16B) + encryptedKeyBlob(48B) = 64B total.
            // Over MTU=23, BLE notifications may arrive either split (16 + 20 + 20 + 8) or
            // coalesced (20 + 20 + 20 + 4), so buffer the stream before slicing.
            val totalNeeded = SramBond.KEY_LENGTH + SramBond.TRANSPORT_BLOB_LENGTH
            var stream = ByteArray(0)
            var reads = 0
            while (stream.size < totalNeeded) {
                if (reads >= 10) {
                    throw IllegalStateException(
                        "Incomplete SRAMBond stream (${stream.size}/${totalNeeded}B after $reads packets)",
                    )
                }
                val chunk = nextResponse()
                stream += chunk
                reads++
                if (stream.size >= SramBond.KEY_LENGTH && stream.size < totalNeeded) {
                    onStep("Receiving bond blob (${stream.size - SramBond.KEY_LENGTH}/${SramBond.TRANSPORT_BLOB_LENGTH}B)…")
                }
            }

            val devicePublicKey = stream.copyOfRange(0, SramBond.KEY_LENGTH)
            val blob = stream.copyOfRange(SramBond.KEY_LENGTH, totalNeeded)
            val sharedSecret = SramBond.computeSharedSecret(privateKey, devicePublicKey)
            val deviceKey = SramBond.decryptTransportedKey(sharedSecret, blob)

            onStep("Finalizing bond (0x73)…")
            check(writeCharacteristicLocked(chr, SramBond.FINALIZE_PAYLOAD, svc, withResponse = true)) {
                "Failed writing SRAMBond FINALIZE to d905ee52"
            }

            onStep("Bonded!")
            deviceKey
        } finally {
            setNotificationsLocked(chr, svc, enable = false)
        }
    }

    /**
     * Phase 1 Read-Only GATT Probe: enumerates every service & characteristic, records exact
     * property flags (highlighting WRITABLE non-DFU characteristics), and reads all safe readable values.
     * NEVER issues any GATT writes.
     */
    suspend fun dumpGattReport(deviceKey: ByteArray?): String = gattMutex.withLock {
        val current = gatt ?: return@withLock "Not connected to any BLE device."
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val sb = StringBuilder()
        sb.appendLine("=== Karoo Adjust — SRAM AXS GATT Probe ===")
        sb.appendLine("Timestamp : $ts")
        sb.appendLine("Address   : $connectedAddress")
        sb.appendLine("Bonded Key: ${if (deviceKey != null) "present" else "none"}")
        sb.appendLine("Services  : ${current.services.size}")
        sb.appendLine()

        val writableChars = mutableListOf<String>()

        for (service in current.services) {
            sb.appendLine("[SERVICE] ${AxsUuids.shortLabel(service.uuid)}  (${AxsUuids.describe(service.uuid)})")
            sb.appendLine("  full: ${service.uuid}")
            for (ch in service.characteristics) {
                val props = formatProperties(ch.properties)
                val isWritable = (ch.properties and (
                    BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE or
                        BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE
                    )) != 0
                val isDfu = service.uuid == AxsUuids.NORDIC_DFU_SERVICE ||
                    ch.uuid == AxsUuids.BUTTONLESS_DFU_CONTROL_POINT

                val tag = when {
                    isDfu -> " [DFU-FORBIDDEN]"
                    isWritable -> " [WRITABLE]"
                    else -> ""
                }
                sb.appendLine("  * ${AxsUuids.shortLabel(ch.uuid)}  props=[$props]$tag  (${AxsUuids.describe(ch.uuid)})")
                if (isWritable && !isDfu) {
                    writableChars.add("${AxsUuids.shortLabel(service.uuid)} / ${AxsUuids.shortLabel(ch.uuid)} [$props] (${AxsUuids.describe(ch.uuid)})")
                }

                if (!isDfu && (ch.properties and BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
                    val value = readCharacteristicLocked(ch.uuid, service.uuid, timeoutMs = 2_500L)
                    if (value != null) {
                        sb.appendLine("      raw (${value.size}B): ${ByteUtils.bytesToHex(value, " ")}")
                        decodeHint(ch.uuid, value, deviceKey)?.let { hint ->
                            sb.appendLine("      decoded : $hint")
                        }
                    } else {
                        sb.appendLine("      raw     : <read failed / not permitted>")
                    }
                    delay(20L)
                }
            }
            sb.appendLine()
        }

        sb.appendLine("=== SUMMARY: WRITABLE NON-DFU CHARACTERISTICS (${writableChars.size}) ===")
        if (writableChars.isEmpty()) {
            sb.appendLine("  (none discovered)")
        } else {
            writableChars.forEach { sb.appendLine("  - $it") }
        }
        sb.toString()
    }

    private fun formatProperties(props: Int): String {
        val list = mutableListOf<String>()
        if ((props and BluetoothGattCharacteristic.PROPERTY_READ) != 0) list.add("R")
        if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) list.add("W")
        if ((props and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) list.add("WNR")
        if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) list.add("N")
        if ((props and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) list.add("I")
        if ((props and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE) != 0) list.add("SW")
        return list.joinToString(",")
    }

    private fun decodeHint(uuid: UUID, bytes: ByteArray, deviceKey: ByteArray?): String? {
        return when (uuid) {
            AxsUuids.BATTERY_LEVEL_CHAR -> bytes.firstOrNull()?.let { "${it.toInt() and 0xFF}%" }
            AxsUuids.SERIAL_NUMBER_CHAR -> ProtobufCodec.decodeSerial(bytes)?.let { "Serial $it" }
            AxsUuids.MODEL_ID_CHAR -> ProtobufCodec.decodeModelId(bytes)?.let { id ->
                "Model $id (${AxsUuids.modelName(id) ?: "unknown"})"
            }
            AxsUuids.DEVICE_RECORD_CHAR -> ProtobufCodec.decodeFirmwareRecord(bytes)?.let {
                "FW ${it.versionText} (${it.buildId ?: "no build id"})"
            }
            AxsUuids.MICRO_ADJUST_CHAR -> ProtobufCodec.decodeDrivetrainConfigPlaintext(bytes)?.let {
                "DrivetrainConfig: ${it.totalFront}x${it.totalRear}, maxTrim=${it.trimCount}"
            }
            AxsUuids.USAGE_RECORD_CHAR -> ProtobufCodec.decodeUsageRecord(bytes)?.let {
                "Shifts=${it.shiftCount}, Uptime=${it.uptimeSeconds}s"
            }
            AxsUuids.LIVE_STATE_CHAR -> decodeEncryptedHint(bytes, deviceKey, isLiveState = true)
            else -> if (AxsUuids.isSramVendorUuid(uuid) && bytes.size >= SramBond.NONCE_LENGTH + SramBond.TAG_LENGTH) {
                decodeEncryptedHint(bytes, deviceKey, isLiveState = false)
            } else {
                null
            }
        }
    }

    private fun decodeEncryptedHint(bytes: ByteArray, deviceKey: ByteArray?, isLiveState: Boolean): String {
        if (deviceKey == null) {
            return "Encrypted (${bytes.size}B = 16B nonce + ${bytes.size - 32}B pt + 16B tag — bond to decrypt)"
        }
        return runCatching {
            val pt = SramBond.decryptFrame(deviceKey, bytes)
            val fields = ProtobufCodec.parse(pt)
            val fieldSummary = fields?.joinToString(", ") { f ->
                if (f.varintValue != null) {
                    "f${f.fieldNumber}=${f.varintValue}"
                } else {
                    "f${f.fieldNumber}=0x${ByteUtils.bytesToHex(f.bytesValue ?: ByteArray(0))}"
                }
            } ?: "<non-protobuf>"
            if (isLiveState) {
                val st = ProtobufCodec.decodeDrivetrainStatus(pt)
                "DECRYPTED (${pt.size}B): gearRear=${st?.gearRear}, gearFront=${st?.gearFront}, trimRear=${st?.trimRear} | proto=[$fieldSummary] | hex=${ByteUtils.bytesToHex(pt, " ")}"
            } else {
                "DECRYPTED (${pt.size}B): proto=[$fieldSummary] | hex=${ByteUtils.bytesToHex(pt, " ")}"
            }
        }.getOrElse { "Decrypt failed (${bytes.size}B): ${it.message}" }
    }

    private fun gattStatusName(status: Int): String = when (status) {
        0 -> "SUCCESS"
        8 -> "CONN_TIMEOUT"
        19 -> "PEER_TERMINATED"
        22 -> "LOCAL_HOST_TERMINATED"
        34 -> "LMP_RESPONSE_TIMEOUT"
        62 -> "CONN_FAIL_ESTABLISH"
        133 -> "GATT_ERROR_133"
        257 -> "GATT_FAILURE"
        else -> "ERR_$status"
    }
}
