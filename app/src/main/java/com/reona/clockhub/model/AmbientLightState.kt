package com.reona.clockhub.model

/**
 * Latest reading from the phone's own `TYPE_LIGHT` sensor.
 *
 * [lux] is a short moving average (what Home Assistant sees, so single-frame glitches on cheap
 * sensors do not reach recorder); [rawLux] is the last untouched sample, which the night-mode
 * hysteresis keeps using so dimming behaves exactly as it did before HA was involved.
 *
 * [available] is `false` on the rare devices that expose no ambient-light sensor at all — the
 * entity should then be skipped rather than reported as 0 lx.
 */
data class AmbientLightState(
    val available: Boolean,
    val lux: Float? = null,
    val rawLux: Float? = null,
    val atMs: Long = 0L
) {
    /** True once at least one sample has arrived. */
    val hasReading: Boolean get() = lux != null && atMs > 0L
}
