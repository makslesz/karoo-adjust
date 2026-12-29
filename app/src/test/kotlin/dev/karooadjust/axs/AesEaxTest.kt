package dev.karooadjust.axs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AesEaxTest {

    @Test
    fun `NIST SP 800-38B AES-128 CMAC test vectors`() {
        val key = ByteUtils.hexToBytes("2b7e151628aed2a6abf7158809cf4f3c")

        // Empty message
        assertEquals(
            "bb1d6929e95937287fa37d129b756746",
            ByteUtils.bytesToHex(AesEax.cmac(key, ByteArray(0))),
        )

        // 16-byte message (complete block)
        val msg16 = ByteUtils.hexToBytes("6bc1bee22e409f96e93d7e117393172a")
        assertEquals(
            "070a16b46b4d4144f79bdd9dd04a287c",
            ByteUtils.bytesToHex(AesEax.cmac(key, msg16)),
        )

        // 40-byte message (partial last block)
        val msg40 = ByteUtils.hexToBytes(
            "6bc1bee22e409f96e93d7e117393172a" +
                "ae2d8a571e03ac9c9eb76fac45af8e51" +
                "30c81c46a35ce411",
        )
        assertEquals(
            "dfa66747de9ae63030ca32611497c827",
            ByteUtils.bytesToHex(AesEax.cmac(key, msg40)),
        )
    }

    @Test
    fun `Bellare-Rogaway-Wagner EAX paper known-answer vectors`() {
        // Vector 1: empty message, 8-byte header
        run {
            val key = ByteUtils.hexToBytes("233952dee4d5ed5f9b9c6d6ff80ff478")
            val nonce = ByteUtils.hexToBytes("62ec67f9c3a4a407fcb2a8c49031a8b3")
            val header = ByteUtils.hexToBytes("6bfb914fd07eae6b")
            val expected = "e037830e8389f27b025a2d6527e79d01"

            val sealed = AesEax.encrypt(key, nonce, ByteArray(0), header)
            assertEquals(expected, ByteUtils.bytesToHex(sealed))
            assertArrayEquals(ByteArray(0), AesEax.decrypt(key, nonce, sealed, header))
        }

        // Vector 2: 2-byte message, 8-byte header
        run {
            val key = ByteUtils.hexToBytes("91945d3f4dcbee0bf45ef52255f095a4")
            val nonce = ByteUtils.hexToBytes("becaf043b0a23d843194ba972c66debd")
            val header = ByteUtils.hexToBytes("fa3bfd4806eb53fa")
            val msg = ByteUtils.hexToBytes("f7fb")
            val expected = "19dd5c4c9331049d0bdab0277408f67967e5"

            val sealed = AesEax.encrypt(key, nonce, msg, header)
            assertEquals(expected, ByteUtils.bytesToHex(sealed))
            assertArrayEquals(msg, AesEax.decrypt(key, nonce, sealed, header))
        }
    }

    @Test
    fun `rejects tampered ciphertext or wrong key`() {
        val key = ByteUtils.hexToBytes("1f1dd977bc1c6707e6da9b811608f456")
        val wrongKey = ByteUtils.hexToBytes("1f1dd977bc1c6707e6da9b811608f457")
        val nonce = ByteUtils.hexToBytes("00112233445566778899aabbccddeeff")
        val plaintext = ByteUtils.hexToBytes("b80101c0010fc8011d")

        val sealed = AesEax.encrypt(key, nonce, plaintext)
        assertArrayEquals(plaintext, AesEax.decrypt(key, nonce, sealed))

        // Flip 1 bit in ciphertext
        val tampered = sealed.copyOf()
        tampered[0] = (tampered[0].toInt() xor 0x01).toByte()
        assertThrows(SecurityException::class.java) {
            AesEax.decrypt(key, nonce, tampered)
        }

        // Wrong key
        assertThrows(SecurityException::class.java) {
            AesEax.decrypt(wrongKey, nonce, sealed)
        }
    }
}
