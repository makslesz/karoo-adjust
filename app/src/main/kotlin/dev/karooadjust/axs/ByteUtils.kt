package dev.karooadjust.axs

import java.math.BigInteger

object ByteUtils {
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun hexToBytes(hex: String): ByteArray {
        val cleaned = hex.replace(Regex("[^0-9a-fA-F]"), "")
        require(cleaned.length % 2 == 0) { "Hex string must have even length: ${cleaned.length}" }
        val out = ByteArray(cleaned.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(cleaned[i * 2], 16)
            val lo = Character.digit(cleaned[i * 2 + 1], 16)
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun bytesToHex(bytes: ByteArray, separator: String = ""): String {
        if (bytes.isEmpty()) return ""
        val sb = StringBuilder(bytes.size * (2 + separator.length))
        for (i in bytes.indices) {
            if (i > 0 && separator.isNotEmpty()) sb.append(separator)
            val v = bytes[i].toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    fun u16le(bytes: ByteArray, offset: Int = 0): Int {
        require(offset + 2 <= bytes.size) { "Need 2 bytes at offset $offset (size ${bytes.size})" }
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8)
    }

    fun u32le(bytes: ByteArray, offset: Int = 0): Long {
        require(offset + 4 <= bytes.size) { "Need 4 bytes at offset $offset (size ${bytes.size})" }
        return (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
    }

    fun bytesToBigInt(bytes: ByteArray, bigEndian: Boolean): BigInteger {
        val beBytes = if (bigEndian) bytes else bytes.reversedArray()
        return BigInteger(1, beBytes)
    }

    fun bigIntToFixedBytes(value: BigInteger, length: Int, bigEndian: Boolean): ByteArray {
        require(value.signum() >= 0) { "Expected non-negative BigInteger" }
        val raw = value.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0].toInt() == 0) {
            raw.copyOfRange(1, raw.size)
        } else {
            raw
        }
        require(unsigned.size <= length) {
            "BigInteger needs ${unsigned.size} bytes, exceeds fixed length $length"
        }
        val paddedBe = ByteArray(length)
        System.arraycopy(unsigned, 0, paddedBe, length - unsigned.size, unsigned.size)
        return if (bigEndian) paddedBe else paddedBe.reversedArray()
    }
}
