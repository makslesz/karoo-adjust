package dev.karooadjust.axs

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger

class SramBondTest {

    private data class HandshakeVector(
        val name: String,
        val privateKey: String,
        val publicKey: String,
        val devicePublicKey: String,
        val sharedSecret: String,
        val transportBlob: String,
        val deviceKey: String,
    )

    // Real captured handshakes from RD-GX-E-B1 (GaborWnuk/sram-axs PROTOCOL.md §6.2)
    private val realVectors = listOf(
        HandshakeVector(
            name = "run A (gear 12)",
            privateKey = "6418b20cb4e1d4cf4af19b184aff1d2a",
            publicKey = "297ca1db5827261af813875fd09800b0",
            devicePublicKey = "9ac11ad0a4f6c2b99c5559e2d210c410",
            sharedSecret = "55406a336a328156b81019d7ac3d5d24",
            transportBlob = "8d7a16ed42128ee445b9864f20324a0e0b9e1982be7a9ad3cf611f453696fa8d2f24f1878c44eb7f77ff5b4a3c616395",
            deviceKey = "b0690781867fde13ac1b9d30bbb4004f",
        ),
        HandshakeVector(
            name = "run B (gear 7)",
            privateKey = "8a70324e70f985885fd044e4063b8fde",
            publicKey = "3fc4016fb610c262941f3322f3d50a87",
            devicePublicKey = "e2f360ca83473398459754f34ffa9fe4",
            sharedSecret = "26faae0037d2e38fb2e423eaff9b7f87",
            transportBlob = "e596006bbf8f0f0409cd214a43bbbaa008df6356f8f4d27d217394da4545a92253bb49b6726846bdacdadb006eaeab1d",
            deviceKey = "2996c00a7361a9a011815e01e46bb354",
        ),
    )

    @Test
    fun `reproduces real captured SRAMBond DH handshakes byte-for-byte`() {
        for (v in realVectors) {
            val priv = ByteUtils.hexToBytes(v.privateKey)
            val devPub = ByteUtils.hexToBytes(v.devicePublicKey)

            assertEquals(v.name, v.publicKey, ByteUtils.bytesToHex(SramBond.computePublicKey(priv)))

            val shared = SramBond.computeSharedSecret(priv, devPub)
            assertEquals(v.name, v.sharedSecret, ByteUtils.bytesToHex(shared))

            val key = SramBond.decryptTransportedKey(shared, ByteUtils.hexToBytes(v.transportBlob))
            assertEquals(v.name, v.deviceKey, ByteUtils.bytesToHex(key))
        }
    }

    @Test
    fun `decrypts real captured 1-to-12 cassette sweep on d905000b`() {
        val deviceKey = ByteUtils.hexToBytes("1f1dd977bc1c6707e6da9b811608f456")
        val sweep = listOf(
            1 to "597c1e0ca539c9e80c9e5f010ac5274a22419e2dcbee1f99fe1b7ce7fae2a4def1caffddbe325cbfc8",
            2 to "f1dc85b564d7e5fd5468c0464146c63c6c899039efe255ef0c8845cbe308b1ed02758efc9e20efc702",
            3 to "869d5f7a87594d7ea68c60e6bd6764b010083bf9be39ea40e73474acd776192ed09e2a2fed5b83c9a0",
            4 to "9e3cd4694e9d8b945c4e3ec25fd0d637143c0a2b5d0f3f0cc70203c57a3c6c60521529025693e16111",
            5 to "8bbc0d50e75d567a3fa5c0d76c6b778535c0da71e0151a10f70f5301c2f2804f002e71d098512622b9",
            6 to "5d742bef1643b0406518c8a8670f9a0c3768f5ca587043d37a559d48c30be0ece2c500bcb9a2945703",
            7 to "174d634b6f0dfc866d918339d09f4dc209e31b9c9213bf466b40743b3f9230da1e74fddb0481f60de9",
            8 to "5363007cb1b928e9a4ff59b43b9a095cdb271bcb5b55bbeb3a383023a0c90b60ed5e5e38f2afe21e94",
            9 to "55d20530ad3948ce67bcede8314e2a633fcc532099514f15d450c69d69510575ade4ffa01496c1f0bc",
            10 to "11bc0a75a29a8dbc07213496208d471a3d7af168e3de323cb9c8d3ea3beca3b3ae53911f832f32b9b6",
            11 to "84b47cd4f0e8e6bd56a06d141a661d1ebb58760e061580292796a4e71de9257b06cf0725433c5186a8",
            12 to "be32c0a36b2542d6b095937cba5967391a40f47819b235de6557d17e8275b6d81c55354b14b119eb22",
        )

        for ((expectedGear, hexFrame) in sweep) {
            val plaintext = SramBond.decryptFrame(deviceKey, ByteUtils.hexToBytes(hexFrame))
            val status = ProtobufCodec.decodeDrivetrainStatus(plaintext)
            assertEquals("gear $expectedGear", expectedGear, status?.gearRear)
            assertEquals("trim $expectedGear", 12, status?.trimRear)
        }
    }

    @Test
    fun `encryptFrame and decryptFrame round-trip`() {
        val key = ByteUtils.hexToBytes("b0690781867fde13ac1b9d30bbb4004f")
        val payload = ProtobufCodec.encodeMicroAdjust(MicroAdjustState(min = 1, current = 15, max = 29))
        val sealed = SramBond.encryptFrame(key, payload)
        assertEquals(16 + payload.size + 16, sealed.size)
        val opened = SramBond.decryptFrame(key, sealed)
        assertArrayEquals(payload, opened)
    }

    @Test
    fun `rejects degenerate device public keys and malformed transport blobs`() {
        val priv = ByteArray(16) { 0x33 }
        for (bad in listOf(BigInteger.ZERO, BigInteger.ONE, SramBond.MODULUS.subtract(BigInteger.ONE))) {
            val bytes = ByteUtils.bigIntToFixedBytes(bad, 16, bigEndian = true)
            assertThrows(IllegalArgumentException::class.java) {
                SramBond.computeSharedSecret(priv, bytes)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SramBond.decryptTransportedKey(ByteArray(16) { 0x11 }, ByteArray(32))
        }
    }
}
