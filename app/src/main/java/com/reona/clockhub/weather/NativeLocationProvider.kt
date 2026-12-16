package com.reona.clockhub.weather

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.reona.clockhub.util.PrefsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.coroutines.resume

data class LocationDetails(
    val displayName: String? = null,
    val countryCode: String? = null
)

/**
 * Native Android LocationManager provider without Google Play Services.
 * Resolves city+district names (e.g. "CityDistrict") via Nominatim -> system Geocoder -> BigDataCloud.
 */
class NativeLocationProvider(
    context: Context,
    private val prefsManager: PrefsManager
) {
    private val appContext = context.applicationContext
    private val locationManager: LocationManager? =
        appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun hasLocationPermission(): Boolean {
        val coarse = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val fine = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return coarse || fine
    }

    fun isLocationEnabled(): Boolean {
        val lm = locationManager ?: return false
        return LocationManagerCompat.isLocationEnabled(lm)
    }

    suspend fun getLocation(forceRefresh: Boolean = false): Pair<Double, Double>? {
        val now = System.currentTimeMillis()
        val cached = prefsManager.getCachedLocation()
        if (!forceRefresh && cached != null && (now - prefsManager.locationUpdatedAtMs) <= CACHE_TTL_MS) {
            return cached
        }

        val lm = locationManager ?: return cached
        if (!hasLocationPermission() || !isLocationEnabled()) {
            return cached
        }

        if (!forceRefresh) {
            val lastKnown = getBestLastKnownLocation(lm)
            if (lastKnown != null && (now - lastKnown.time) <= CACHE_TTL_MS) {
                prefsManager.saveCachedLocation(lastKnown.latitude, lastKnown.longitude, now)
                return lastKnown.latitude to lastKnown.longitude
            }
        }

        val provider = selectProvider(lm)
        if (provider != null) {
            val fresh = withTimeoutOrNull(SINGLE_UPDATE_TIMEOUT_MS) {
                requestSingleLocation(lm, provider)
            }
            if (fresh != null) {
                prefsManager.saveCachedLocation(fresh.latitude, fresh.longitude, System.currentTimeMillis())
                return fresh.latitude to fresh.longitude
            }
        }

        val fallback = getBestLastKnownLocation(lm)
        if (fallback != null) {
            prefsManager.saveCachedLocation(fallback.latitude, fallback.longitude, System.currentTimeMillis())
            return fallback.latitude to fallback.longitude
        }

        return cached
    }

    /**
     * Resolves a precise display name (e.g. "CityDistrict") and ISO country code for [lat],[lon].
     */
    suspend fun resolveLocationDetails(lat: Double, lon: Double): LocationDetails {
        val cachedName = prefsManager.getCachedLocationNameFor(lat, lon)
        val cachedCc = prefsManager.getCachedCountryCodeFor(lat, lon)
        if (!cachedName.isNullOrBlank() && !cachedCc.isNullOrBlank()) {
            return LocationDetails(cachedName, cachedCc)
        }

        val nominatim = resolveWithNominatim(lat, lon)
        if (!nominatim.displayName.isNullOrBlank()) {
            prefsManager.saveCachedLocationMeta(lat, lon, nominatim.displayName, nominatim.countryCode)
            return nominatim
        }

        val geocoder = resolveWithSystemGeocoder(lat, lon)
        if (!geocoder.displayName.isNullOrBlank()) {
            prefsManager.saveCachedLocationMeta(
                lat,
                lon,
                geocoder.displayName,
                geocoder.countryCode ?: nominatim.countryCode
            )
            return geocoder.copy(countryCode = geocoder.countryCode ?: nominatim.countryCode)
        }

        val bdc = resolveWithBigDataCloud(lat, lon)
        if (!bdc.displayName.isNullOrBlank() || !bdc.countryCode.isNullOrBlank()) {
            prefsManager.saveCachedLocationMeta(lat, lon, bdc.displayName, bdc.countryCode)
            return bdc
        }

        return LocationDetails(cachedName, cachedCc)
    }

    private suspend fun resolveWithNominatim(lat: Double, lon: Double): LocationDetails =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val urlString = String.format(
                    Locale.US,
                    "https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=%.5f&lon=%.5f&zoom=14&addressdetails=1&accept-language=zh-CN,ja,en",
                    lat,
                    lon
                )
                connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = GEOCODE_TIMEOUT_MS.toInt()
                    readTimeout = GEOCODE_TIMEOUT_MS.toInt()
                    setRequestProperty("Accept", "application/json")
                    setRequestProperty("User-Agent", "ClockHub/1.0 (Android Desk Clock)")
                }
                if (connection.responseCode !in 200..299) return@withContext LocationDetails()
                val body = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
                parseNominatimResponse(body)
            } catch (_: Exception) {
                LocationDetails()
            } finally {
                connection?.disconnect()
            }
        }

    @Suppress("DEPRECATION")
    private suspend fun resolveWithSystemGeocoder(lat: Double, lon: Double): LocationDetails {
        if (!Geocoder.isPresent()) return LocationDetails()
        val geocoder = Geocoder(appContext, Locale.getDefault())
        return withTimeoutOrNull(GEOCODE_TIMEOUT_MS) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { cont ->
                    try {
                        geocoder.getFromLocation(lat, lon, 1) { addresses ->
                            if (cont.isActive) cont.resume(formatAndroidAddress(addresses.firstOrNull()))
                        }
                    } catch (_: Exception) {
                        if (cont.isActive) cont.resume(LocationDetails())
                    }
                }
            } else {
                withContext(Dispatchers.IO) {
                    try {
                        val list = geocoder.getFromLocation(lat, lon, 1)
                        formatAndroidAddress(list?.firstOrNull())
                    } catch (_: Exception) {
                        LocationDetails()
                    }
                }
            }
        } ?: LocationDetails()
    }

    private fun formatAndroidAddress(address: Address?): LocationDetails {
        if (address == null) return LocationDetails()
        val cc = address.countryCode?.trim()?.uppercase(Locale.US)?.takeIf { it.length == 2 }
        val city = address.locality?.trim()?.takeIf { it.isNotBlank() }
            ?: address.adminArea?.trim()?.takeIf { it.isNotBlank() }
        val district = address.subLocality?.trim()?.takeIf { it.isNotBlank() }
            ?: address.subAdminArea?.trim()?.takeIf { it.isNotBlank() }
        val combined = joinLocationParts(city, district)
            ?: address.countryName?.trim()?.takeIf { it.isNotBlank() }
        return LocationDetails(combined, cc)
    }

    private suspend fun resolveWithBigDataCloud(lat: Double, lon: Double): LocationDetails =
        withContext(Dispatchers.IO) {
            var connection: HttpURLConnection? = null
            try {
                val lang = Locale.getDefault().language.ifBlank { "zh" }
                val urlString = String.format(
                    Locale.US,
                    "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=%.5f&longitude=%.5f&localityLanguage=%s",
                    lat,
                    lon,
                    lang
                )
                connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = GEOCODE_TIMEOUT_MS.toInt()
                    readTimeout = GEOCODE_TIMEOUT_MS.toInt()
                    setRequestProperty("Accept", "application/json")
                }
                if (connection.responseCode !in 200..299) return@withContext LocationDetails()
                val body = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
                val json = JSONObject(body)
                val cc = json.optString("countryCode").trim().uppercase(Locale.US).takeIf { it.length == 2 }
                val city = json.optString("city").trim().takeIf { it.isNotBlank() }
                    ?: json.optString("principalSubdivision").trim().takeIf { it.isNotBlank() }
                val locality = json.optString("locality").trim().takeIf { it.isNotBlank() }
                LocationDetails(joinLocationParts(city, locality), cc)
            } catch (_: Exception) {
                LocationDetails()
            } finally {
                connection?.disconnect()
            }
        }

    @SuppressLint("MissingPermission")
    private fun getBestLastKnownLocation(lm: LocationManager): Location? {
        val candidates = listOf(
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
            LocationManager.GPS_PROVIDER
        )
        var best: Location? = null
        for (provider in candidates) {
            val loc = try {
                lm.getLastKnownLocation(provider)
            } catch (_: SecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } ?: continue
            if (best == null || loc.time > best.time) {
                best = loc
            }
        }
        return best
    }

    private fun selectProvider(lm: LocationManager): String? {
        return when {
            isProviderEnabledSafe(lm, LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            isProviderEnabledSafe(lm, LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            isProviderEnabledSafe(lm, LocationManager.PASSIVE_PROVIDER) -> LocationManager.PASSIVE_PROVIDER
            else -> null
        }
    }

    private fun isProviderEnabledSafe(lm: LocationManager, provider: String): Boolean =
        try {
            lm.isProviderEnabled(provider)
        } catch (_: Exception) {
            false
        }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private suspend fun requestSingleLocation(lm: LocationManager, provider: String): Location? =
        suspendCancellableCoroutine { cont ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val signal = CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                try {
                    lm.getCurrentLocation(provider, signal, appContext.mainExecutor) { location ->
                        if (cont.isActive) cont.resume(location)
                    }
                } catch (_: SecurityException) {
                    if (cont.isActive) cont.resume(null)
                } catch (_: IllegalArgumentException) {
                    if (cont.isActive) cont.resume(null)
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        try {
                            lm.removeUpdates(this)
                        } catch (_: SecurityException) {
                        }
                        if (cont.isActive) cont.resume(location)
                    }

                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) {
                        try {
                            lm.removeUpdates(this)
                        } catch (_: SecurityException) {
                        }
                        if (cont.isActive) cont.resume(null)
                    }
                }
                cont.invokeOnCancellation {
                    try {
                        lm.removeUpdates(listener)
                    } catch (_: SecurityException) {
                    }
                }
                try {
                    lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                } catch (_: SecurityException) {
                    if (cont.isActive) cont.resume(null)
                } catch (_: IllegalArgumentException) {
                    if (cont.isActive) cont.resume(null)
                }
            }
        }

    companion object {
        const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
        const val SINGLE_UPDATE_TIMEOUT_MS = 15_000L
        private const val GEOCODE_TIMEOUT_MS = 5_000L

        internal fun parseNominatimResponse(jsonString: String): LocationDetails {
            val root = JSONObject(jsonString)
            val address = root.optJSONObject("address") ?: return LocationDetails()
            val cc = address.optString("country_code").trim().uppercase(Locale.US)
                .takeIf { it.length == 2 }

            val city = firstNonBlank(
                address,
                "city",
                "town",
                "village",
                "municipality",
                "state_district",
                "province",
                "state"
            )
            val district = firstNonBlank(
                address,
                "city_district",
                "suburb",
                "ward",
                "borough",
                "quarter",
                "neighbourhood",
                "county"
            )
            val displayName = joinLocationParts(city, district)
                ?: root.optString("name").trim().takeIf { it.isNotBlank() }
            return LocationDetails(displayName, cc)
        }

        private fun firstNonBlank(obj: JSONObject, vararg keys: String): String? {
            for (key in keys) {
                val value = obj.optString(key).trim()
                if (value.isNotBlank()) return value
            }
            return null
        }

        internal fun joinLocationParts(primary: String?, secondary: String?): String? {
            val a = primary?.trim()?.takeIf { it.isNotBlank() }
            val b = secondary?.trim()?.takeIf { it.isNotBlank() }
            if (a == null) return b
            if (b == null || a.equals(b, ignoreCase = true) || a.endsWith(b)) return a
            if (b.startsWith(a)) return b
            return if (containsCjk(a) || containsCjk(b)) "$a$b" else "$a, $b"
        }

        private fun containsCjk(text: String): Boolean =
            text.any { ch ->
                val block = Character.UnicodeBlock.of(ch)
                block == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
                    block == Character.UnicodeBlock.HIRAGANA ||
                    block == Character.UnicodeBlock.KATAKANA
            }
    }
}
