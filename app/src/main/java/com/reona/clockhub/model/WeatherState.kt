package com.reona.clockhub.model

/**
 * Outdoor weather state from Open-Meteo or local cache.
 */
data class WeatherState(
    val locationName: String? = null,
    val temperatureC: Double? = null,
    val humidityPercent: Int? = null,
    val apparentTemperatureC: Double? = null,
    val weatherCode: Int? = null,
    val tempMaxC: Double? = null,
    val tempMinC: Double? = null,
    val updatedAtMs: Long = 0L,
    val isFromCache: Boolean = false,
    val errorMessage: String? = null
) {
    fun hasData(): Boolean = temperatureC != null && weatherCode != null
}
