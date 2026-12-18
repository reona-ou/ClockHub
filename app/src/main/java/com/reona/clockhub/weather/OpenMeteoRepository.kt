package com.reona.clockhub.weather

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.reona.clockhub.model.WeatherState
import com.reona.clockhub.util.PrefsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Fetches outdoor weather from Open-Meteo using HttpURLConnection + org.json
 * and persists offline cache in PrefsManager.
 */
class OpenMeteoRepository(
    context: Context,
    private val prefsManager: PrefsManager
) {
    private val appContext = context.applicationContext

    fun isNetworkAvailable(): Boolean {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun fetchWeather(
        latitude: Double,
        longitude: Double,
        locationName: String? = null
    ): Result<WeatherState> =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val urlString = String.format(
                    Locale.US,
                    "https://api.open-meteo.com/v1/forecast?latitude=%.5f&longitude=%.5f" +
                        "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code" +
                        "&daily=temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=1",
                    latitude,
                    longitude
                )
                connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("Accept", "application/json")
                }

                val responseCode = connection.responseCode
                if (responseCode !in 200..299) {
                    return@withContext Result.failure(
                        IllegalStateException("HTTP $responseCode")
                    )
                }

                val body = BufferedReader(InputStreamReader(connection.inputStream)).use { reader ->
                    reader.readText()
                }
                val parsed = parseResponse(body).copy(locationName = locationName)
                prefsManager.saveCachedWeather(parsed)
                Result.success(parsed)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                connection?.disconnect()
            }
        }

    companion object {
        private const val TIMEOUT_MS = 8_000

        internal fun parseResponse(jsonString: String): WeatherState {
            val root = JSONObject(jsonString)
            val current = root.getJSONObject("current")
            val daily = root.optJSONObject("daily")

            val tempMax = daily?.optJSONArray("temperature_2m_max")?.let { arr ->
                if (arr.length() > 0 && !arr.isNull(0)) arr.getDouble(0) else null
            }
            val tempMin = daily?.optJSONArray("temperature_2m_min")?.let { arr ->
                if (arr.length() > 0 && !arr.isNull(0)) arr.getDouble(0) else null
            }

            return WeatherState(
                temperatureC = current.getDouble("temperature_2m"),
                humidityPercent = if (current.has("relative_humidity_2m") && !current.isNull("relative_humidity_2m")) {
                    current.getInt("relative_humidity_2m")
                } else {
                    null
                },
                apparentTemperatureC = if (current.has("apparent_temperature") && !current.isNull("apparent_temperature")) {
                    current.getDouble("apparent_temperature")
                } else {
                    null
                },
                weatherCode = current.getInt("weather_code"),
                tempMaxC = tempMax,
                tempMinC = tempMin,
                updatedAtMs = System.currentTimeMillis(),
                isFromCache = false
            )
        }
    }
}
