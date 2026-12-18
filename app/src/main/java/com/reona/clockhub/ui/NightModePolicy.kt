package com.reona.clockhub.ui

/**
 * Pure-Kotlin OLED night-mode and deep-sleep window evaluator.
 *
 * Extracted from [com.reona.clockhub.MainActivity] so every hysteresis, deadband, and
 * midnight-wrapping boundary can be unit-tested on the JVM without Android dependencies.
 */
object NightModePolicy {

    const val LIGHT_DARK_HOLD_MS = 5_000L
    const val LIGHT_HYSTERESIS_LUX = 10f

    data class LightHysteresisState(
        val isLightNightActive: Boolean = false,
        val lightDarkSinceMs: Long = 0L
    )

    /**
     * Advances the ambient-light hysteresis state machine for a new [lux] sample at [nowMs].
     *
     * - Below [thresholdLux] for at least [holdMs] activates light-driven night mode.
     * - Above `thresholdLux + hysteresisLux` deactivates it immediately.
     * - Readings inside the `[thresholdLux, thresholdLux + hysteresisLux]` deadband preserve
     *   active night mode and cancel any pending dark-entry timer.
     */
    fun evaluateLightSample(
        current: LightHysteresisState,
        lux: Float,
        thresholdLux: Float,
        nowMs: Long,
        holdMs: Long = LIGHT_DARK_HOLD_MS,
        hysteresisLux: Float = LIGHT_HYSTERESIS_LUX
    ): LightHysteresisState = when {
        lux < thresholdLux -> {
            val since = if (current.lightDarkSinceMs == 0L) nowMs else current.lightDarkSinceMs
            val active = current.isLightNightActive || (nowMs - since) >= holdMs
            LightHysteresisState(isLightNightActive = active, lightDarkSinceMs = since)
        }

        lux > thresholdLux + hysteresisLux -> {
            LightHysteresisState(isLightNightActive = false, lightDarkSinceMs = 0L)
        }

        else -> {
            if (current.isLightNightActive) {
                current
            } else {
                LightHysteresisState(isLightNightActive = false, lightDarkSinceMs = 0L)
            }
        }
    }

    /**
     * Checks whether a pending dark timer started at [LightHysteresisState.lightDarkSinceMs]
     * has now elapsed at [nowMs] — essential when the hardware light sensor stays silent at 0 lux.
     */
    fun evaluatePendingDarkHold(
        current: LightHysteresisState,
        nowMs: Long,
        holdMs: Long = LIGHT_DARK_HOLD_MS
    ): LightHysteresisState {
        if (current.isLightNightActive || current.lightDarkSinceMs == 0L) return current
        return if ((nowMs - current.lightDarkSinceMs) >= holdMs) {
            current.copy(isLightNightActive = true)
        } else {
            current
        }
    }

    /** Default scheduled night window: 23:00–07:00. */
    fun isInScheduledNight(hourOfDay: Int): Boolean = hourOfDay >= 23 || hourOfDay < 7

    /**
     * Checks whether [hourOfDay] (0..23) falls inside the `[startHour, endHour)` window,
     * supporting both daytime spans (`start < end`) and midnight-wrapping spans (`start > end`).
     * Equal start and end disables the window.
     */
    fun isInHourWindow(hourOfDay: Int, startHour: Int, endHour: Int): Boolean = when {
        startHour == endHour -> false
        startHour < endHour -> hourOfDay in startHour until endHour
        else -> hourOfDay >= startHour || hourOfDay < endHour
    }

    /**
     * Resolves whether the deep-sleep blackout overlay should be active right now.
     */
    fun shouldDeepSleep(
        sleepOverride: Boolean?,
        deepSleepEnabled: Boolean,
        hourOfDay: Int,
        startHour: Int,
        endHour: Int,
        nowMs: Long,
        wakeUntilMs: Long
    ): Boolean {
        if (sleepOverride == false) return false
        if (sleepOverride == true) return nowMs >= wakeUntilMs
        if (!deepSleepEnabled) return false
        if (!isInHourWindow(hourOfDay, startHour, endHour)) return false
        return nowMs >= wakeUntilMs
    }
}
