package com.reona.clockhub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PixelDitherEffectTest {

    @Test
    fun allLevelsCoverEveryCellSlotExactlyOnce() {
        val expectedSizes = mapOf(
            1 to (2 to 1),
            2 to (3 to 1),
            3 to (2 to 2),
            4 to (3 to 2),
            5 to (3 to 3),
            6 to (4 to 3),
            7 to (4 to 4)
        )

        for ((level, expected) in expectedSizes) {
            val (w, h) = PixelDitherEffect.cellsFor(level)
            assertEquals("level $level cell size", expected, w to h)

            val order = PixelDitherEffect.phaseOrder(w, h)
            val totalSlots = w * h
            assertEquals("level $level slot count", totalSlots, order.size)
            assertEquals("level $level unique slots", (0 until totalSlots).toSet(), order.toSet())
            assertTrue("level $level valid indices", order.all { it in 0 until totalSlots })
        }
    }
}
