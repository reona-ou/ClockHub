package com.reona.clockhub.ble

import java.util.Locale

/**
 * Pure-JVM specification and validation for generic BLE advertising requests from Home Assistant.
 */
object BleAdvertiseSpec {

    const val MIN_DURATION_MS = 1_000
    const val MAX_DURATION_MS = 15_000
    const val DEFAULT_DURATION_MS = 8_000

    enum class Mode {
        LOW_POWER,
        BALANCED,
        LOW_LATENCY;

        companion object {
            fun parse(raw: String?): Mode? = when (raw?.trim()?.lowercase(Locale.US)) {
                null, "", "balanced" -> BALANCED
                "low_power", "lowpower" -> LOW_POWER
                "low_latency", "lowlatency" -> LOW_LATENCY
                else -> null
            }
        }
    }

    data class ServiceDataEntry(
        val uuid: String,
        val hex: String
    )

    data class ManufacturerDataEntry(
        val id: Int,
        val hex: String
    )

    data class Request(
        val serviceUuids: List<String> = emptyList(),
        val serviceData: List<ServiceDataEntry> = emptyList(),
        val manufacturerData: List<ManufacturerDataEntry> = emptyList(),
        val durationMs: Int = DEFAULT_DURATION_MS,
        val connectable: Boolean = true,
        val includeDeviceName: Boolean = false,
        val includeTxPower: Boolean = false,
        val mode: Mode = Mode.BALANCED
    )

    data class Result(
        val ok: Boolean,
        val message: String,
        val errorCode: Int? = null
    )

    fun clampDuration(durationMs: Int): Int = durationMs.coerceIn(MIN_DURATION_MS, MAX_DURATION_MS)

    /**
     * Normalizes a 16-bit (`FE95`), 32-bit, or 128-bit UUID string into standard 8-4-4-4-12
     * lowercase form, or returns null when malformed.
     */
    fun normalizeUuid(raw: String?): String? {
        val clean = raw.orEmpty().trim().lowercase(Locale.US)
        if (clean.isEmpty()) return null
        val expanded = when {
            clean.length == 4 && clean.all { it.isHexChar() } ->
                "0000$clean-0000-1000-8000-00805f9b34fb"
            clean.length == 8 && clean.all { it.isHexChar() } ->
                "$clean-0000-1000-8000-00805f9b34fb"
            else -> clean
        }
        if (expanded.length != 36) return null
        for (i in expanded.indices) {
            val ch = expanded[i]
            val expectDash = i == 8 || i == 13 || i == 18 || i == 23
            if (expectDash) {
                if (ch != '-') return null
            } else if (!ch.isHexChar()) {
                return null
            }
        }
        return expanded
    }

    /**
     * Parses a hex string (spaces, colons, hyphens, and optional `0x` prefix allowed) into bytes,
     * returning null if empty, odd-length, or containing non-hex characters.
     */
    fun parseHexBytes(raw: String?): ByteArray? {
        val stripped = raw.orEmpty()
            .trim()
            .removePrefix("0x")
            .removePrefix("0X")
            .replace(" ", "")
            .replace(":", "")
            .replace("-", "")
        if (stripped.isEmpty() || stripped.length % 2 != 0) return null
        val out = ByteArray(stripped.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(stripped[i * 2], 16)
            val lo = Character.digit(stripped[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun Char.isHexChar(): Boolean =
        this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
}
