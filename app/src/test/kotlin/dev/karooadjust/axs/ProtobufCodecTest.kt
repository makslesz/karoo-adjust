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

    @Test
    fun `encodes drivetrain_status trim-only and full messages`() {
        assertEquals("b0010d", ByteUtils.bytesToHex(ProtobufCodec.encodeDrivetrainTrimOnly(13)))
        val full = ProtobufCodec.encodeDrivetrainStatus(
            DrivetrainStatus(gearFront = 1, gearRear = 4, trimRear = 13),
        )
        assertEquals("a00101a80104b0010d", ByteUtils.bytesToHex(full))
        assertEquals(
            DrivetrainStatus(gearFront = 1, gearRear = 4, trimRear = 13),
            ProtobufCodec.decodeDrivetrainStatus(full),
        )
    }

    @Test
    fun `computes center and directional offset labels for 29-step and 23-step drivetrains`() {
        val forceCfg = ProtobufCodec.decodeDrivetrainConfigPlaintext(ByteUtils.hexToBytes("b80102c0010cc8011d"))
        val status = DrivetrainStatus(gearFront = 1, gearRear = 4, trimRear = 12)
        val combined = ProtobufCodec.combineMicroAdjust(forceCfg, status)!!
        assertEquals(MicroAdjustState(min = 1, current = 12, max = 29), combined)
        assertEquals(15, combined.center)
        assertEquals("-3 OUT", combined.offsetLabel)

        assertEquals("CENTER", MicroAdjustState(1, 15, 29).offsetLabel)
        assertEquals("+4 IN", MicroAdjustState(1, 19, 29).offsetLabel)
        assertEquals(12, MicroAdjustState(1, 12, 23).center)
        assertEquals("CENTER", MicroAdjustState(1, 12, 23).offsetLabel)
    }
}
