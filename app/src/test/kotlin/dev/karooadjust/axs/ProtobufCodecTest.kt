package dev.karooadjust.axs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ProtobufCodecTest {

    @Test
    fun `decodes real RD-GX-E-B1 identity and MicroAdjust reads`() {
        // d905fe54 serial = 1234567890
        assertEquals(1234567890L, ProtobufCodec.decodeSerial(ByteUtils.hexToBytes("d2029649")))

        // d905fe56 model ID = 1075 (RD-GX-E-B1)
        assertEquals(1075, ProtobufCodec.decodeModelId(ByteUtils.hexToBytes("3304")))

        // d905fe58 firmware 2.55.6 + build ID
        val fw = ProtobufCodec.decodeFirmwareRecord(
            ByteUtils.hexToBytes(
                "0200000000063702000002015401000000010106402805" +
                    "0067333133636161306564362e64697200",
            ),
        )
        assertEquals("2.55.6", fw?.versionText)
        assertEquals("g313caa0ed6.dir", fw?.buildId)

        // d905000a MicroAdjust: min=1, current=12, max=23
        val ma = ProtobufCodec.decodeMicroAdjust(ByteUtils.hexToBytes("b80101c0010cc80117"))
        assertEquals(MicroAdjustState(min = 1, current = 12, max = 23), ma)
    }

    @Test
    fun `encodes and decodes Road AXS 1-to-29 MicroAdjust range`() {
        val state = MicroAdjustState(min = 1, current = 15, max = 29)
        val encoded = ProtobufCodec.encodeMicroAdjust(state)
        assertEquals(state, ProtobufCodec.decodeMicroAdjust(encoded))
    }

    @Test
    fun `enforces DFU write denylist`() {
        assertThrows(SecurityException::class.java) {
            AxsUuids.assertSafeToWrite(AxsUuids.BUTTONLESS_DFU_CONTROL_POINT)
        }
        assertThrows(SecurityException::class.java) {
            AxsUuids.assertSafeToWrite(AxsUuids.NORDIC_DFU_SERVICE)
        }
        // Safe SRAMBond / MicroAdjust characteristics pass
        AxsUuids.assertSafeToWrite(AxsUuids.SRAMBOND_V1_BOND_CHAR)
        AxsUuids.assertSafeToWrite(AxsUuids.MICRO_ADJUST_CHAR)
    }
}
