package com.reona.clockhub.ble

import com.reona.clockhub.model.SensorState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BTHomeParserTest {

    @Test
    fun parseData1AndData2_andMergePreservesAlternatingFields() {
        // data1: v2 unencrypted (0x40), pid 0x2A, temp 23.40 C (0x0924), humidity 56.70% (0x1626)
        val data1 = byteArrayOf(
            0x40,
            0x00, 0x2A,
            0x02, 0x24, 0x09,
            0x03, 0x26, 0x16
        )
        val packet1 = BTHomeParser.parse(data1)
        assertNotNull(packet1)
        assertEquals(0x2A, packet1!!.packetId)
        assertEquals(23.40, packet1.temperatureC!!, 0.001)
        assertEquals(56.70, packet1.humidityPercent!!, 0.001)
        assertNull(packet1.batteryPercent)
        assertNull(packet1.voltageV)

        // data2: v2 unencrypted (0x40), pid 0x2B, battery 87% (0x57), voltage 2.945V (0x0B81)
        val data2 = byteArrayOf(
            0x40,
            0x00, 0x2B,
            0x01, 0x57,
            0x0C, 0x81.toByte(), 0x0B
        )
        val packet2 = BTHomeParser.parse(data2)
        assertNotNull(packet2)
        assertEquals(0x2B, packet2!!.packetId)
        assertEquals(87, packet2.batteryPercent)
        assertEquals(2.945, packet2.voltageV!!, 0.0001)
        assertNull(packet2.temperatureC)
        assertNull(packet2.humidityPercent)

        val state1 = SensorState(macAddress = "AA:BB:CC:DD:EE:FF")
            .merge(packet1, timestampMs = 1_000L, rssi = -62)
        val state2 = state1.merge(packet2, timestampMs = 11_000L, rssi = -60)

        // Temperature & humidity from data1 must survive data2 merge
        assertEquals(0x2B, state2.packetId)
        assertEquals(23.40, state2.temperatureC!!, 0.001)
        assertEquals(56.70, state2.humidityPercent!!, 0.001)
        assertEquals(87, state2.batteryPercent)
        assertEquals(2.945, state2.voltageV!!, 0.0001)
        assertEquals(-60, state2.rssi)
        assertEquals(11_000L, state2.lastPacketTimeMs)

        // Next data1 packet updates temp/humidity while preserving battery/voltage from data2
        val data1Next = byteArrayOf(
            0x40,
            0x00, 0x2C,
            0x02, 0x6A, 0x09, // 24.10 C
            0x03, 0x7C, 0x15  // 55.00 %
        )
        val packet1Next = BTHomeParser.parse(data1Next)!!
        val state3 = state2.merge(packet1Next, timestampMs = 21_000L)
        assertEquals(24.10, state3.temperatureC!!, 0.001)
        assertEquals(55.00, state3.humidityPercent!!, 0.001)
        assertEquals(87, state3.batteryPercent)
        assertEquals(2.945, state3.voltageV!!, 0.0001)
    }

    @Test
    fun parseNegativeTemperature_signed16LittleEndian() {
        // -5.25 C = -525 = 0xFDF3 -> LE: F3 FD
        val payload = byteArrayOf(0x40, 0x02, 0xF3.toByte(), 0xFD.toByte())
        val packet = BTHomeParser.parse(payload)
        assertNotNull(packet)
        assertEquals(-5.25, packet!!.temperatureC!!, 0.001)
    }

    @Test
    fun parseBackupHumidity_0x2E() {
        val payload = byteArrayOf(0x40, 0x2E, 61)
        val packet = BTHomeParser.parse(payload)
        assertNotNull(packet)
        assertEquals(61.0, packet!!.humidityPercent!!, 0.001)
    }

    @Test
    fun rejectEncryptedOrNonV2OrEmptyPackets() {
        assertNull(BTHomeParser.parse(null))
        assertNull(BTHomeParser.parse(byteArrayOf()))
        assertNull(BTHomeParser.parse(byteArrayOf(0x40)))
        // Encrypted bit set (0x41)
        assertNull(BTHomeParser.parse(byteArrayOf(0x41, 0x01, 0x57)))
        // BTHome v1 version bits (0x20)
        assertNull(BTHomeParser.parse(byteArrayOf(0x20, 0x01, 0x57)))
    }

    @Test
    fun handleTruncatedTlvGracefully() {
        // Valid battery followed by truncated temperature (only 1 byte left)
        val payload = byteArrayOf(0x40, 0x01, 0x50, 0x02, 0x24)
        val packet = BTHomeParser.parse(payload)
        assertNotNull(packet)
        assertEquals(80, packet!!.batteryPercent)
        assertNull(packet.temperatureC)
    }

    @Test
    fun skipsKnownUnsupportedObjectBeforeReadings() {
        // pressure 1013.25 hPa = 101325 = 0x018BCD -> LE: CD 8B 01, then temperature 23.40 C
        val payload = byteArrayOf(
            0x40,
            0x04, 0xCD.toByte(), 0x8B.toByte(), 0x01,
            0x02, 0x24, 0x09
        )
        val packet = BTHomeParser.parse(payload)
        assertNotNull(packet)
        assertEquals(23.40, packet!!.temperatureC!!, 0.001)
    }

    @Test
    fun unknownObjectId_stopsTailParsing() {
        // 0x55 has no known length, so the frame cannot be stepped over safely.
        val payload = byteArrayOf(0x40, 0x55, 0x01, 0x02, 0x24, 0x09)
        assertNull(BTHomeParser.parse(payload))
    }

    @Test
    fun sensorOfflineTimeout_isNinetySeconds() {
        val state = SensorState(lastPacketTimeMs = 100_000L)
        assertTrue(state.isOnline(nowMs = 100_000L + 89_999L))
        assertTrue(state.isOnline(nowMs = 100_000L + 90_000L))
        assertFalse(state.isOnline(nowMs = 100_000L + 90_001L))
        assertFalse(SensorState().isOnline(nowMs = 100_000L))
    }
}
