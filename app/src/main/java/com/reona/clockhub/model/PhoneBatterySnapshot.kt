package com.reona.clockhub.model

/**
 * Snapshot of the host phone's own battery telemetry for Home Assistant reporting.
 */
data class PhoneBatterySnapshot(
    val percent: Int? = null,
    val temperatureC: Double? = null,
    val charging: Boolean = false,
    val plugged: Int = 0
)
