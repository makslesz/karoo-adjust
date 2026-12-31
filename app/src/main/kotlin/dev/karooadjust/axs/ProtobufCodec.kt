package dev.karooadjust.axs

import java.io.ByteArrayOutputStream

data class ProtobufField(
    val fieldNumber: Int,
    val wireType: Int,
    val varintValue: Long? = null,
    val bytesValue: ByteArray? = null,
)

data class MicroAdjustState(
    val min: Int,
    val current: Int,
    val max: Int,
) {
    val canStepOutboard: Boolean get() = current > min
    val canStepInboard: Boolean get() = current < max
    val fraction: Float get() = if (max > min) (current - min).toFloat() / (max - min).toFloat() else 0.5f
    val totalSteps: Int get() = (max - min + 1).coerceAtLeast(1)
    val center: Int get() = (min + max) / 2
    val offsetFromCenter: Int get() = current - center
    val offsetLabel: String
        get() = when {
            offsetFromCenter == 0 -> "CENTER"
            offsetFromCenter < 0 -> "$offsetFromCenter OUT"
            else -> "+$offsetFromCenter IN"
        }
}

data class DrivetrainStatus(
    val gearFront: Int? = null,
    val gearRear: Int? = null,
    val trimRear: Int? = null,
)

data class DrivetrainConfig(
    val totalFront: Int? = null,
    val totalRear: Int? = null,
    val trimCount: Int? = null,
)

data class AxsFirmwareInfo(
    val major: Int,
    val minor: Int,
    val patch: Int,
    val buildId: String?,
) {
    val versionText: String get() = "$major.$minor.$patch"
}

data class AxsUsageRecord(
    val shiftCount: Int,
    val uptimeSeconds: Int,
)

/**
 * Lightweight, zero-dependency Protocol Buffers wire parser & writer for SRAM AXS messages.
 */
object ProtobufCodec {

    fun parse(data: ByteArray): List<ProtobufField>? {
        val fields = mutableListOf<ProtobufField>()
        var pos = 0

        while (pos < data.size) {
            val (tag, nextAfterTag) = readVarint(data, pos) ?: return null
            pos = nextAfterTag
            val fieldNumber = (tag ushr 3).toInt()
            val wireType = (tag and 0x07L).toInt()
            if (fieldNumber <= 0) return null

            when (wireType) {
                0 -> { // Varint
                    val (v, nextPos) = readVarint(data, pos) ?: return null
                    fields.add(ProtobufField(fieldNumber, wireType, varintValue = v))
                    pos = nextPos
                }
                1 -> { // 64-bit fixed
                    if (pos + 8 > data.size) return null
                    fields.add(
                        ProtobufField(
                            fieldNumber,
                            wireType,
                            bytesValue = data.copyOfRange(pos, pos + 8),
                        ),
                    )
                    pos += 8
                }
                2 -> { // Length-delimited
                    val (lenLong, nextAfterLen) = readVarint(data, pos) ?: return null
                    val len = lenLong.toInt()
                    if (len < 0 || nextAfterLen + len > data.size) return null
                    fields.add(
                        ProtobufField(
                            fieldNumber,
                            wireType,
                            bytesValue = data.copyOfRange(nextAfterLen, nextAfterLen + len),
                        ),
                    )
                    pos = nextAfterLen + len
                }
                5 -> { // 32-bit fixed
                    if (pos + 4 > data.size) return null
                    fields.add(
                        ProtobufField(
                            fieldNumber,
                            wireType,
                            bytesValue = data.copyOfRange(pos, pos + 4),
                        ),
                    )
                    pos += 4
                }
                else -> return null
            }
        }

        return fields
    }

