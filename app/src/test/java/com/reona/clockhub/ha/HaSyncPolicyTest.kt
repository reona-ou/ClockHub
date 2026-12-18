package com.reona.clockhub.ha

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HaSyncPolicyTest {

    @Test
    fun hasSensorChanged_triggersOnFirstReadingAndThresholdMoves() {
        // Very first push always triggers
        assertTrue(HaSyncManager.hasSensorChanged(0L, 23.0, null, 50.0, null))

        // First temperature arriving after a humidity-only push must trigger immediately
        assertTrue(HaSyncManager.hasSensorChanged(10_000L, 23.0, null, 50.0, 50.0))

        // First humidity arriving after a temperature-only push must trigger immediately
        assertTrue(HaSyncManager.hasSensorChanged(10_000L, 23.0, 23.0, 50.0, null))

        // Small jitter below 0.2 C and 1.0% stays quiet
        assertFalse(HaSyncManager.hasSensorChanged(10_000L, 23.15, 23.0, 50.8, 50.0))

        // Moving >= 0.2 C or >= 1.0% triggers
        assertTrue(HaSyncManager.hasSensorChanged(10_000L, 23.2, 23.0, 50.0, 50.0))
        assertTrue(HaSyncManager.hasSensorChanged(10_000L, 23.0, 23.0, 51.0, 50.0))
    }

    @Test
    fun luxChanged_triggersOnDeltaOrThresholdCrossing() {
        assertTrue(HaSyncManager.luxChanged(12f, null, threshold = 5f))
        assertFalse(HaSyncManager.luxChanged(15f, 10f, threshold = 5f))
        assertTrue(HaSyncManager.luxChanged(20f, 10f, threshold = 5f))

        // Tiny 0.5 lx move across the night threshold must still report immediately
        assertTrue(HaSyncManager.luxChanged(4.8f, 5.3f, threshold = 5f))
        assertTrue(HaSyncManager.luxChanged(5.2f, 4.9f, threshold = 5f))
    }
}
