package com.reona.clockhub.model

import java.util.Locale
import kotlin.math.roundToInt

/**
 * Snapshot of NAS runtime telemetry pulled from Home Assistant (`System Monitor` or equivalent
 * sensors). Only CPU usage, CPU temperature, and RAM usage are tracked so no disk I/O is triggered.
 */
data class NasStatusState(
    val enabled: Boolean = false,
    val cpuPercent: Double? = null,
    val cpuTempC: Double? = null,
    val ramPercent: Double? = null,
    val updatedAtMs: Long = 0L,
    val lastError: String? = null
) {
    fun hasAnyMetric(): Boolean = cpuPercent != null || cpuTempC != null || ramPercent != null

    fun isStale(
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = STALE_TIMEOUT_MS
    ): Boolean = updatedAtMs <= 0L || (nowMs - updatedAtMs) > maxAgeMs

    fun isWarning(): Boolean =
        (cpuTempC != null && cpuTempC >= WARN_TEMP_C) ||
            (ramPercent != null && ramPercent >= WARN_RAM_PERCENT)

    /**
     * Compact single-line representation for the main clock column, e.g.
     * `NAS  CPU 14% · 45°C · RAM 62%`. Returns `null` when no metric is available.
     */
    fun formatCompact(): String? {
        val parts = buildList {
            cpuPercent?.let { add(String.format(Locale.US, "CPU %d%%", it.roundToInt())) }
            cpuTempC?.let { add(String.format(Locale.US, "%.0f°C", it)) }
            ramPercent?.let { add(String.format(Locale.US, "RAM %d%%", it.roundToInt())) }
        }
        if (parts.isEmpty()) return null
        return "NAS  ${parts.joinToString(" · ")}"
    }

    companion object {
        const val STALE_TIMEOUT_MS = 120_000L
        const val WARN_TEMP_C = 75.0
        const val WARN_RAM_PERCENT = 85.0
    }
}
