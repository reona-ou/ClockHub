package com.reona.clockhub.util

import android.content.Context
import android.content.SharedPreferences
import com.reona.clockhub.model.WeatherState
import java.security.SecureRandom
import java.util.Locale

/**
 * Lightweight SharedPreferences persistence for sensor binding, OLED protection,
 * coordinates, and offline weather cache.
 */
class PrefsManager(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var boundMac: String?
        get() = prefs.getString(KEY_BOUND_MAC, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit()
                .putString(KEY_BOUND_MAC, value?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotBlank() })
                .apply()
        }

    var boundDeviceName: String?
        get() = prefs.getString(KEY_BOUND_DEVICE_NAME, null)?.takeIf { it.isNotBlank() }
        set(value) {
            prefs.edit().putString(KEY_BOUND_DEVICE_NAME, value?.takeIf { it.isNotBlank() }).apply()
        }

    var customSensorName: String?
        get() = prefs.getString(KEY_CUSTOM_SENSOR_NAME, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val clean = value?.trim()?.takeIf { it.isNotBlank() }
            prefs.edit().apply {
                if (clean != null) putString(KEY_CUSTOM_SENSOR_NAME, clean)
                else remove(KEY_CUSTOM_SENSOR_NAME)
            }.apply()
        }

    fun getSensorDisplayName(): String? = customSensorName ?: boundDeviceName

    var lightSensorEnabled: Boolean
        get() = prefs.getBoolean(KEY_LIGHT_SENSOR_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_LIGHT_SENSOR_ENABLED, value).apply()

    /** Let the system brightness (including system auto-brightness) drive the panel. */
    var systemBrightnessEnabled: Boolean
        get() = prefs.getBoolean(KEY_SYSTEM_BRIGHTNESS_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SYSTEM_BRIGHTNESS_ENABLED, value).apply()

    var lightThresholdLux: Float
        get() = prefs.getFloat(KEY_LIGHT_THRESHOLD_LUX, DEFAULT_LIGHT_THRESHOLD_LUX).coerceIn(1f, 30f)
        set(value) = prefs.edit().putFloat(KEY_LIGHT_THRESHOLD_LUX, value.coerceIn(1f, 30f)).apply()

    var nightBrightness: Float
        get() = prefs.getFloat(KEY_NIGHT_BRIGHTNESS, DEFAULT_NIGHT_BRIGHTNESS).coerceIn(0.01f, 0.30f)
        set(value) = prefs.edit().putFloat(KEY_NIGHT_BRIGHTNESS, value.coerceIn(0.01f, 0.30f)).apply()

    var nightAlpha: Float
        get() = prefs.getFloat(KEY_NIGHT_ALPHA, DEFAULT_NIGHT_ALPHA).coerceIn(0.20f, 0.90f)
        set(value) = prefs.edit().putFloat(KEY_NIGHT_ALPHA, value.coerceIn(0.20f, 0.90f)).apply()

    var scheduledNightEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCHEDULED_NIGHT_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_SCHEDULED_NIGHT_ENABLED, value).apply()

    var pixelShiftEnabled: Boolean
        get() = prefs.getBoolean(KEY_PIXEL_SHIFT_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PIXEL_SHIFT_ENABLED, value).apply()

    /** 2x2 sub-pixel dithering: one pixel per group emits at a time, rotating at ~60 Hz. */
    var pixelDitherEnabled: Boolean
        get() = prefs.getBoolean(KEY_PIXEL_DITHER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_PIXEL_DITHER_ENABLED, value).apply()

    /** Dither strength level 1..7: 2x1 stripes (1/2) down to 4x4 (1/16). */
    var pixelDitherLevel: Int
        get() = prefs.getInt(KEY_PIXEL_DITHER_LEVEL, DEFAULT_DITHER_LEVEL).coerceIn(1, 7)
        set(value) = prefs.edit()
            .putInt(KEY_PIXEL_DITHER_LEVEL, value.coerceIn(1, 7))
            .apply()

    /** Seconds each dither slot stays before rotating. Short values flicker. */
    var pixelDitherIntervalSec: Int
        get() = prefs.getInt(KEY_PIXEL_DITHER_INTERVAL_SEC, DEFAULT_DITHER_INTERVAL_SEC)
            .coerceIn(10, 300)
        set(value) = prefs.edit()
            .putInt(KEY_PIXEL_DITHER_INTERVAL_SEC, value.coerceIn(10, 300))
            .apply()

    /** Night minimal layout: hides secondary cards so only clock/date stays lit. */
    var nightMinimalEnabled: Boolean
        get() = prefs.getBoolean(KEY_NIGHT_MINIMAL_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_NIGHT_MINIMAL_ENABLED, value).apply()

    /** Hard ceiling for manual/day brightness to slow OLED aging. */
    var maxBrightness: Float
        get() = prefs.getFloat(KEY_MAX_BRIGHTNESS, DEFAULT_MAX_BRIGHTNESS).coerceIn(0.30f, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_MAX_BRIGHTNESS, value.coerceIn(0.30f, 1.0f)).apply()

    /** Deep sleep window: screen goes fully black (panel off-like) to stop all aging. */
    var deepSleepEnabled: Boolean
        get() = prefs.getBoolean(KEY_DEEP_SLEEP_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_DEEP_SLEEP_ENABLED, value).apply()

    var deepSleepStartHour: Int
        get() = prefs.getInt(KEY_DEEP_SLEEP_START_HOUR, DEFAULT_DEEP_SLEEP_START_HOUR).coerceIn(0, 23)
        set(value) = prefs.edit().putInt(KEY_DEEP_SLEEP_START_HOUR, value.coerceIn(0, 23)).apply()

    var deepSleepEndHour: Int
        get() = prefs.getInt(KEY_DEEP_SLEEP_END_HOUR, DEFAULT_DEEP_SLEEP_END_HOUR).coerceIn(0, 23)
        set(value) = prefs.edit().putInt(KEY_DEEP_SLEEP_END_HOUR, value.coerceIn(0, 23)).apply()

    var swipeBrightnessEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWIPE_BRIGHTNESS_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SWIPE_BRIGHTNESS_ENABLED, value).apply()

    var swipeVolumeEnabled: Boolean
        get() = prefs.getBoolean(KEY_SWIPE_VOLUME_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_SWIPE_VOLUME_ENABLED, value).apply()

    /**
     * User swipe brightness override (0.01f..1.0f), or -1f when unset.
     */
    var dayBrightness: Float
        get() = prefs.getFloat(KEY_DAY_BRIGHTNESS, DEFAULT_DAY_BRIGHTNESS)
        set(value) = prefs.edit().putFloat(KEY_DAY_BRIGHTNESS, value).apply()

    var autoLocationEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_LOCATION_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_LOCATION_ENABLED, value).apply()

    var locationUpdatedAtMs: Long
        get() = prefs.getLong(KEY_LOCATION_UPDATED_AT, 0L)
        private set(value) = prefs.edit().putLong(KEY_LOCATION_UPDATED_AT, value).apply()

    fun saveCachedLocation(lat: Double, lon: Double, timestampMs: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putString(KEY_CACHED_LAT, lat.toString())
            .putString(KEY_CACHED_LON, lon.toString())
            .putLong(KEY_LOCATION_UPDATED_AT, timestampMs)
            .apply()
    }

    fun getCachedLocation(): Pair<Double, Double>? {
        val lat = prefs.getString(KEY_CACHED_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(KEY_CACHED_LON, null)?.toDoubleOrNull() ?: return null
        return lat to lon
    }

    fun saveManualLocation(lat: Double?, lon: Double?) {
        prefs.edit().apply {
            if (lat != null && lon != null) {
                putString(KEY_MANUAL_LAT, lat.toString())
                putString(KEY_MANUAL_LON, lon.toString())
            } else {
                remove(KEY_MANUAL_LAT)
                remove(KEY_MANUAL_LON)
            }
        }.apply()
    }

    fun getManualLocation(): Pair<Double, Double>? {
        val lat = prefs.getString(KEY_MANUAL_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(KEY_MANUAL_LON, null)?.toDoubleOrNull() ?: return null
        return lat to lon
    }

    fun getEffectiveCoordinates(): Pair<Double, Double>? =
        if (autoLocationEnabled) getCachedLocation() else getManualLocation()

    fun saveCachedLocationMeta(lat: Double, lon: Double, name: String?, countryCode: String?) {
        val cleanName = name?.trim()?.takeIf { it.isNotBlank() }
        val cleanCc = countryCode?.trim()?.uppercase(Locale.US)?.takeIf { it.length == 2 }
        if (cleanName == null && cleanCc == null) return
        prefs.edit().apply {
            putString(KEY_CACHED_LOC_META_KEY, formatCoordKey(lat, lon))
            if (cleanName != null) putString(KEY_CACHED_LOC_NAME_V2, cleanName)
            if (cleanCc != null) {
                putString(KEY_CACHED_COUNTRY_CODE, cleanCc)
                putString(KEY_LAST_COUNTRY_CODE, cleanCc)
            }
        }.apply()
    }

    fun getCachedLocationNameFor(lat: Double, lon: Double): String? {
        val savedKey = prefs.getString(KEY_CACHED_LOC_META_KEY, null) ?: return null
        if (savedKey != formatCoordKey(lat, lon)) return null
        return prefs.getString(KEY_CACHED_LOC_NAME_V2, null)?.takeIf { it.isNotBlank() }
    }

    fun getCachedCountryCodeFor(lat: Double, lon: Double): String? {
        val savedKey = prefs.getString(KEY_CACHED_LOC_META_KEY, null) ?: return null
        if (savedKey != formatCoordKey(lat, lon)) return null
        return prefs.getString(KEY_CACHED_COUNTRY_CODE, null)?.takeIf { it.length == 2 }
    }

    fun getLastCountryCode(): String? =
        prefs.getString(KEY_LAST_COUNTRY_CODE, null)?.takeIf { it.length == 2 }

    fun saveHolidaysForYear(year: Int, countryCode: String, holidays: Map<String, String>) {
        val cc = countryCode.trim().uppercase(Locale.US)
        val json = org.json.JSONObject()
        for ((date, name) in holidays) {
            json.put(date, name)
        }
        prefs.edit()
            .putString(KEY_HOLIDAY_CACHE_KEY, "${year}_$cc")
            .putString(KEY_HOLIDAY_CACHE_JSON, json.toString())
            .apply()
    }

    fun getCachedHolidays(year: Int, countryCode: String): Map<String, String>? {
        val cc = countryCode.trim().uppercase(Locale.US)
        val cachedKey = prefs.getString(KEY_HOLIDAY_CACHE_KEY, null) ?: return null
        if (cachedKey != "${year}_$cc") return null
        val raw = prefs.getString(KEY_HOLIDAY_CACHE_JSON, null) ?: return null
        return try {
            val json = org.json.JSONObject(raw)
            val result = HashMap<String, String>()
            val keys = json.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = json.optString(key)
                if (value.isNotBlank()) result[key] = value
            }
            result
        } catch (_: Exception) {
            null
        }
    }

    private fun formatCoordKey(lat: Double, lon: Double): String =
        String.format(Locale.US, "%.3f,%.3f", lat, lon)

    fun saveCachedWeather(state: WeatherState) {
        if (!state.hasData()) return
        prefs.edit().apply {
            state.locationName?.takeIf { it.isNotBlank() }?.let { putString(KEY_W_LOC_NAME, it) }
            state.temperatureC?.let { putString(KEY_W_TEMP, it.toString()) }
            state.humidityPercent?.let { putInt(KEY_W_HUMIDITY, it) } ?: remove(KEY_W_HUMIDITY)
            state.apparentTemperatureC?.let { putString(KEY_W_APPARENT, it.toString()) }
                ?: remove(KEY_W_APPARENT)
            state.weatherCode?.let { putInt(KEY_W_CODE, it) }
            state.tempMaxC?.let { putString(KEY_W_MAX, it.toString()) } ?: remove(KEY_W_MAX)
            state.tempMinC?.let { putString(KEY_W_MIN, it.toString()) } ?: remove(KEY_W_MIN)
            putLong(KEY_W_UPDATED_AT, state.updatedAtMs)
        }.apply()
    }

    fun getCachedWeather(): WeatherState? {
        val temp = prefs.getString(KEY_W_TEMP, null)?.toDoubleOrNull() ?: return null
        val code = if (prefs.contains(KEY_W_CODE)) prefs.getInt(KEY_W_CODE, 3) else return null
        return WeatherState(
            locationName = prefs.getString(KEY_W_LOC_NAME, null)?.takeIf { it.isNotBlank() },
            temperatureC = temp,
            humidityPercent = if (prefs.contains(KEY_W_HUMIDITY)) prefs.getInt(KEY_W_HUMIDITY, 0) else null,
            apparentTemperatureC = prefs.getString(KEY_W_APPARENT, null)?.toDoubleOrNull(),
            weatherCode = code,
            tempMaxC = prefs.getString(KEY_W_MAX, null)?.toDoubleOrNull(),
            tempMinC = prefs.getString(KEY_W_MIN, null)?.toDoubleOrNull(),
            updatedAtMs = prefs.getLong(KEY_W_UPDATED_AT, 0L),
            isFromCache = true
        )
    }

    fun clearBoundSensor() {
        prefs.edit()
            .remove(KEY_BOUND_MAC)
            .remove(KEY_BOUND_DEVICE_NAME)
            .remove(KEY_CUSTOM_SENSOR_NAME)
            .apply()
    }

    var haEnabled: Boolean
        get() = prefs.getBoolean(KEY_HA_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_HA_ENABLED, value).apply()

    var haBaseUrl: String?
        get() = prefs.getString(KEY_HA_BASE_URL, null)?.takeIf { it.isNotBlank() }
        set(value) {
            val clean = value?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() }
            prefs.edit().apply {
                if (clean != null) putString(KEY_HA_BASE_URL, clean) else remove(KEY_HA_BASE_URL)
            }.apply()
        }

    /** Long-lived HA access token; AES-GCM encrypted by [SecretStore] before it touches disk. */
    var haToken: String?
        get() = SecretStore.decrypt(prefs.getString(KEY_HA_TOKEN, null))?.takeIf { it.isNotBlank() }
        set(value) {
            val encrypted = value?.trim()?.takeIf { it.isNotBlank() }?.let { SecretStore.encrypt(it) }
            prefs.edit().apply {
                if (encrypted != null) putString(KEY_HA_TOKEN, encrypted) else remove(KEY_HA_TOKEN)
            }.apply()
        }

    /** Exposes the inbound control endpoint so HA can drive this phone's media transport. */
    var haControlEnabled: Boolean
        get() = prefs.getBoolean(KEY_HA_CONTROL_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_HA_CONTROL_ENABLED, value).apply()

    var haControlPort: Int
        get() = prefs.getInt(KEY_HA_CONTROL_PORT, DEFAULT_HA_CONTROL_PORT).coerceIn(1024, 65535)
        set(value) = prefs.edit().putInt(KEY_HA_CONTROL_PORT, value.coerceIn(1024, 65535)).apply()

    /** Local pairing secret HA must send on every inbound request; generated on first read. */
    val haControlToken: String
        get() {
            val existing = prefs.getString(KEY_HA_CONTROL_TOKEN, null)
            if (!existing.isNullOrBlank()) return existing
            return regenerateHaControlToken()
        }

    fun regenerateHaControlToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xFF) }
        prefs.edit().putString(KEY_HA_CONTROL_TOKEN, token).apply()
        return token
    }

    var nasMonitorEnabled: Boolean
        get() = prefs.getBoolean(KEY_NAS_MONITOR_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_NAS_MONITOR_ENABLED, value).apply()

    var nasCustomName: String
        get() = prefs.getString(KEY_NAS_CUSTOM_NAME, "").orEmpty()
        set(value) = prefs.edit().putString(KEY_NAS_CUSTOM_NAME, value.trim()).apply()

    var nasCpuUseEntity: String
        get() = prefs.getString(KEY_NAS_CPU_USE_ENTITY, DEFAULT_NAS_CPU_USE_ENTITY).orEmpty()
        set(value) = prefs.edit().putString(KEY_NAS_CPU_USE_ENTITY, value.trim()).apply()

    var nasCpuTempEntity: String
        get() = prefs.getString(KEY_NAS_CPU_TEMP_ENTITY, DEFAULT_NAS_CPU_TEMP_ENTITY).orEmpty()
        set(value) = prefs.edit().putString(KEY_NAS_CPU_TEMP_ENTITY, value.trim()).apply()

    var nasRamUseEntity: String
        get() = prefs.getString(KEY_NAS_RAM_USE_ENTITY, DEFAULT_NAS_RAM_USE_ENTITY).orEmpty()
        set(value) = prefs.edit().putString(KEY_NAS_RAM_USE_ENTITY, value.trim()).apply()

    companion object {
        private const val PREFS_NAME = "clockhub_prefs"

        private const val KEY_BOUND_MAC = "bound_mac"
        private const val KEY_BOUND_DEVICE_NAME = "bound_device_name"
        private const val KEY_CUSTOM_SENSOR_NAME = "custom_sensor_name"

        private const val KEY_LIGHT_SENSOR_ENABLED = "light_sensor_enabled"
        private const val KEY_AUTO_BRIGHTNESS_ENABLED = "auto_brightness_enabled"
        private const val KEY_SYSTEM_BRIGHTNESS_ENABLED = "system_brightness_enabled"
        private const val KEY_LIGHT_THRESHOLD_LUX = "light_threshold_lux"
        private const val KEY_NIGHT_BRIGHTNESS = "night_brightness"
        private const val KEY_NIGHT_ALPHA = "night_alpha"
        private const val KEY_SCHEDULED_NIGHT_ENABLED = "scheduled_night_enabled"
        private const val KEY_PIXEL_SHIFT_ENABLED = "pixel_shift_enabled"
        private const val KEY_PIXEL_DITHER_ENABLED = "pixel_dither_enabled"
        private const val KEY_PIXEL_DITHER_CELL_SIZE = "pixel_dither_cell_size"
        private const val KEY_PIXEL_DITHER_LEVEL = "pixel_dither_level"
        private const val KEY_PIXEL_DITHER_INTERVAL_SEC = "pixel_dither_interval_sec"
        private const val KEY_NIGHT_MINIMAL_ENABLED = "night_minimal_enabled"
        private const val KEY_MAX_BRIGHTNESS = "max_brightness"
        private const val KEY_DEEP_SLEEP_ENABLED = "deep_sleep_enabled"
        private const val KEY_DEEP_SLEEP_START_HOUR = "deep_sleep_start_hour"
        private const val KEY_DEEP_SLEEP_END_HOUR = "deep_sleep_end_hour"
        private const val KEY_SWIPE_BRIGHTNESS_ENABLED = "swipe_brightness_enabled"
        private const val KEY_SWIPE_VOLUME_ENABLED = "swipe_volume_enabled"
        private const val KEY_DAY_BRIGHTNESS = "day_brightness"

        private const val KEY_AUTO_LOCATION_ENABLED = "auto_location_enabled"
        private const val KEY_CACHED_LAT = "cached_lat"
        private const val KEY_CACHED_LON = "cached_lon"
        private const val KEY_LOCATION_UPDATED_AT = "location_updated_at"
        private const val KEY_MANUAL_LAT = "manual_lat"
        private const val KEY_MANUAL_LON = "manual_lon"
        private const val KEY_CACHED_LOC_NAME_V2 = "cached_loc_name_v2"
        private const val KEY_CACHED_LOC_META_KEY = "cached_loc_meta_key"
        private const val KEY_CACHED_COUNTRY_CODE = "cached_country_code"
        private const val KEY_LAST_COUNTRY_CODE = "last_country_code"
        private const val KEY_HOLIDAY_CACHE_KEY = "holiday_cache_key"
        private const val KEY_HOLIDAY_CACHE_JSON = "holiday_cache_json"

        private const val KEY_W_LOC_NAME = "weather_loc_name"
        private const val KEY_W_TEMP = "weather_temp"
        private const val KEY_W_HUMIDITY = "weather_humidity"
        private const val KEY_W_APPARENT = "weather_apparent"
        private const val KEY_W_CODE = "weather_code"
        private const val KEY_W_MAX = "weather_max"
        private const val KEY_W_MIN = "weather_min"
        private const val KEY_W_UPDATED_AT = "weather_updated_at"

        private const val KEY_HA_ENABLED = "ha_enabled"
        private const val KEY_HA_BASE_URL = "ha_base_url"
        private const val KEY_HA_TOKEN = "ha_token_encrypted"
        private const val KEY_HA_CONTROL_ENABLED = "ha_control_enabled"
        private const val KEY_HA_CONTROL_PORT = "ha_control_port"
        private const val KEY_HA_CONTROL_TOKEN = "ha_control_token"

        private const val KEY_NAS_MONITOR_ENABLED = "nas_monitor_enabled"
        private const val KEY_NAS_CUSTOM_NAME = "nas_custom_name"
        private const val KEY_NAS_CPU_USE_ENTITY = "nas_cpu_use_entity"
        private const val KEY_NAS_CPU_TEMP_ENTITY = "nas_cpu_temp_entity"
        private const val KEY_NAS_RAM_USE_ENTITY = "nas_ram_use_entity"

        const val DEFAULT_NAS_CPU_USE_ENTITY = "sensor.system_monitor_processor_use"
        const val DEFAULT_NAS_CPU_TEMP_ENTITY = "sensor.system_monitor_processor_temperature"
        const val DEFAULT_NAS_RAM_USE_ENTITY = "sensor.system_monitor_memory_use_percent"

        /** Kept in sync with `ControlServer.DEFAULT_PORT`; duplicated to keep util free of ha imports. */
        const val DEFAULT_HA_CONTROL_PORT = 8765

        const val DEFAULT_LIGHT_THRESHOLD_LUX = 5f
        const val DEFAULT_NIGHT_BRIGHTNESS = 0.02f
        const val DEFAULT_NIGHT_ALPHA = 0.42f
        const val DEFAULT_DAY_BRIGHTNESS = 0.35f
        const val DEFAULT_MAX_BRIGHTNESS = 0.80f
        const val DEFAULT_DITHER_CELL_SIZE = 2
        const val DEFAULT_DITHER_LEVEL = 1
        const val DEFAULT_DITHER_INTERVAL_SEC = 120
        const val DEFAULT_DEEP_SLEEP_START_HOUR = 1
        const val DEFAULT_DEEP_SLEEP_END_HOUR = 6
    }
}
