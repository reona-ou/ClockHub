package com.reona.clockhub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightModePolicyTest {

    @Test
    fun lightHysteresis_requiresHoldThenRespectsDeadband() {
        val threshold = 5f
        val initial = NightModePolicy.LightHysteresisState()

        // First dark reading arms the timer without flipping night mode immediately.
        val t0 = NightModePolicy.evaluateLightSample(initial, lux = 2f, thresholdLux = threshold, nowMs = 1_000L)
        assertFalse(t0.isLightNightActive)
        assertEquals(1_000L, t0.lightDarkSinceMs)

        // Still below hold duration at +4999 ms.
        val t4 = NightModePolicy.evaluateLightSample(t0, lux = 1f, thresholdLux = threshold, nowMs = 5_999L)
        assertFalse(t4.isLightNightActive)

        // Reaches hold duration at +5000 ms.
        val t5 = NightModePolicy.evaluateLightSample(t4, lux = 1f, thresholdLux = threshold, nowMs = 6_000L)
        assertTrue(t5.isLightNightActive)

        // Deadband [5, 15] must keep night mode active.
        val inDeadband = NightModePolicy.evaluateLightSample(t5, lux = 14.9f, thresholdLux = threshold, nowMs = 8_000L)
        assertTrue(inDeadband.isLightNightActive)

        // Above threshold + hysteresis (15 lx) exits night mode immediately.
        val bright = NightModePolicy.evaluateLightSample(inDeadband, lux = 15.1f, thresholdLux = threshold, nowMs = 9_000L)
        assertFalse(bright.isLightNightActive)
        assertEquals(0L, bright.lightDarkSinceMs)
    }

    @Test
    fun deadbandCancelsPendingDarkTimerBeforeActivation() {
        val armed = NightModePolicy.evaluateLightSample(
            current = NightModePolicy.LightHysteresisState(),
            lux = 1f,
            thresholdLux = 5f,
            nowMs = 1_000L
        )
        val cancelled = NightModePolicy.evaluateLightSample(
            current = armed,
            lux = 8f,
            thresholdLux = 5f,
            nowMs = 3_000L
        )
        assertFalse(cancelled.isLightNightActive)
        assertEquals(0L, cancelled.lightDarkSinceMs)
    }

    @Test
    fun pendingDarkHold_activatesEvenWhenSensorStaysSilent() {
        val armed = NightModePolicy.evaluateLightSample(
            current = NightModePolicy.LightHysteresisState(),
            lux = 0f,
            thresholdLux = 5f,
            nowMs = 10_000L
        )
        assertFalse(NightModePolicy.evaluatePendingDarkHold(armed, nowMs = 14_999L).isLightNightActive)
        assertTrue(NightModePolicy.evaluatePendingDarkHold(armed, nowMs = 15_000L).isLightNightActive)
    }

    @Test
    fun scheduledNightAndHourWindowsHandleMidnightWrap() {
        assertFalse(NightModePolicy.isInScheduledNight(22))
        assertTrue(NightModePolicy.isInScheduledNight(23))
        assertTrue(NightModePolicy.isInScheduledNight(0))
        assertTrue(NightModePolicy.isInScheduledNight(6))
        assertFalse(NightModePolicy.isInScheduledNight(7))

        // Standard window [1, 6)
        assertFalse(NightModePolicy.isInHourWindow(0, 1, 6))
        assertTrue(NightModePolicy.isInHourWindow(1, 1, 6))
        assertTrue(NightModePolicy.isInHourWindow(5, 1, 6))
        assertFalse(NightModePolicy.isInHourWindow(6, 1, 6))

        // Midnight-wrapping window [23, 6)
        assertFalse(NightModePolicy.isInHourWindow(22, 23, 6))
        assertTrue(NightModePolicy.isInHourWindow(23, 23, 6))
        assertTrue(NightModePolicy.isInHourWindow(2, 23, 6))
        assertFalse(NightModePolicy.isInHourWindow(6, 23, 6))

        // Equal start/end disables window
        assertFalse(NightModePolicy.isInHourWindow(3, 3, 3))
    }

    @Test
    fun deepSleepRespectsOverridesAndTemporaryTapWake() {
        // Explicit wake override always wins
        assertFalse(
            NightModePolicy.shouldDeepSleep(
                sleepOverride = false,
                deepSleepEnabled = true,
                hourOfDay = 2,
                startHour = 1,
                endHour = 6,
                nowMs = 10_000L,
                wakeUntilMs = 0L
            )
        )

        // Explicit sleep override respects temporary tap-to-wake grace window
        assertFalse(
            NightModePolicy.shouldDeepSleep(
                sleepOverride = true,
                deepSleepEnabled = false,
                hourOfDay = 14,
                startHour = 1,
                endHour = 6,
                nowMs = 10_000L,
                wakeUntilMs = 20_000L
            )
        )
        assertTrue(
            NightModePolicy.shouldDeepSleep(
                sleepOverride = true,
                deepSleepEnabled = false,
                hourOfDay = 14,
                startHour = 1,
                endHour = 6,
                nowMs = 20_000L,
                wakeUntilMs = 20_000L
            )
        )
    }
}
