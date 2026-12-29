package dev.karooadjust.axs

import java.math.BigInteger
import java.security.SecureRandom

/**
 * SRAMBond v1 cryptographic primitives: finite-field Diffie-Hellman key agreement
 * and AES-128-EAX frame sealing/unsealing.
 *
 * Domain parameters (verified against real SRAM AXS hardware):
 *   g = 5
 *   p = 2^128 - 713 = 0xFFFFFFFFFFFFFFFFFFFFFFFFFFFFFD37
 */
object SramBond {
    const val KEY_LENGTH = 16
    const val NONCE_LENGTH = 16
    const val TAG_LENGTH = 16
    const val TRANSPORT_BLOB_LENGTH = KEY_LENGTH * 3 // nonce(16) || ct(16) || tag(16)

    val GENERATOR: BigInteger = BigInteger.valueOf(5L)
    val MODULUS: BigInteger = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.valueOf(713L))

    /** Fixed 16-byte init write to `d905ee52` to begin create-bond. */
    val INIT_PAYLOAD: ByteArray = ByteUtils.hexToBytes("000102030405060708090a0b0c0d0e0f")

    /** Final single-byte commit write to `d905ee52`. */
    val FINALIZE_PAYLOAD: ByteArray = byteArrayOf(0x73)

    private val secureRandom = SecureRandom()

    fun generatePrivateKey(): ByteArray = ByteArray(KEY_LENGTH).also { secureRandom.nextBytes(it) }

    fun generateNonce(): ByteArray = ByteArray(NONCE_LENGTH).also { secureRandom.nextBytes(it) }

    /**
     * Derives the 16-byte big-endian client public key: `g^priv mod p`.
     * Note: `privateKey` bytes are interpreted little-endian, matching SRAM's reference stack.
     */
    fun computePublicKey(privateKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_LENGTH) {
            "SRAMBond private key must be $KEY_LENGTH bytes, got ${privateKey.size}"
        }
        val priv = ByteUtils.bytesToBigInt(privateKey, bigEndian = false)
        val pub = GENERATOR.modPow(priv, MODULUS)
        return ByteUtils.bigIntToFixedBytes(pub, KEY_LENGTH, bigEndian = true)
    }

    /**
     * Derives the 16-byte big-endian DH shared secret: `devicePublic^priv mod p`.
     */
    fun computeSharedSecret(privateKey: ByteArray, devicePublicKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_LENGTH) {
            "SRAMBond private key must be $KEY_LENGTH bytes, got ${privateKey.size}"
        }
        require(devicePublicKey.size == KEY_LENGTH) {
            "SRAMBond device public key must be $KEY_LENGTH bytes, got ${devicePublicKey.size}"
        }
        val dev = ByteUtils.bytesToBigInt(devicePublicKey, bigEndian = true)
        val maxValid = MODULUS.subtract(BigInteger.ONE)
        require(dev > BigInteger.ONE && dev < maxValid) {
            "SRAMBond device public key is degenerate or out of range"
        }
        val priv = ByteUtils.bytesToBigInt(privateKey, bigEndian = false)
        val shared = dev.modPow(priv, MODULUS)
        return ByteUtils.bigIntToFixedBytes(shared, KEY_LENGTH, bigEndian = true)
    }

    /**
     * Unwraps the 16-byte component-minted `deviceKey` from the 48-byte transport blob
     * (`nonce(16) || ciphertext(16) || tag(16)`).
     */
    fun decryptTransportedKey(sharedSecret: ByteArray, transportBlob: ByteArray): ByteArray {
        require(sharedSecret.size == KEY_LENGTH) {
            "SRAMBond shared secret must be $KEY_LENGTH bytes, got ${sharedSecret.size}"
        }
        require(transportBlob.size == TRANSPORT_BLOB_LENGTH) {
            "SRAMBond transport blob must be $TRANSPORT_BLOB_LENGTH bytes, got ${transportBlob.size}"
        }
        val nonce = transportBlob.copyOfRange(0, NONCE_LENGTH)
        val ctAndTag = transportBlob.copyOfRange(NONCE_LENGTH, TRANSPORT_BLOB_LENGTH)
        return AesEax.decrypt(sharedSecret, nonce, ctAndTag, tagLength = TAG_LENGTH)
    }

    /**
     * Decrypts a self-contained SRAMBond frame (`nonce(16) || ciphertext || tag(16)`),
     * such as `d905000b` live drivetrain state.
     */
    fun decryptFrame(deviceKey: ByteArray, frame: ByteArray): ByteArray {
        require(deviceKey.size == KEY_LENGTH) {
            "Device key must be $KEY_LENGTH bytes, got ${deviceKey.size}"
        }
        require(frame.size >= NONCE_LENGTH + TAG_LENGTH) {
            "SRAMBond frame too short: ${frame.size} bytes"
        }
        val nonce = frame.copyOfRange(0, NONCE_LENGTH)
        val ctAndTag = frame.copyOfRange(NONCE_LENGTH, frame.size)
        return AesEax.decrypt(deviceKey, nonce, ctAndTag, tagLength = TAG_LENGTH)
    }

    /**
     * Encrypts a plaintext payload into SRAMBond wire format:
     * `nonce(16) || ciphertext || tag(16)`.
     */
    fun encryptFrame(
        deviceKey: ByteArray,
        plaintext: ByteArray,
        nonce: ByteArray = generateNonce(),
    ): ByteArray {
        require(deviceKey.size == KEY_LENGTH) {
            "Device key must be $KEY_LENGTH bytes, got ${deviceKey.size}"
        }
        require(nonce.size == NONCE_LENGTH) {
            "Nonce must be $NONCE_LENGTH bytes, got ${nonce.size}"
        }
        val ctAndTag = AesEax.encrypt(deviceKey, nonce, plaintext, tagLength = TAG_LENGTH)
        return nonce + ctAndTag
    }
}
