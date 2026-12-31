package dev.karooadjust.axs

import java.util.UUID

/**
 * Verified SRAM AXS BLE GATT UUIDs and safety guardrails.
 *
 * Vendor UUID layout (confirmed against real hardware in GaborWnuk/sram-axs):
 *   d905XXXX-90aa-4c7c-b036-1e01fb8eb7ee
 */
object AxsUuids {
    /** Bluetooth SIG company identifier assigned to SRAM LLC. */
    const val SRAM_COMPANY_ID = 0x0933

    const val SRAM_UUID_SUFFIX = "-90aa-4c7c-b036-1e01fb8eb7ee"
    private const val SIG_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"

    fun sramUuid(shortHex: String): UUID =
        UUID.fromString("d905${shortHex.lowercase()}$SRAM_UUID_SUFFIX")

    fun sigUuid(shortHex: String): UUID =
        UUID.fromString("0000${shortHex.lowercase()}$SIG_UUID_SUFFIX")

    // Standard Bluetooth SIG services & characteristics
    val DEVICE_INFO_SERVICE: UUID = sigUuid("180a")
    val MANUFACTURER_NAME_CHAR: UUID = sigUuid("2a29")
    val BATTERY_SERVICE: UUID = sigUuid("180f")
    val BATTERY_LEVEL_CHAR: UUID = sigUuid("2a19")
    val CCCD_DESCRIPTOR: UUID = sigUuid("2902")

    // SRAM SIG member service (0xFE51) & plaintext device identity
    val SRAM_DEVICE_SERVICE: UUID = sigUuid("fe51")
    val SERIAL_NUMBER_CHAR: UUID = sramUuid("fe54")      // LE uint32
    val MODEL_ID_CHAR: UUID = sramUuid("fe56")           // LE uint16
    val DEVICE_RECORD_CHAR: UUID = sramUuid("fe58")      // Firmware triplet @5 + ASCII git build ID

    // SRAM primary vendor service & drivetrain characteristics
    val SRAM_PRIMARY_SERVICE: UUID = sramUuid("0001")
    val DEVICE_DESCRIPTOR_CHAR: UUID = sramUuid("0002")
    val USAGE_RECORD_CHAR: UUID = sramUuid("0003")       // 54B plaintext: shift counter @50, uptime @46..47
    val MICRO_ADJUST_CHAR: UUID = sramUuid("000a")       // Plaintext drivetrain_config: 23=fd_gears, 24=rd_gears, 25=rd_num_trim
    val LIVE_STATE_CHAR: UUID = sramUuid("000b")         // AES-EAX encrypted drivetrain_status: 20=fd_pos, 21=rd_pos, 22=rd_trim
    val TIMING_CONFIG_CHAR: UUID = sramUuid("0025")      // AES-EAX encrypted timing/multishift config
    val LIVE_STATE_ALT_CHAR: UUID = sramUuid("0054")     // AES-EAX encrypted live state alt (notifies 0xff)

    // AXS Bus Tunnel (used by official app after SRAMBond v2 for queries & MicroAdjust)
    val ADEA_BUS_7726_SERVICE: UUID = UUID.fromString("adee0001-7726-453c-a069-007ea97a0add")
    val ADEA_BUS_7726_TX_CHAR: UUID = UUID.fromString("adee0002-7726-453c-a069-007ea97a0add")
    val ADEA_BUS_7726_RX_CHAR: UUID = UUID.fromString("adee0003-7726-453c-a069-007ea97a0add")
    val ADEA_BUS_7727_SERVICE: UUID = UUID.fromString("adee0001-7727-453c-a069-007ea97a0add")
    val ADEA_BUS_7727_TX_CHAR: UUID = UUID.fromString("adee0002-7727-453c-a069-007ea97a0add")
    val ADEA_BUS_7727_RX_CHAR: UUID = UUID.fromString("adee0003-7727-453c-a069-007ea97a0add")

    val SRAM_IDENTITY_SERVICE: UUID = sramUuid("fff0")
    val SRAM_IDENTITY_NOTIFY_CHAR: UUID = sramUuid("fff1")
    val SRAM_IDENTITY_PROTO_CHAR: UUID = sramUuid("fff2")

    // SRAMBond v1 (verified offline DH + AES-EAX create-bond)
    val SRAMBOND_V1_SERVICE: UUID = sramUuid("ee51")
    val SRAMBOND_V1_BOND_CHAR: UUID = sramUuid("ee52")
    val SRAMBOND_V1_TOKEN_CHAR: UUID = sramUuid("ee53")

    // SRAMBond v2 (challenge / KEX / create-bond)
    val SRAMBOND_V2_SERVICE: UUID = sramUuid("ee58")
    val SRAMBOND_V2_CHALLENGE_CHAR: UUID = sramUuid("ee59")
    val SRAMBOND_V2_KEX_CHAR: UUID = sramUuid("ee5a")
    val SRAMBOND_V2_CREATE_BOND_CHAR: UUID = sramUuid("ee5b")

    // Hard safety denylist — NEVER write here (reboots component into Nordic DFU bootloader)
    val NORDIC_DFU_SERVICE: UUID = sigUuid("fe59")
    val BUTTONLESS_DFU_CONTROL_POINT: UUID =
        UUID.fromString("8ec90003-f315-4f60-9fb8-838830daea50")
    val LEGACY_DFU_CONTROL_POINT: UUID =
        UUID.fromString("00001531-1212-efde-1523-785feabcd123")

    private val FORBIDDEN_WRITE_UUIDS: Set<UUID> = setOf(
        NORDIC_DFU_SERVICE,
        BUTTONLESS_DFU_CONTROL_POINT,
        LEGACY_DFU_CONTROL_POINT,
    )

