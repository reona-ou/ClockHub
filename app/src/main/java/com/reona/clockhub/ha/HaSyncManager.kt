package com.reona.clockhub.ha

import com.reona.clockhub.model.AmbientLightState
import com.reona.clockhub.model.MediaState
import com.reona.clockhub.model.PhoneBatterySnapshot
import com.reona.clockhub.model.SensorState
import com.reona.clockhub.util.PrefsManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * Mirrors everything Home Assistant needs to know about this phone as REST-created entities, so HA
 * never has to poll a fixed LAN address for state: BLE thermometer, ambient light, active media,
 * media-stream volume, the classic-audio release flag, and the phone's own address.
 *
 * `sensor.clockhub_ip` is the piece that closes the loop: `rest_command` still has to dial the
 * phone to *act*, but templating its `url` from this entity removes the hardcoded host.
 *
 * Push policy: a 3 s tick decides which channels are worth sending.
 * - Sensor: temperature/humidity at most every 30 s, immediately (10 s floor) when they move
 *   ≥0.2 ℃ or ≥1 %; battery/RSSI only on change or every 10 min.
 * - Light: at most every 60 s, immediately (10 s floor) once it moves ≥10 lx or crosses the
 *   night-mode threshold, because a light-switch automation cares about the crossing, not wobble.
 * - Device: media metadata, play state, volume, `audio_released` and the LAN address go out on
 *   change, plus a 60 s heartbeat — REST-created states are not persisted, so the heartbeat is
 *   what rebuilds them within a minute of an HA restart.
 *
 * The channels are independent: with no thermometer bound, light and media still flow; a stale
 * light sample never blocks temperature pushes (or vice versa).
 *
 * Failures back off 5 s → 60 s and surface through [status] without ever stopping the sensors.
 */