    fun encodeVarintFields(fields: List<Pair<Int, Long>>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((fieldNumber, value) in fields) {
            writeVarint(out, (fieldNumber.toLong() shl 3) or 0L)
            writeVarint(out, value)
        }
        return out.toByteArray()
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var pos = start
        while (pos < data.size && shift < 64) {
            val b = data[pos].toInt() and 0xFF
            result = result or ((b and 0x7F).toLong() shl shift)
            pos++
            if ((b and 0x80) == 0) return result to pos
            shift += 7
        }
        return null
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                return
            }
            out.write(((v.toInt() and 0x7F) or 0x80))
            v = v ushr 7
        }
    }

    /**
     * Decodes `d905000a` plaintext `drivetrain_config` protobuf:
     *   field 23 = fd_num_gears (1 for 1x, 2 for 2x)
     *   field 24 = rd_num_gears (e.g. 12 for 12-speed cassette)
     *   field 25 = rd_num_trim  (total MicroAdjust steps, e.g. 29 on Force/Road AXS, 23 on Transmission)
     *
     * Note: Actual LIVE current MicroAdjust step lives in encrypted `d905000b` field 22 (`rd_trim`)!
     */
    fun decodeDrivetrainConfigPlaintext(payload: ByteArray): DrivetrainConfig? =
        decodeDrivetrainConfig(payload)

    /**
     * Builds [MicroAdjustState] from static `d905000a` config (`rd_num_trim` max) and
     * live encrypted `d905000b` `drivetrain_status` (`rd_trim` current).
     */
    fun combineMicroAdjust(config: DrivetrainConfig?, status: DrivetrainStatus?): MicroAdjustState? {
        val current = status?.trimRear ?: return null
        val max = config?.trimCount ?: maxOf(29, current)
        return MicroAdjustState(min = 1, current = current, max = max)
    }

    /** Legacy helper retained for decoding raw `23/24/25` payloads in tests. */
    fun decodeMicroAdjust(payload: ByteArray): MicroAdjustState? {
        val fields = parse(payload) ?: return null
        val byField = fields.filter { it.wireType == 0 && it.varintValue != null }
            .associate { it.fieldNumber to it.varintValue!!.toInt() }
        val min = byField[23] ?: return null
        val current = byField[24] ?: return null
        val max = byField[25] ?: return null
        return MicroAdjustState(min = min, current = current, max = max)
    }

    fun encodeMicroAdjust(state: MicroAdjustState): ByteArray =
        encodeVarintFields(
            listOf(
                23 to state.min.toLong(),
                24 to state.current.toLong(),
                25 to state.max.toLong(),
            ),
        )

    fun encodeMicroAdjustCurrentOnly(current: Int): ByteArray =
        encodeVarintFields(listOf(24 to current.toLong()))

    /** Encodes a `drivetrain_status` (`d905000b`) update carrying only `rd_trim` (field 22). */
    fun encodeDrivetrainTrimOnly(trimRear: Int): ByteArray =
        encodeVarintFields(listOf(22 to trimRear.toLong()))

    /** Encodes a full `drivetrain_status` (`d905000b`) message preserving current gear positions. */
    fun encodeDrivetrainStatus(status: DrivetrainStatus): ByteArray {
        val fields = mutableListOf<Pair<Int, Long>>()
        status.gearFront?.let { fields += 20 to it.toLong() }
        status.gearRear?.let { fields += 21 to it.toLong() }
        status.trimRear?.let { fields += 22 to it.toLong() }
        return encodeVarintFields(fields)
    }

    /**
     * Decodes decrypted `d905000b` `drivetrain_status` protobuf:
     *   field 20 = fd_position, field 21 = rd_position (gear), field 22 = rd_trim
     */
    fun decodeDrivetrainStatus(plaintext: ByteArray): DrivetrainStatus? {
        val fields = parse(plaintext) ?: return null
        val byField = fields.filter { it.wireType == 0 && it.varintValue != null }
            .associate { it.fieldNumber to it.varintValue!!.toInt() }
        if (byField[20] == null && byField[21] == null && byField[22] == null) return null
        return DrivetrainStatus(
            gearFront = byField[20],
            gearRear = byField[21],
            trimRear = byField[22],
        )
    }

    /**
     * Decodes decrypted `d9050025` `drivetrain_config` protobuf:
     *   field 23 = fd_num_gears, field 24 = rd_num_gears, field 25 = rd_num_trim
     */
    fun decodeDrivetrainConfig(plaintext: ByteArray): DrivetrainConfig? {
        val fields = parse(plaintext) ?: return null
        val byField = fields.filter { it.wireType == 0 && it.varintValue != null }
            .associate { it.fieldNumber to it.varintValue!!.toInt() }
        if (byField[23] == null && byField[24] == null && byField[25] == null) return null
        return DrivetrainConfig(
            totalFront = byField[23],
            totalRear = byField[24],
            trimCount = byField[25],
        )
    }

    /** Decodes `d905fe54` (little-endian uint32 serial). */
    fun decodeSerial(payload: ByteArray): Long? =
        if (payload.size == 4) ByteUtils.u32le(payload, 0) else null

    /** Decodes `d905fe56` (little-endian uint16 model ID). */
    fun decodeModelId(payload: ByteArray): Int? =
        if (payload.size == 2) ByteUtils.u16le(payload, 0) else null

    /**
     * Decodes `d905fe58` device record:
     *   offset 5..7 = patch, minor, major (patch-first)
     *   trailing ASCII run = git build identifier
     */
    fun decodeFirmwareRecord(payload: ByteArray): AxsFirmwareInfo? {
        if (payload.size < 8) return null
        val patch = payload[5].toInt() and 0xFF
        val minor = payload[6].toInt() and 0xFF
        val major = payload[7].toInt() and 0xFF
        val ascii = payload.map { b ->
            val c = b.toInt() and 0xFF
            if (c in 0x20..0x7E) c.toChar() else '\u0000'
        }.joinToString("")
        val buildId = Regex("[ -~]{6,}").find(ascii)?.value?.trimEnd('\u0000')
        return AxsFirmwareInfo(major = major, minor = minor, patch = patch, buildId = buildId)
    }

    /** Decodes `d9050003` (54-byte plaintext usage record: uptime @46..47, shift counter @50). */
    fun decodeUsageRecord(payload: ByteArray): AxsUsageRecord? {
        if (payload.size < 54) return null
        return AxsUsageRecord(
            shiftCount = payload[50].toInt() and 0xFF,
            uptimeSeconds = ByteUtils.u16le(payload, 46),
        )
    }
}
