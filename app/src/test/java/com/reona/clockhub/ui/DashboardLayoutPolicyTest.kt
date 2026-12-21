package com.reona.clockhub.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardLayoutPolicyTest {

    @Test
    fun resolve_staysFullWheneverSensorIsBound() {
        assertEquals(
            DashboardLayoutPolicy.Mode.FULL,
            DashboardLayoutPolicy.resolve(hasBoundSensor = true, hasMediaCard = true)
        )
        assertEquals(
            DashboardLayoutPolicy.Mode.FULL,
            DashboardLayoutPolicy.resolve(hasBoundSensor = true, hasMediaCard = false)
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
}