class HaSyncManager(
    private val prefs: PrefsManager,
    private val sensorState: StateFlow<SensorState>,
    private val ambientLight: StateFlow<AmbientLightState>,
    private val mediaState: StateFlow<MediaState>,
    private val device: DeviceBridge
) {

    /**
     * Android facts the sync loop needs but that no `StateFlow` carries. Behind an interface so
     * the loop stays plain-JVM testable; see [AndroidHaDeviceBridge].
     */
    interface DeviceBridge {
        fun audioSnapshot(): ControlServer.AudioSnapshot
        fun audioProfileMask(): Int
        fun secureSettingsGranted(): Boolean

        /** LAN IPv4 HA should dial, or null when the phone has no usable address. */
        fun localIpv4(): String?

        /** Host phone's own battery level, temperature and plug state. */
        fun phoneBattery(): PhoneBatterySnapshot = PhoneBatterySnapshot()
    }

    data class Status(
        val configured: Boolean = false,
        val running: Boolean = false,
        val lastSuccessMs: Long = 0L,
        val lastError: String? = null,
        val consecutiveFailures: Int = 0
    )

    /** One tick's worth of readings, gathered once so the push payloads agree with each other. */
    private data class Snapshot(
        val sensor: SensorState,
        val light: AmbientLightState,
        val media: MediaState,
        val audio: ControlServer.AudioSnapshot,
        val audioMask: Int,
        val secureSettings: Boolean,
        val ip: String?,
        val phoneBattery: PhoneBatterySnapshot,
        val now: Long
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return
        if (!prefs.haEnabled) {
            _status.value = Status(configured = false)
            return
        }
        // Keystore decryption and the first HTTP call stay off the main thread.
        job = scope.launch {
            val client = buildClient()
            if (client == null) {
                _status.value = Status(
                    configured = false,
                    lastError = "未填写 HA 地址或长期访问令牌"
                )
                return@launch
            }
            _status.value = Status(configured = true, running = true)
            runLoop(client)
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        _status.update { it.copy(running = false) }
    }

    fun restart() {
        stop()
        start()
    }

    private fun buildClient(): HaClient? =
        HaClient.create(prefs.haBaseUrl, prefs.haToken)

    private suspend fun runLoop(client: HaClient) {
        var lastSensorAt = 0L
        var lastTemperature: Double? = null
        var lastHumidity: Double? = null
        var lastBattery: Int? = null
        var lastBatteryAt = 0L
        var lastRssi: Int? = null
        var lastRssiAt = 0L
        var lastLux: Float? = null
        var lastLuxAt = 0L
        var lastDeviceAt = 0L
        var lastMediaKey: String? = null
        var lastVolumePercent: Int? = null
        var lastReleased: Boolean? = null
        var lastIp: String? = null
        var lastIpCheckAt = 0L
        var cachedIp: String? = null
        var lastPhoneBatteryKey: String? = null
        var failureStreak = 0
        var nextAttemptAt = 0L

        while (currentCoroutineContext().isActive) {
            val now = System.currentTimeMillis()

            if (now >= nextAttemptAt) {
                val state = sensorState.value
                val light = ambientLight.value
                val media = mediaState.value
                val audio = device.audioSnapshot()
                val mask = device.audioProfileMask()
                if (lastIpCheckAt == 0L || now - lastIpCheckAt >= IP_POLL_INTERVAL_MS) {
                    cachedIp = device.localIpv4()
                    lastIpCheckAt = now
                }
                val ip = cachedIp
                val phoneBattery = device.phoneBattery()

                val sensorReady = state.hasReadings() && state.isOnline(now)
                val lux = light.lux?.takeIf { light.available }
                val temperature = state.temperatureC
                val humidity = state.humidityPercent

                val sensorElapsed = now - lastSensorAt
                val sensorChanged = hasSensorChanged(
                    lastSensorAt = lastSensorAt,
                    temperature = temperature,
                    lastTemperature = lastTemperature,
                    humidity = humidity,
                    lastHumidity = lastHumidity
                )
                val sensorDue = sensorReady && (
                    lastSensorAt == 0L ||
                        sensorElapsed >= MAX_PUSH_INTERVAL_MS ||
                        (sensorChanged && sensorElapsed >= MIN_PUSH_INTERVAL_MS)
                    )

                val luxElapsed = now - lastLuxAt
                val luxDue = lux != null && (
                    lastLuxAt == 0L ||
                        luxElapsed >= LUX_MAX_PUSH_INTERVAL_MS ||
                        (luxChanged(lux, lastLux, prefs.lightThresholdLux) &&
                            luxElapsed >= MIN_PUSH_INTERVAL_MS)
                    )

                val released = mask != 0
                val mediaKey = mediaKey(media)
                val phoneBatteryKey = phoneBatteryKey(phoneBattery)
                val deviceChanged = mediaKey != lastMediaKey ||
                    audio.percent != lastVolumePercent ||
                    released != lastReleased ||
                    phoneBatteryKey != lastPhoneBatteryKey ||
                    (ip != null && ip != lastIp)
                val deviceDue = lastDeviceAt == 0L ||
                    deviceChanged ||
                    now - lastDeviceAt >= DEVICE_MAX_PUSH_INTERVAL_MS

                if (sensorDue || luxDue || deviceDue) {
                    val includeBattery = sensorDue && state.batteryPercent != null &&
                        (state.batteryPercent != lastBattery || now - lastBatteryAt >= SLOW_FIELD_INTERVAL_MS)
                    val includeRssi = sensorDue && state.rssi != null &&
                        (state.rssi != lastRssi || now - lastRssiAt >= SLOW_FIELD_INTERVAL_MS)

                    val snapshot = Snapshot(
                        sensor = state,
                        light = light,
                        media = media,
                        audio = audio,
                        audioMask = mask,
                        secureSettings = device.secureSettingsGranted(),
                        ip = ip,
                        phoneBattery = phoneBattery,
                        now = now
                    )

                    val outcome = withContext(Dispatchers.IO) {
                        pushSnapshot(
                            client = client,
                            snapshot = snapshot,
                            includeSensor = sensorDue,
                            includeBattery = includeBattery,
                            includeRssi = includeRssi,
                            includeLight = luxDue,
                            includeDevice = deviceDue
                        )
                    }

                    if (sensorDue && outcome.sensorOk) {
                        lastSensorAt = now
                        lastTemperature = temperature ?: lastTemperature
                        lastHumidity = humidity ?: lastHumidity
                    }
                    if (includeBattery && outcome.batteryOk) {
                        lastBattery = state.batteryPercent
                        lastBatteryAt = now
                    }
                    if (includeRssi && outcome.rssiOk) {
                        lastRssi = state.rssi
                        lastRssiAt = now
                    }
                    if (luxDue && outcome.lightOk) {
                        lastLux = lux
                        lastLuxAt = now
                    }
                    if (deviceDue && outcome.deviceOk) {
                        lastDeviceAt = now
                        lastMediaKey = mediaKey
                        lastVolumePercent = audio.percent
                        lastReleased = released
                        lastPhoneBatteryKey = phoneBatteryKey
                        lastIp = ip ?: lastIp
                    }

                    if (outcome.pushedAny && outcome.firstError == null) {
                        failureStreak = 0
                        _status.update {
                            it.copy(
                                configured = true,
                                running = true,
                                lastSuccessMs = now,
                                lastError = null,
                                consecutiveFailures = 0
                            )
                        }
                    } else if (outcome.pushedAny) {
                        _status.update {
                            it.copy(
                                configured = true,
                                running = true,
                                lastSuccessMs = now,
                                lastError = outcome.firstError
                            )
                        }
                    } else if (outcome.firstError != null) {
                        failureStreak++
                        nextAttemptAt = now + backoffMs(failureStreak)
                        _status.update {
                            it.copy(
                                configured = true,
                                running = true,
                                lastError = outcome.firstError,
                                consecutiveFailures = failureStreak
                            )
                        }
                    }
                }
            }

            delay(TICK_MS)
        }
    }

    private data class PushOutcome(
        val sensorOk: Boolean,
        val batteryOk: Boolean,
        val rssiOk: Boolean,
        val lightOk: Boolean,
        val deviceOk: Boolean,
        val pushedAny: Boolean,
        val firstError: String?
    )

    /** Identity of a media snapshot for change detection; the album-art bitmap is deliberately out. */
    private fun mediaKey(media: MediaState): String = buildString {
        append(media.isActive).append('|')
        append(media.isPlaying).append('|')
        append(media.title).append('|')
        append(media.artist).append('|')
        append(media.packageName.orEmpty())
    }

    private fun phoneBatteryKey(battery: PhoneBatterySnapshot): String = buildString {
        append(battery.percent ?: -1).append('|')
        append(battery.charging).append('|')
        append(battery.temperatureC?.let { (it * 2.0).toInt() } ?: -1)
    }

    /** Tracks per-channel delivery so a failed channel is retried rather than marked synced. */
    private fun pushSnapshot(
        client: HaClient,
        snapshot: Snapshot,
        includeSensor: Boolean,
        includeBattery: Boolean,
        includeRssi: Boolean,
        includeLight: Boolean,
        includeDevice: Boolean
    ): PushOutcome {
        var firstError: String? = null
        var pushedAny = false
        var sensorOk = true
        var batteryOk = true
        var rssiOk = true
        var lightOk = true
        var deviceOk = true

        fun push(entityId: String, value: String, attributes: JSONObject): Boolean {
            val result = client.pushState(entityId, value, attributes)
            if (result.ok) {
                pushedAny = true
            } else if (firstError == null) {
                firstError = result.message
            }
            return result.ok
        }

        val state = snapshot.sensor
        val now = snapshot.now

        if (includeLight) {
            snapshot.light.lux?.let { lux ->
                lightOk = push(
                    ENTITY_ILLUMINANCE,
                    String.format(Locale.US, "%.0f", lux),
                    lightAttributes(snapshot.light, now)
                        .put("friendly_name", "环境光")
                        .put("device_class", "illuminance")
                        .put("state_class", "measurement")
                        .put("unit_of_measurement", "lx")
                        .put("icon", "mdi:brightness-5")
                )
            }
        }

        if (includeSensor) {
            state.temperatureC?.let { temperature ->
                if (!push(
                        ENTITY_TEMPERATURE,
                        String.format(Locale.US, "%.2f", temperature),
                        baseAttributes(state, now)
                            .put("friendly_name", "室内温度")
                            .put("device_class", "temperature")
                            .put("state_class", "measurement")
                            .put("unit_of_measurement", "°C")
                            .put("icon", "mdi:thermometer")
                    )
                ) {
                    sensorOk = false
                }
            }

            state.humidityPercent?.let { humidity ->
                if (!push(
                        ENTITY_HUMIDITY,
                        String.format(Locale.US, "%.1f", humidity),
                        baseAttributes(state, now)
                            .put("friendly_name", "室内湿度")
                            .put("device_class", "humidity")
                            .put("state_class", "measurement")
                            .put("unit_of_measurement", "%")
                            .put("icon", "mdi:water-percent")
                    )
                ) {
                    sensorOk = false
                }
            }

            if (includeBattery) {
                state.batteryPercent?.let { battery ->
                    batteryOk = push(
                        ENTITY_BATTERY,
                        battery.toString(),
                        baseAttributes(state, now)
                            .put("friendly_name", "温湿度计电量")
                            .put("device_class", "battery")
                            .put("state_class", "measurement")
                            .put("unit_of_measurement", "%")
                            .put("icon", "mdi:battery")
                    )
                }
            }

            if (includeRssi) {
                state.rssi?.let { rssi ->
                    rssiOk = push(
                        ENTITY_RSSI,
                        rssi.toString(),
                        baseAttributes(state, now)
                            .put("friendly_name", "温湿度计信号")
                            .put("device_class", "signal_strength")
                            .put("state_class", "measurement")
                            .put("unit_of_measurement", "dBm")
                            .put("icon", "mdi:signal")
                    )
                }
            }
        }

        if (includeDevice) {
            pushDevice(snapshot) { entityId, value, attributes ->
                if (!push(entityId, value, attributes)) {
                    deviceOk = false
                }
            }
        }

        return PushOutcome(
            sensorOk = sensorOk,
            batteryOk = batteryOk,
            rssiOk = rssiOk,
            lightOk = lightOk,
            deviceOk = deviceOk,
            pushedAny = pushedAny,
            firstError = firstError
        )
    }

    /**
     * Media, volume, the audio-release flag and the phone's address. Everything here is a plain
     * string/bool so the heartbeat re-push of an unchanged snapshot produces no `state_changed`
     * event — HA then neither floods the recorder nor wakes automations every minute.
     */
    private fun pushDevice(
        snapshot: Snapshot,
        push: (entityId: String, value: String, attributes: JSONObject) -> Unit
    ) {
        val media = snapshot.media
        val audio = snapshot.audio
        val playing = media.isPlaying

        push(
            ENTITY_MEDIA,
            media.title.ifBlank { MEDIA_IDLE_STATE },
            mediaAttributes(media)
                .put("friendly_name", "正在播放")
                .put("icon", "mdi:music-note")
                .put("available", media.isActive)
                .put("playing", playing)
        )

        push(
            ENTITY_MEDIA_PLAYING,
            if (playing) "on" else "off",
            mediaAttributes(media)
                .put("friendly_name", "媒体播放中")
                .put("icon", "mdi:play-circle")
                .put("device_class", "running")
        )

        push(
            ENTITY_VOLUME,
            audio.percent.toString(),
            JSONObject()
                .put("friendly_name", "媒体音量")
                .put("icon", "mdi:volume-high")
                .put("state_class", "measurement")
                .put("unit_of_measurement", "%")
                .put("volume", audio.volume)
                .put("max", audio.max.coerceAtLeast(1))
                .put("muted", audio.muted || audio.volume == 0)
        )

        push(
            ENTITY_AUDIO_RELEASED,
            if (snapshot.audioMask != 0) "on" else "off",
            JSONObject()
                .put("friendly_name", "蓝牙音频已释放")
                .put("icon", "mdi:bluetooth-off")
                .put("audio_mask", snapshot.audioMask)
                .put("secure_settings", snapshot.secureSettings)
        )

        snapshot.ip?.let { ip ->
            val port = prefs.haControlPort
            push(
                ENTITY_IP,
                ip,
                JSONObject()
                    .put("friendly_name", "ClockHub 地址")
                    .put("icon", "mdi:ip-network")
                    .put("port", port)
                    .put("base_url", "http://$ip:$port")
                    .put("control_enabled", prefs.haControlEnabled)
            )
        }

        val phoneBattery = snapshot.phoneBattery
        phoneBattery.percent?.let { pct ->
            push(
                ENTITY_PHONE_BATTERY,
                pct.toString(),
                JSONObject()
                    .put("friendly_name", "手机电量")
                    .put("device_class", "battery")
                    .put("state_class", "measurement")
                    .put("unit_of_measurement", "%")
                    .put("icon", if (phoneBattery.charging) "mdi:battery-charging" else "mdi:battery")
                    .put("charging", phoneBattery.charging)
                    .put("plugged", phoneBattery.plugged)
                    .put("temperature", phoneBattery.temperatureC ?: JSONObject.NULL)
            )
        }
        phoneBattery.temperatureC?.let { tempC ->
            push(
                ENTITY_PHONE_BATTERY_TEMP,
                String.format(Locale.US, "%.1f", tempC),
                JSONObject()
                    .put("friendly_name", "手机电池温度")
                    .put("device_class", "temperature")
                    .put("state_class", "measurement")
                    .put("unit_of_measurement", "°C")
                    .put("icon", "mdi:thermometer-alert")
            )
        }
        push(
            ENTITY_PHONE_CHARGING,
            if (phoneBattery.charging) "on" else "off",
            JSONObject()
                .put("friendly_name", "手机外接供电")
                .put("device_class", "plug")
                .put("icon", "mdi:power-plug")
                .put("plugged", phoneBattery.plugged)
        )
    }

    /** Fresh attribute block per entity: `title` / `artist` / `app` are shared by both media entities. */
    private fun mediaAttributes(media: MediaState): JSONObject = JSONObject()
        .put("title", media.title)
        .put("artist", media.artist)
        .put("app", media.packageName ?: JSONObject.NULL)

    private fun baseAttributes(state: SensorState, now: Long): JSONObject {        val ageSeconds = if (state.lastPacketTimeMs > 0L) {
            ((now - state.lastPacketTimeMs) / 1000).coerceAtLeast(0)
        } else {
            -1
        }
        return JSONObject()
            .put("source", "ClockHub BLE")
            .put("source_mac", state.macAddress ?: JSONObject.NULL)
            .put("source_name", state.deviceName ?: JSONObject.NULL)
            .put("age_seconds", ageSeconds)
    }

    /**
     * `is_dark` mirrors the phone's own night-mode verdict so an automation can trigger on it
     * directly; `threshold_lux` is exposed so HA never has to mirror the setting.
     */
    private fun lightAttributes(light: AmbientLightState, now: Long): JSONObject {
        val ageSeconds = if (light.atMs > 0L) {
            ((now - light.atMs) / 1000).coerceAtLeast(0)
        } else {
            -1
        }
        val threshold = prefs.lightThresholdLux
        return JSONObject()
            .put("source", "ClockHub 本机光感")
            .put("age_seconds", ageSeconds)
            .put("raw_lux", light.rawLux?.toDouble() ?: JSONObject.NULL)
            .put("threshold_lux", threshold.toDouble())
            .put("is_dark", light.lux != null && light.lux < threshold)
    }

    private fun backoffMs(failureStreak: Int): Long {
        val index = (failureStreak - 1).coerceIn(0, BACKOFF_MS.lastIndex)
        return BACKOFF_MS[index]
    }

    companion object {
        const val ENTITY_TEMPERATURE = "sensor.clockhub_indoor_temperature"
        const val ENTITY_HUMIDITY = "sensor.clockhub_indoor_humidity"
        const val ENTITY_BATTERY = "sensor.clockhub_indoor_battery"
        const val ENTITY_RSSI = "sensor.clockhub_indoor_rssi"
        const val ENTITY_ILLUMINANCE = "sensor.clockhub_illuminance"
        const val ENTITY_MEDIA = "sensor.clockhub_media"
        const val ENTITY_MEDIA_PLAYING = "binary_sensor.clockhub_media_playing"
        const val ENTITY_VOLUME = "sensor.clockhub_volume"
        const val ENTITY_AUDIO_RELEASED = "binary_sensor.clockhub_audio_released"
        const val ENTITY_IP = "sensor.clockhub_ip"
        const val ENTITY_PHONE_BATTERY = "sensor.clockhub_phone_battery"
        const val ENTITY_PHONE_BATTERY_TEMP = "sensor.clockhub_phone_battery_temperature"
        const val ENTITY_PHONE_CHARGING = "binary_sensor.clockhub_phone_charging"

        private const val MEDIA_IDLE_STATE = "无媒体"
        private const val TICK_MS = 3_000L
        private const val IP_POLL_INTERVAL_MS = 15_000L
        private const val MIN_PUSH_INTERVAL_MS = 10_000L
        private const val MAX_PUSH_INTERVAL_MS = 30_000L
        private const val LUX_MAX_PUSH_INTERVAL_MS = 60_000L
        private const val DEVICE_MAX_PUSH_INTERVAL_MS = 60_000L
        private const val SLOW_FIELD_INTERVAL_MS = 600_000L
        private const val TEMP_DELTA_C = 0.2
        private const val HUMIDITY_DELTA_PCT = 1.0
        // Tolerate IEEE-754 rounding (e.g. 23.2 - 23.0 == 0.1999999999999993 < 0.2).
        private const val DOUBLE_EPSILON = 1e-9
        private const val LUX_DELTA_LUX = 10f
        private val BACKOFF_MS = longArrayOf(5_000L, 10_000L, 30_000L, 60_000L)

        /**
         * Returns true on the very first push, when a previously null reading arrives for the first
         * time, or when temperature/humidity moves past its reporting threshold.
         */
        internal fun hasSensorChanged(
            lastSensorAt: Long,
            temperature: Double?,
            lastTemperature: Double?,
            humidity: Double?,
            lastHumidity: Double?
        ): Boolean = lastSensorAt == 0L ||
            (temperature != null &&
                (lastTemperature == null || abs(temperature - lastTemperature) >= TEMP_DELTA_C - DOUBLE_EPSILON)) ||
            (humidity != null &&
                (lastHumidity == null || abs(humidity - lastHumidity) >= HUMIDITY_DELTA_PCT - DOUBLE_EPSILON))

        /**
         * A move of ≥10 lx is worth reporting; so is a crossing of the night-mode threshold, however
         * small, because that is exactly the edge a light automation triggers on.
         */
        internal fun luxChanged(lux: Float, lastLux: Float?, threshold: Float): Boolean {
            if (lastLux == null) return true
            if (abs(lux - lastLux) >= LUX_DELTA_LUX) return true
            return (lastLux < threshold) != (lux < threshold)
        }
    }
}