    /** Guardrail called before every GATT write to guarantee DFU paths are never touched. */
    fun assertSafeToWrite(characteristicUuid: UUID) {
        if (characteristicUuid in FORBIDDEN_WRITE_UUIDS) {
            throw SecurityException(
                "Refusing to write to forbidden DFU/bootloader characteristic: $characteristicUuid",
            )
        }
    }

    fun isSramVendorUuid(uuid: UUID): Boolean =
        uuid.toString().lowercase().endsWith(SRAM_UUID_SUFFIX)

    fun shortLabel(uuid: UUID): String {
        val str = uuid.toString().lowercase()
        return when {
            str.endsWith(SIG_UUID_SUFFIX) && str.startsWith("0000") -> "0x${str.substring(4, 8)}"
            str.startsWith("d905") && str.endsWith(SRAM_UUID_SUFFIX) -> str.substring(0, 8)
            else -> str
        }
    }

    fun describe(uuid: UUID): String = KNOWN_NAMES[uuid] ?: shortLabel(uuid)

    private val KNOWN_NAMES: Map<UUID, String> = mapOf(
        DEVICE_INFO_SERVICE to "Device Information (SIG)",
        MANUFACTURER_NAME_CHAR to "Manufacturer Name",
        BATTERY_SERVICE to "Battery Service (SIG)",
        BATTERY_LEVEL_CHAR to "Battery Level",
        SRAM_DEVICE_SERVICE to "SRAM Device Service (0xFE51)",
        SERIAL_NUMBER_CHAR to "SRAM Serial Number (u32le)",
        MODEL_ID_CHAR to "SRAM Model ID (u16le)",
        DEVICE_RECORD_CHAR to "SRAM Firmware + Build ID",
        SRAM_PRIMARY_SERVICE to "SRAM Primary Service",
        DEVICE_DESCRIPTOR_CHAR to "SRAM Device Descriptor",
        USAGE_RECORD_CHAR to "SRAM Usage Record (shift count / uptime)",
        MICRO_ADJUST_CHAR to "SRAM Drivetrain Config (plaintext: fd/rd gears, maxTrim)",
        LIVE_STATE_CHAR to "SRAM Live State (encrypted drivetrain_status: gear & trim)",
        TIMING_CONFIG_CHAR to "SRAM Timing / Multishift Config (encrypted)",
        LIVE_STATE_ALT_CHAR to "SRAM Live State Alt (encrypted)",
        ADEA_BUS_7726_SERVICE to "AXS Bus Tunnel 7726 Service",
        ADEA_BUS_7726_TX_CHAR to "AXS Bus Tunnel 7726 TX (W,WNR)",
        ADEA_BUS_7726_RX_CHAR to "AXS Bus Tunnel 7726 Status/RX (N)",
        ADEA_BUS_7727_SERVICE to "AXS Bus Tunnel 7727 Service",
        ADEA_BUS_7727_TX_CHAR to "AXS Bus Tunnel 7727 TX (W,WNR)",
        ADEA_BUS_7727_RX_CHAR to "AXS Bus Tunnel 7727 Reply RX (N)",
        SRAM_IDENTITY_SERVICE to "SRAM Identity Service",
        SRAM_IDENTITY_NOTIFY_CHAR to "SRAM fff1",
        SRAM_IDENTITY_PROTO_CHAR to "SRAM Identity Protobuf",
        SRAMBOND_V1_SERVICE to "SRAMBond v1 Service",
        SRAMBOND_V1_BOND_CHAR to "SRAMBond v1 Bond/Data",
        SRAMBOND_V1_TOKEN_CHAR to "SRAMBond v1 Token",
        SRAMBOND_V2_SERVICE to "SRAMBond v2 Service",
        SRAMBOND_V2_CHALLENGE_CHAR to "SRAMBond v2 Challenge",
        SRAMBOND_V2_KEX_CHAR to "SRAMBond v2 KEX",
        SRAMBOND_V2_CREATE_BOND_CHAR to "SRAMBond v2 Create-Bond",
        NORDIC_DFU_SERVICE to "Nordic Secure DFU [DO NOT WRITE]",
        BUTTONLESS_DFU_CONTROL_POINT to "Buttonless DFU Control Point [DO NOT WRITE]",
        LEGACY_DFU_CONTROL_POINT to "Legacy DFU Control Point [DO NOT WRITE]",
    )

    /** Known SRAM AXS product IDs from `d905fe56`. */
    fun modelName(modelId: Int): String? = KNOWN_MODELS[modelId]

    private val KNOWN_MODELS: Map<Int, String> = mapOf(
        7 to "Quarq DZero Power Meter",
        1000 to "eTap AXS Rear Derailleur",
        1002 to "eTap AXS Front Derailleur",
        1004 to "AXS Drop-Bar Shifter (R)",
        1005 to "AXS Drop-Bar Shifter (L)",
        1015 to "AXS Controller (R)",
        1016 to "AXS Controller",
        1018 to "Reverb AXS Seatpost",
        1038 to "Flight Attendant Fork",
        1039 to "Flight Attendant Shock",
        1044 to "AXS Controller (L)",
        1052 to "Quarq DUB Power Meter",
        1075 to "GX Eagle Transmission RD (RD-GX-E-B1)",
        1096 to "Force AXS Controller (L)",
        1097 to "Force AXS Controller (R)",
        1103 to "Force AXS RD Max 36T",
        1105 to "Force AXS Front Derailleur",
        1119 to "TyreWiz 2",
    )
}
