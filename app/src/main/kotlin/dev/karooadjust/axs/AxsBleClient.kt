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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class ScannedAxsDevice(
    val address: String,
    val name: String,
    val serial: String?,
    val rssi: Int,
    val hasSramCompanyId: Boolean,
    val lastSeenMs: Long = System.currentTimeMillis(),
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
 * Designed for Karoo 3 (Android 12 / API 31) and Karoo 2 (Android 8.1 / API 27)
 * while cleanly supporting Android 13+ APIs as well.
 */
class AxsBleClient(private val context: Context) {

    private val bluetoothManager: BluetoothManager?
        get() = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val adapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private val _linkState = MutableStateFlow(BleLinkState.DISCONNECTED)
    val linkState: StateFlow<BleLinkState> = _linkState.asStateFlow()

    private val gattMutex = Mutex()
    private var gatt: BluetoothGatt? = null
    private var connectedAddress: String? = null

    @Volatile private var pendingConnect: CompletableDeferred<Boolean>? = null
    @Volatile private var pendingDiscover: CompletableDeferred<Boolean>? = null
    @Volatile private var pendingMtu: CompletableDeferred<Int>? = null
    @Volatile private var pendingRead: CompletableDeferred<Pair<UUID, ByteArray?>>? = null
    @Volatile private var pendingWrite: CompletableDeferred<Pair<UUID, Int>>? = null
    @Volatile private var pendingDescriptorWrite: CompletableDeferred<Int>? = null

    private val notificationChannels = mutableMapOf<UUID, Channel<ByteArray>>()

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
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null || !hasBlePermissions()) {
            Timber.w("BLE scanner unavailable or permissions missing")
            close()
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
                Timber.e("BLE scan failed: errorCode=$errorCode")
                close(IllegalStateException("BLE scan failed (code $errorCode)"))
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        Timber.i("Starting SRAM AXS BLE scan")
        scanner.startScan(null, settings, callback)

        awaitClose {
            Timber.i("Stopping SRAM AXS BLE scan")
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
        val hasSramService = record?.serviceUuids?.any { parcelUuid ->
            val u = parcelUuid.uuid
            u == AxsUuids.SRAM_DEVICE_SERVICE || u == AxsUuids.SRAM_PRIMARY_SERVICE || AxsUuids.isSramVendorUuid(u)
        } == true

        if (!hasCompanyId && !nameLooksSram && !hasSramService) return null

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
        )
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            Timber.i("GATT connection state change: status=$status newState=$newState")
            if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                _linkState.value = BleLinkState.DISCOVERING
                pendingConnect?.complete(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                _linkState.value = BleLinkState.DISCONNECTED
                pendingConnect?.complete(false)
                pendingDiscover?.complete(false)
                pendingRead?.complete(UUID(0, 0) to null)
                pendingWrite?.complete(UUID(0, 0) to status)
                pendingDescriptorWrite?.complete(status)
                if (this@AxsBleClient.gatt === gatt) {
                    runCatching { gatt.close() }
                    this@AxsBleClient.gatt = null
                    connectedAddress = null
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            Timber.i("GATT services discovered: status=$status count=${gatt.services.size}")
            val ok = status == BluetoothGatt.GATT_SUCCESS
            if (ok) _linkState.value = BleLinkState.READY
            pendingDiscover?.complete(ok)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Timber.d("GATT MTU changed: mtu=$mtu status=$status")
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
    suspend fun connect(address: String, timeoutMs: Long = 15_000L): Boolean = gattMutex.withLock {
        if (connectedAddress == address && gatt != null && _linkState.value == BleLinkState.READY) {
            return@withLock true
        }
        closeLocked()

        val btAdapter = adapter ?: throw IllegalStateException("Bluetooth adapter unavailable")
        if (!hasBlePermissions()) throw SecurityException("Missing BLE permissions")

        val device = btAdapter.getRemoteDevice(address)
        _linkState.value = BleLinkState.CONNECTING
        val connectDef = CompletableDeferred<Boolean>()
        pendingConnect = connectDef

        val newGatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
            ?: run {
                _linkState.value = BleLinkState.DISCONNECTED
                pendingConnect = null
                return@withLock false
            }
        gatt = newGatt
        connectedAddress = address

        val connected = try {
            withTimeout(timeoutMs) { connectDef.await() }
        } catch (_: TimeoutCancellationException) {
            false
        } finally {
            pendingConnect = null
        }

        if (!connected) {
            closeLocked()
            return@withLock false
        }

        // Request larger MTU (helps 48-byte SRAMBond transport blobs arrive unfragmented)
        val mtuDef = CompletableDeferred<Int>()
        pendingMtu = mtuDef
        if (newGatt.requestMtu(247)) {
            withTimeoutOrNull(2_000L) { mtuDef.await() }
        }
        pendingMtu = null

        val discoverDef = CompletableDeferred<Boolean>()
        pendingDiscover = discoverDef
        if (!newGatt.discoverServices()) {
            pendingDiscover = null
            closeLocked()
            return@withLock false
        }
        val discovered = try {
            withTimeout(10_000L) { discoverDef.await() }
        } catch (_: TimeoutCancellationException) {
            false
        } finally {
            pendingDiscover = null
        }

        if (!discovered) {
            closeLocked()
            return@withLock false
        }
        true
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
            Timber.w("Timed out reading ${AxsUuids.shortLabel(charUuid)}")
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
            return false
        }

        return try {
            val (uuid, status) = withTimeout(timeoutMs) { def.await() }
            uuid == charUuid && status == BluetoothGatt.GATT_SUCCESS
        } catch (_: TimeoutCancellationException) {
            Timber.w("Timed out writing ${AxsUuids.shortLabel(charUuid)}")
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
                withTimeoutOrNull(4_000L) { def.await() }
            }
            pendingDescriptorWrite = null
        }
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
                    Timber.w(it, "Failed decrypting d905000b (key may be stale after phone re-bond)")
                }.getOrNull()
            }
        } else {
            null
        }

        AxsSnapshot(
            serial = serialBytes?.let { ProtobufCodec.decodeSerial(it)?.toString() },
            modelId = modelId,
            modelName = modelId?.let { AxsUuids.modelName(it) ?: "Model #$it" },
            firmware = fwBytes?.let { ProtobufCodec.decodeFirmwareRecord(it) },
            batteryPercent = batteryBytes?.firstOrNull()?.let { it.toInt() and 0xFF },
            microAdjust = microAdjustBytes?.let { ProtobufCodec.decodeMicroAdjust(it) },
            usageRecord = usageBytes?.let { ProtobufCodec.decodeUsageRecord(it) },
            drivetrainStatus = status,
        )
    }

    /** Fast single read of plaintext MicroAdjust (`d905000a`). */
    suspend fun readMicroAdjust(): MicroAdjustState? {
        val raw = readCharacteristic(AxsUuids.MICRO_ADJUST_CHAR) ?: return null
        return ProtobufCodec.decodeMicroAdjust(raw)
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
            if (notified != null) return notified
            // Fallback for stacks that allow plain read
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

            onStep("Waiting for derailleur DH public key…")
            val devicePublicKey = nextResponse()
            val sharedSecret = SramBond.computeSharedSecret(privateKey, devicePublicKey)

            onStep("Receiving 48-byte encrypted device key…")
            var blob = nextResponse()
            var reads = 1
            while (blob.size < SramBond.TRANSPORT_BLOB_LENGTH) {
                if (reads >= 8) {
                    throw IllegalStateException(
                        "Incomplete transport blob (${blob.size}/${SramBond.TRANSPORT_BLOB_LENGTH}B after $reads reads)",
                    )
                }
                val chunk = nextResponse()
                blob += chunk
                reads++
            }

            val deviceKey = SramBond.decryptTransportedKey(
                sharedSecret,
                blob.copyOfRange(0, SramBond.TRANSPORT_BLOB_LENGTH),
            )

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
     * property flags (highlighting WRITABLE characteristics), and reads all safe readable values.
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
                    // Tiny breathing room for the low-power AXS MCU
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
            AxsUuids.MICRO_ADJUST_CHAR -> ProtobufCodec.decodeMicroAdjust(bytes)?.let {
                "MicroAdjust current=${it.current} (min=${it.min}, max=${it.max})"
            }
            AxsUuids.USAGE_RECORD_CHAR -> ProtobufCodec.decodeUsageRecord(bytes)?.let {
                "Shifts=${it.shiftCount}, Uptime=${it.uptimeSeconds}s"
            }
            AxsUuids.LIVE_STATE_CHAR -> if (deviceKey != null) {
                runCatching {
                    val pt = SramBond.decryptFrame(deviceKey, bytes)
                    val st = ProtobufCodec.decodeDrivetrainStatus(pt)
                    "Decrypted: gearRear=${st?.gearRear}, gearFront=${st?.gearFront}, trimRear=${st?.trimRear} (pt=${ByteUtils.bytesToHex(pt, " ")})"
                }.getOrElse { "Encrypted (decrypt failed: ${it.message})" }
            } else {
                "Encrypted (${bytes.size}B — bond required to decrypt)"
            }
            else -> null
        }
    }
}
