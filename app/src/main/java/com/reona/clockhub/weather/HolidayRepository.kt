package com.reona.clockhub.weather

import com.reona.clockhub.util.PrefsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Fetches and caches annual public holidays by ISO country code via Nager.Date.
 */
class HolidayRepository(
    private val prefsManager: PrefsManager
) {
    suspend fun getTodayHoliday(
        countryCode: String?,
        date: LocalDate = LocalDate.now()
    ): String? {
        val cc = countryCode?.trim()?.uppercase(Locale.US)?.takeIf { it.length == 2 }
            ?: prefsManager.getLastCountryCode()
            ?: return null

        val dateKey = date.format(DateTimeFormatter.ISO_LOCAL_DATE)
        val cached = prefsManager.getCachedHolidays(date.year, cc)
        if (cached != null) {
            return cached[dateKey]
        }

        val fetched = fetchHolidays(date.year, cc) ?: return null
        prefsManager.saveHolidaysForYear(date.year, cc, fetched)
        return fetched[dateKey]
    }

    private suspend fun fetchHolidays(year: Int, countryCode: String): Map<String, String>? =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val urlString = String.format(
                    Locale.US,
                    "https://date.nager.at/api/v3/PublicHolidays/%d/%s",
                    year,
                    countryCode
                )
                connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("Accept", "application/json")
                }
                if (connection.responseCode !in 200..299) return@withContext null
                val body = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
                parseHolidaysJson(body)
            } catch (_: Exception) {
                null
            } finally {
                connection?.disconnect()
            }
        }

    companion object {
        private const val TIMEOUT_MS = 8_000

        internal fun parseHolidaysJson(jsonString: String): Map<String, String> {
            val array = JSONArray(jsonString)
            val result = LinkedHashMap<String, String>()
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val date = item.optString("date").trim()
                val label = item.optString("localName").trim()
                    .ifBlank { item.optString("name").trim() }
                if (date.isNotBlank() && label.isNotBlank()) {
                    val existing = result[date]
                    result[date] = if (existing == null || existing == label) {
                        label
                    } else {
                        "$existing / $label"
                    }
                }
            }
            return result
        }
    }
}
