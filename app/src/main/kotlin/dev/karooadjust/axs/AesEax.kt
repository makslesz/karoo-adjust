package dev.karooadjust.axs

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * Standard AES-EAX authenticated encryption (Bellare-Rogaway-Wagner) built on
 * standard JCE AES-ECB (NIST SP 800-38B CMAC + AES-CTR).
 *
 * SRAM AXS uses AES-128-EAX with a 16-byte nonce, empty header, and 16-byte tag.
 */
object AesEax {
    private const val BLOCK_SIZE = 16

    private fun aesEncryptBlock(cipher: Cipher, block: ByteArray): ByteArray {
        require(block.size == BLOCK_SIZE)
        return cipher.doFinal(block)
    }

    private fun createEncryptCipher(key: ByteArray): Cipher {
        require(key.size == 16 || key.size == 24 || key.size == 32) {
            "AES key must be 16, 24, or 32 bytes, got ${key.size}"
        }
        return Cipher.getInstance("AES/ECB/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        }
    }

    private fun shiftLeft1(block: ByteArray): ByteArray {
        val out = ByteArray(BLOCK_SIZE)
        var carry = 0
        for (i in BLOCK_SIZE - 1 downTo 0) {
            val b = block[i].toInt() and 0xFF
            out[i] = (((b shl 1) or carry) and 0xFF).toByte()
            carry = (b ushr 7) and 1
        }
        return out
    }

    private fun xorInto(target: ByteArray, other: ByteArray) {
        for (i in 0 until BLOCK_SIZE) {
            target[i] = (target[i].toInt() xor other[i].toInt()).toByte()
        }
    }

    private fun cmacSubkeys(cipher: Cipher): Pair<ByteArray, ByteArray> {
        val l = aesEncryptBlock(cipher, ByteArray(BLOCK_SIZE))
        val k1 = shiftLeft1(l)
        if ((l[0].toInt() and 0x80) != 0) {
            k1[BLOCK_SIZE - 1] = (k1[BLOCK_SIZE - 1].toInt() xor 0x87).toByte()
        }
        val k2 = shiftLeft1(k1)
        if ((k1[0].toInt() and 0x80) != 0) {
            k2[BLOCK_SIZE - 1] = (k2[BLOCK_SIZE - 1].toInt() xor 0x87).toByte()
        }
        return k1 to k2
    }

    /** AES-CMAC (NIST SP 800-38B). */
    fun cmac(key: ByteArray, message: ByteArray): ByteArray {
        val cipher = createEncryptCipher(key)
        return cmacWithCipher(cipher, message)
    }

    private fun cmacWithCipher(cipher: Cipher, message: ByteArray): ByteArray {
        val (k1, k2) = cmacSubkeys(cipher)
        val n = if (message.isEmpty()) 1 else (message.size + BLOCK_SIZE - 1) / BLOCK_SIZE
        val complete = message.isNotEmpty() && message.size % BLOCK_SIZE == 0

        var x = ByteArray(BLOCK_SIZE)
        for (i in 0 until n - 1) {
            val block = message.copyOfRange(i * BLOCK_SIZE, (i + 1) * BLOCK_SIZE)
            xorInto(x, block)
            x = aesEncryptBlock(cipher, x)
        }

        val last = ByteArray(BLOCK_SIZE)
        val remStart = (n - 1) * BLOCK_SIZE
        val remLen = message.size - remStart
        if (remLen > 0) {
            System.arraycopy(message, remStart, last, 0, remLen)
        }
        if (complete) {
            xorInto(last, k1)
        } else {
            last[remLen] = 0x80.toByte()
            xorInto(last, k2)
        }
        xorInto(x, last)
        return aesEncryptBlock(cipher, x)
    }

    private fun omac(cipher: Cipher, tagByte: Int, data: ByteArray): ByteArray {
        val buf = ByteArray(BLOCK_SIZE + data.size)
        buf[BLOCK_SIZE - 1] = tagByte.toByte()
        if (data.isNotEmpty()) {
            System.arraycopy(data, 0, buf, BLOCK_SIZE, data.size)
        }
        return cmacWithCipher(cipher, buf)
    }

    private fun ctr(cipher: Cipher, iv: ByteArray, data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        val counter = iv.copyOf(BLOCK_SIZE)
        var off = 0
        while (off < data.size) {
            val ks = aesEncryptBlock(cipher, counter)
            val len = minOf(BLOCK_SIZE, data.size - off)
            for (i in 0 until len) {
                out[off + i] = (data[off + i].toInt() xor ks[i].toInt()).toByte()
            }
            for (i in BLOCK_SIZE - 1 downTo 0) {
                val next = (counter[i].toInt() and 0xFF) + 1
                counter[i] = (next and 0xFF).toByte()
                if ((next and 0xFF) != 0) break
            }
            off += BLOCK_SIZE
        }
        return out
    }

    private fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }

    /** Encrypts and returns `ciphertext || tag`. */
    fun encrypt(
        key: ByteArray,
        nonce: ByteArray,
        plaintext: ByteArray,
        header: ByteArray = ByteArray(0),
        tagLength: Int = BLOCK_SIZE,
    ): ByteArray {
        require(tagLength in 1..BLOCK_SIZE) { "Invalid tagLength: $tagLength" }
        val cipher = createEncryptCipher(key)
        val nPrime = omac(cipher, 0, nonce)
        val hPrime = omac(cipher, 1, header)
        val ciphertext = ctr(cipher, nPrime, plaintext)
        val cPrime = omac(cipher, 2, ciphertext)

        val tag = ByteArray(BLOCK_SIZE)
        for (i in 0 until BLOCK_SIZE) {
            tag[i] = (nPrime[i].toInt() xor cPrime[i].toInt() xor hPrime[i].toInt()).toByte()
        }

        val out = ByteArray(ciphertext.size + tagLength)
        System.arraycopy(ciphertext, 0, out, 0, ciphertext.size)
        System.arraycopy(tag, 0, out, ciphertext.size, tagLength)
        return out
    }

    /** Verifies authentication tag on `ciphertext || tag` and returns plaintext. */
    fun decrypt(
        key: ByteArray,
        nonce: ByteArray,
        ciphertextAndTag: ByteArray,
        header: ByteArray = ByteArray(0),
        tagLength: Int = BLOCK_SIZE,
    ): ByteArray {
        require(tagLength in 1..BLOCK_SIZE) { "Invalid tagLength: $tagLength" }
        require(ciphertextAndTag.size >= tagLength) { "Ciphertext shorter than tag" }

        val cipher = createEncryptCipher(key)
        val ctLen = ciphertextAndTag.size - tagLength
        val ciphertext = ciphertextAndTag.copyOfRange(0, ctLen)
        val receivedTag = ciphertextAndTag.copyOfRange(ctLen, ciphertextAndTag.size)

        val nPrime = omac(cipher, 0, nonce)
        val hPrime = omac(cipher, 1, header)
        val cPrime = omac(cipher, 2, ciphertext)

        val expectedTag = ByteArray(tagLength)
        for (i in 0 until tagLength) {
            expectedTag[i] = (nPrime[i].toInt() xor cPrime[i].toInt() xor hPrime[i].toInt()).toByte()
        }

        if (!constantTimeEquals(expectedTag, receivedTag)) {
            throw SecurityException("AES-EAX authentication tag mismatch")
        }

        return ctr(cipher, nPrime, ciphertext)
    }
}
