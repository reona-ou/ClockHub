package com.reona.clockhub.model

/**
 * Transient banner pushed from Home Assistant to the desk clock screen.
 */
data class ScreenBanner(
    val id: Long,
    val title: String,
    val message: String,
    val expiresAtMs: Long
)

/**
 * Inbound remote screen overrides driven by Home Assistant (`ControlServer`) and observed by
 * `MainActivity`.
 */
data class ScreenControlState(
    val sleepOverride: Boolean? = null,
    val nightOverride: Boolean? = null,
    val brightnessNonce: Long = 0L,
    val banner: ScreenBanner? = null
)

/**
 * Live screen status reported back to Home Assistant in `/api/clockhub/status`.
 */
data class ScreenStatusSnapshot(
    val deepSleep: Boolean = false,
    val nightMode: Boolean = false,
    val brightnessPercent: Int = 35,
    val sleepOverride: Boolean? = null,
    val nightOverride: Boolean? = null
)
