package com.reona.clockhub.media

import com.reona.clockhub.weather.OpenMeteoRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaSamplingAndWeatherParserTest {

    @Test
    fun calculateInSampleSize_handlesSquareAndUltraWideCovers() {
        assertEquals(1, DeskMediaListenerService.calculateInSampleSize(400, 400, 400))
        assertEquals(1, DeskMediaListenerService.calculateInSampleSize(600, 600, 400))
        assertEquals(2, DeskMediaListenerService.calculateInSampleSize(800, 800, 400))
        assertEquals(4, DeskMediaListenerService.calculateInSampleSize(1600, 1600, 400))
        // Non-square ultra-wide cover must downsample by longest edge
        assertEquals(4, DeskMediaListenerService.calculateInSampleSize(2400, 300, 400))
        assertEquals(4, DeskMediaListenerService.calculateInSampleSize(300, 2400, 400))
    }

    @Test
    fun openMeteoParseResponse_handlesOptionalNullFields() {
        val json = """
            {
              "current": {
                "temperature_2m": 18.5,
                "relative_humidity_2m": null,
                "apparent_temperature": null,
                "weather_code": 3
              },
              "daily": {
                "temperature_2m_max": [21.0],
                "temperature_2m_min": [null]
              }
            }
        """.trimIndent()

        val state = OpenMeteoRepository.parseResponse(json)
        assertEquals(18.5, state.temperatureC!!, 0.001)
        assertNull(state.humidityPercent)
        assertNull(state.apparentTemperatureC)
        assertEquals(3, state.weatherCode)
        assertEquals(21.0, state.tempMaxC!!, 0.001)
        assertNull(state.tempMinC)
    }
}
