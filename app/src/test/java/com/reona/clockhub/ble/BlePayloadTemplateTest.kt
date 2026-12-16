package com.reona.clockhub.ble

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Verifies MAC template expansion and generic BLE advertising spec validation. */
class BlePayloadTemplateTest {

    private val sampleMac = "11:22:33:44:55:66"

    @Test
    fun normalizeMacHexAcceptsCommonFormatsAndRejectsInvalid() {
        assertEquals("112233445566", BlePayloadTemplate.normalizeMacHex("11:22:33:44:55:66"))
        assertEquals("112233445566", BlePayloadTemplate.normalizeMacHex("11-22-33-44-55-66"))
        assertEquals("112233445566", BlePayloadTemplate.normalizeMacHex("112233445566"))
        assertEquals("aabbccddeeff", BlePayloadTemplate.normalizeMacHex(" AA:BB:CC:DD:EE:FF "))

        assertNull(BlePayloadTemplate.normalizeMacHex(null))
        assertNull(BlePayloadTemplate.normalizeMacHex(""))
        assertNull(BlePayloadTemplate.normalizeMacHex("AA:BB:CC:DD:EE"))
        assertNull(BlePayloadTemplate.normalizeMacHex("AA:BB:CC:DD:EE:ZZ"))
        assertNull(BlePayloadTemplate.normalizeMacHex("AA:BB:CC:DD:EE:FF:00"))
    }

    @Test
    fun resolvesMacAndByteSlicesInUuidAndHexTemplates() {
        val macHex = BlePayloadTemplate.normalizeMacHex(sampleMac)!!

        val uuidTemplate = "00{mac[0:6]}-{mac[6:10]}-{mac[10:12]}01-00ff-030501020100"
        assertEquals(
            BlePayloadTemplate.ResolveResult.Ok("00112233-4455-6601-00ff-030501020100"),
            BlePayloadTemplate.resolve(uuidTemplate, macHex)
        )

        assertEquals(
            BlePayloadTemplate.ResolveResult.Ok("021566554433221100"),
            BlePayloadTemplate.resolve("0215{mac_rev}00", macHex)
        )

        assertEquals(
            BlePayloadTemplate.ResolveResult.Ok("AA112233445566BB"),
            BlePayloadTemplate.resolve("AA{mac_upper}BB", macHex)
        )

        assertEquals(
            BlePayloadTemplate.ResolveResult.Ok("665544"),
            BlePayloadTemplate.resolve("{mac_rev[:6]}", macHex)
        )
    }

    @Test
    fun passesThroughPlainStringsWithoutMacAndRejectsMissingOrBadTemplates() {
        assertEquals(
            BlePayloadTemplate.ResolveResult.Ok("FE95"),
            BlePayloadTemplate.resolve("FE95", null)
        )
        assertEquals(
            BlePayloadTemplate.ResolveResult.Error("missing_mac"),
            BlePayloadTemplate.resolve("0215{mac_rev}", null)
        )
        assertEquals(
            BlePayloadTemplate.ResolveResult.Error("bad_template"),
            BlePayloadTemplate.resolve("{unknown}", "112233445566")
        )
        assertEquals(
            BlePayloadTemplate.ResolveResult.Error("bad_template"),
            BlePayloadTemplate.resolve("{mac[8:4]}", "112233445566")
        )
        assertEquals(
            BlePayloadTemplate.ResolveResult.Error("bad_template"),
            BlePayloadTemplate.resolve("{mac[0:14]}", "112233445566")
        )
        assertEquals(
            BlePayloadTemplate.ResolveResult.Error("bad_template"),
            BlePayloadTemplate.resolve("00{mac", "112233445566")
        )
    }

    @Test
    fun durationIsClampedToAdvertiserLimits() {
        assertEquals(BleAdvertiseSpec.MIN_DURATION_MS, BleAdvertiseSpec.clampDuration(0))
        assertEquals(BleAdvertiseSpec.MIN_DURATION_MS, BleAdvertiseSpec.clampDuration(-500))
        assertEquals(5_000, BleAdvertiseSpec.clampDuration(5_000))
        assertEquals(BleAdvertiseSpec.MAX_DURATION_MS, BleAdvertiseSpec.clampDuration(60_000))
    }

    @Test
    fun normalizeUuidExpands16And32BitForms() {
        assertEquals(
            "0000fe95-0000-1000-8000-00805f9b34fb",
            BleAdvertiseSpec.normalizeUuid("FE95")
        )
        assertEquals(
            "12345678-0000-1000-8000-00805f9b34fb",
            BleAdvertiseSpec.normalizeUuid("12345678")
        )
        assertEquals(
            "00112233-4455-6601-00ff-030501020100",
            BleAdvertiseSpec.normalizeUuid("00112233-4455-6601-00FF-030501020100")
        )
        assertNull(BleAdvertiseSpec.normalizeUuid("not-a-uuid"))
    }

    @Test
    fun parseHexBytesAcceptsCommonSeparatorsAndRejectsInvalid() {
        assertArrayEquals(
            byteArrayOf(0x01, 0xAB.toByte(), 0xFF.toByte()),
            BleAdvertiseSpec.parseHexBytes("0x01 ab:ff")
        )
        assertNull(BleAdvertiseSpec.parseHexBytes(""))
        assertNull(BleAdvertiseSpec.parseHexBytes("abc"))
        assertNull(BleAdvertiseSpec.parseHexBytes("zz"))
    }
}
