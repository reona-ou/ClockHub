package com.reona.clockhub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardLayoutPolicyTest {

    @Test
    fun resolve_staysFullWheneverSensorOrNasIsVisible() {
        assertEquals(
            DashboardLayoutPolicy.Mode.FULL,
            DashboardLayoutPolicy.resolve(hasBoundSensor = true, hasMediaCard = true)
        )
        assertEquals(
            DashboardLayoutPolicy.Mode.FULL,
            DashboardLayoutPolicy.resolve(hasBoundSensor = true, hasMediaCard = false)
        )
        assertEquals(
            DashboardLayoutPolicy.Mode.FULL,
            DashboardLayoutPolicy.resolve(hasBoundSensor = false, hasMediaCard = true, hasNasCard = true)
        )
        assertEquals(
            DashboardLayoutPolicy.Mode.FULL,
            DashboardLayoutPolicy.resolve(hasBoundSensor = false, hasMediaCard = false, hasNasCard = true)
        )
    }

    @Test
    fun resolve_switchesToNoSensorVariantsWhenUnbound() {
        assertEquals(
            DashboardLayoutPolicy.Mode.NO_SENSOR,
            DashboardLayoutPolicy.resolve(hasBoundSensor = false, hasMediaCard = true)
        )
        assertEquals(
            DashboardLayoutPolicy.Mode.NO_SENSOR_NO_MEDIA,
            DashboardLayoutPolicy.resolve(hasBoundSensor = false, hasMediaCard = false)
        )
    }

    @Test
    fun specs_scaleUpReadabilityWhenUnbound() {
        val full = DashboardLayoutPolicy.specFor(DashboardLayoutPolicy.Mode.FULL)
        val noSensor = DashboardLayoutPolicy.specFor(DashboardLayoutPolicy.Mode.NO_SENSOR)
        val noSensorNoMedia = DashboardLayoutPolicy.specFor(DashboardLayoutPolicy.Mode.NO_SENSOR_NO_MEDIA)

        assertTrue(full.showIndoorCard)
        assertFalse(noSensor.showIndoorCard)
        assertFalse(noSensorNoMedia.showIndoorCard)

        assertTrue(noSensor.clockMaxSp > full.clockMaxSp)
        assertTrue(noSensor.clockCenteredVertically)
        assertTrue(noSensor.dateSp > full.dateSp)
        assertTrue(noSensor.weatherTempSp > full.weatherTempSp)
        assertTrue(noSensorNoMedia.weatherTempSp > noSensor.weatherTempSp)
        assertTrue(noSensorNoMedia.weatherDetailsMultiline)
    }

    @Test
    fun formatWeatherDetails_supportsSingleLineAndMultiline() {
        val single = DashboardLayoutPolicy.formatWeatherDetails(
            tempMinC = 4.0,
            tempMaxC = 12.0,
            apparentTempC = 7.1,
            humidityPercent = 52,
            multiline = false
        )
        assertEquals("4°C / 12°C  ·  体感 7.1°C  ·  湿度 52%", single)

        val multi = DashboardLayoutPolicy.formatWeatherDetails(
            tempMinC = 4.0,
            tempMaxC = 12.0,
            apparentTempC = 7.1,
            humidityPercent = 52,
            multiline = true
        )
        assertEquals("4°C / 12°C\n体感 7.1°C  ·  湿度 52%", multi)
    }

    @Test
    fun computeIndoorTempSp_adaptsSmoothlyWithoutBreakpoints() {
        val wide = DashboardLayoutPolicy.computeIndoorTempSp(
            availableWidthPx = 700f,
            availableHeightPx = 200f,
            tempWidthPerPx = 3.2f,
            humWidthPerPx = 2.6f,
            gapPx = 28f,
            scaledDensity = 2.75f,
            maxTempSp = 46f
        )
        val medium = DashboardLayoutPolicy.computeIndoorTempSp(
            availableWidthPx = 520f,
            availableHeightPx = 200f,
            tempWidthPerPx = 3.2f,
            humWidthPerPx = 2.6f,
            gapPx = 28f,
            scaledDensity = 2.75f,
            maxTempSp = 46f
        )
        val narrowLong = DashboardLayoutPolicy.computeIndoorTempSp(
            availableWidthPx = 380f,
            availableHeightPx = 150f,
            tempWidthPerPx = 3.8f,
            humWidthPerPx = 3.2f,
            gapPx = 20f,
            scaledDensity = 2.0f,
            maxTempSp = 46f
        )
        val shortHeight = DashboardLayoutPolicy.computeIndoorTempSp(
            availableWidthPx = 900f,
            availableHeightPx = 90f,
            tempWidthPerPx = 3.2f,
            humWidthPerPx = 2.6f,
            gapPx = 28f,
            scaledDensity = 2.75f,
            maxTempSp = 46f
        )

        assertEquals(46f, wide, 0.01f)
        assertTrue(medium < wide && medium > 30f)
        assertTrue(narrowLong < medium && narrowLong >= 18f)
        assertTrue(shortHeight < 30f)
    }
}
