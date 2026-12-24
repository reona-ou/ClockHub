package com.reona.clockhub.util

import android.content.Context
import com.reona.clockhub.ble.BleSensorManager
import com.reona.clockhub.ha.AndroidAudioProfileBridge
import com.reona.clockhub.ha.AndroidBatteryReader
import com.reona.clockhub.ha.AndroidBleAdvertiseBridge
import com.reona.clockhub.ha.AndroidBleBridge
import com.reona.clockhub.ha.AndroidHaDeviceBridge
import com.reona.clockhub.ha.AndroidMediaBridge
import com.reona.clockhub.ha.ControlServer
import com.reona.clockhub.ha.HaSyncManager
import com.reona.clockhub.ha.NasStatusMonitor
import com.reona.clockhub.ha.NsdBroadcaster
import com.reona.clockhub.media.DeskMediaListenerService
import com.reona.clockhub.model.ScreenBanner
import com.reona.clockhub.model.ScreenControlState
import com.reona.clockhub.model.ScreenStatusSnapshot
import com.reona.clockhub.sensor.AmbientLightMonitor
import com.reona.clockhub.weather.HolidayRepository
import com.reona.clockhub.weather.NativeLocationProvider
import com.reona.clockhub.weather.OpenMeteoRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

/**
 * Lightweight application-scoped service holder avoiding Activity-scoped leaks or DI codegen.
 */
class AppContainer private constructor(context: Context) {
    private val appContext = context.applicationContext

    val prefsManager = PrefsManager(context)
    val bleSensorManager = BleSensorManager(context)

    /**
     * Samples the phone's own light sensor for the whole process lifetime, not just while
     * MainActivity is visible, so HA light automations never read a stale lux.
     */
    val ambientLightMonitor = AmbientLightMonitor(context)

    val locationProvider = NativeLocationProvider(context, prefsManager)
    val weatherRepository = OpenMeteoRepository(context, prefsManager)
    val holidayRepository = HolidayRepository(prefsManager)
    val appUpdateManager = AppUpdateManager(appContext)

    /** One bridge instance serves both the transport and volume faces of the control endpoint. */
    private val haBridge = AndroidMediaBridge(appContext)

    /** Releases the classic-audio profiles so another host can take a paired audio device over. */
    private val audioProfileBridge = AndroidAudioProfileBridge(appContext)

    /** Reads the host phone's own battery level, temperature and plug state. */
    val batteryReader = AndroidBatteryReader(appContext)

    private val nsdBroadcaster = NsdBroadcaster(appContext)

    private val _screenControl = MutableStateFlow(ScreenControlState())
    val screenControl: StateFlow<ScreenControlState> = _screenControl.asStateFlow()

    private val _screenStatus = MutableStateFlow(
        ScreenStatusSnapshot(
            brightnessPercent = (prefsManager.dayBrightness * 100f).roundToInt().coerceIn(1, 100)
        )
    )

    fun updateScreenStatus(deepSleep: Boolean, nightMode: Boolean, brightnessPercent: Int) {
        val ctrl = _screenControl.value
        _screenStatus.value = ScreenStatusSnapshot(
            deepSleep = deepSleep,
            nightMode = nightMode,
            brightnessPercent = brightnessPercent.coerceIn(1, 100),
            sleepOverride = ctrl.sleepOverride,
            nightOverride = ctrl.nightOverride
        )
    }

    fun clearSleepOverride() {
        _screenControl.update { it.copy(sleepOverride = null) }
        _screenStatus.update { it.copy(sleepOverride = null) }
    }

    fun dismissBanner(bannerId: Long) {
        _screenControl.update { current ->
            if (current.banner?.id == bannerId) current.copy(banner = null) else current
        }
    }

    private val screenBridge = object : ControlServer.ScreenBridge {
        override fun screenStatus(): ScreenStatusSnapshot = _screenStatus.value

        override fun setSleepOverride(sleep: Boolean?): ScreenStatusSnapshot {
            _screenControl.update { it.copy(sleepOverride = sleep) }
            val updated = _screenStatus.value.copy(
                deepSleep = sleep ?: _screenStatus.value.deepSleep,
                sleepOverride = sleep
            )
            _screenStatus.value = updated
            return updated
        }

        override fun setNightOverride(night: Boolean?): ScreenStatusSnapshot {
            _screenControl.update { it.copy(nightOverride = night) }
            val updated = _screenStatus.value.copy(
                nightMode = night ?: _screenStatus.value.nightMode,
                nightOverride = night
            )
            _screenStatus.value = updated
            return updated
        }

        override fun setBrightnessPercent(percent: Int?): ScreenStatusSnapshot {
            val targetBrightness = if (percent == null) {
                PrefsManager.DEFAULT_DAY_BRIGHTNESS
            } else {
                (percent.coerceIn(1, 100) / 100f).coerceAtMost(prefsManager.maxBrightness)
            }
            prefsManager.dayBrightness = targetBrightness
            val appliedPct = (targetBrightness * 100f).roundToInt().coerceIn(1, 100)
            _screenControl.update { it.copy(brightnessNonce = it.brightnessNonce + 1L) }
            val updated = _screenStatus.value.copy(brightnessPercent = appliedPct)
            _screenStatus.value = updated
            return updated
        }

        override fun showNotification(
            title: String,
            message: String,
            durationMs: Int
        ): ScreenBanner {
            val now = System.currentTimeMillis()
            val banner = ScreenBanner(
                id = now,
                title = title,
                message = message,
                expiresAtMs = now + durationMs
            )
            _screenControl.update { it.copy(banner = banner) }
            return banner
        }
    }

    /**
     * Pushes BLE thermometer, ambient light, media, volume, the audio-release flag, this phone's
     * address, and host battery telemetry into Home Assistant (outbound REST).
     */
    val haSyncManager = HaSyncManager(
        prefsManager,
        bleSensorManager.sensorState,
        ambientLightMonitor.state,
        DeskMediaListenerService.mediaState,
        AndroidHaDeviceBridge(
            audio = haBridge,
            profiles = audioProfileBridge,
            ipv4 = { ControlServer.localIpv4Address(appContext) },
            battery = { batteryReader.read() }
        )
    )

    /** Pulls NAS CPU usage, CPU temperature, and RAM usage from Home Assistant. */
    val nasStatusMonitor = NasStatusMonitor(
        prefs = prefsManager,
        isDeepSleep = { _screenStatus.value.deepSleep }
    )

    /** Starts generic BLE advertisements when HA triggers `ble/advertise`. */
    private val bleAdvertiseBridge = AndroidBleAdvertiseBridge(appContext)

    /** Holds / releases BLE links to devices already bonded to this phone. */
    private val bleBridge = AndroidBleBridge(appContext)

    /** Lets Home Assistant pull a status snapshot and drive media, volume, BLE links and BLE advertising. */
    val controlServer = ControlServer(
        sensorProvider = { bleSensorManager.sensorState.value },
        ambientLightProvider = { ambientLightMonitor.state.value },
        media = haBridge,
        audio = haBridge,
        bleAdvertiser = bleAdvertiseBridge,
        ble = bleBridge,
        audioProfiles = audioProfileBridge,
        tokenProvider = { prefsManager.haControlToken },
        phoneBatteryProvider = { batteryReader.read() },
        screen = screenBridge
    )

    init {
        applyHaConfiguration()
        ambientLightMonitor.start()
    }

    /**
     * Re-reads the HA settings and (re)binds the sync loop and control endpoint. Idempotent, so
     * every entry point (app start, settings save, activity resume) can call it freely.
     */
    fun applyHaConfiguration() {
        haSyncManager.restart()
        nasStatusMonitor.restart()
        controlServer.apply(prefsManager.haControlEnabled, prefsManager.haControlPort)
        if (prefsManager.haControlEnabled) {
            nsdBroadcaster.start(prefsManager.haControlPort)
        } else {
            nsdBroadcaster.stop()
        }
    }

    companion object {
        @Volatile
        private var instance: AppContainer? = null

        fun get(context: Context): AppContainer =
            instance ?: synchronized(this) {
                instance ?: AppContainer(context.applicationContext).also { instance = it }
            }
    }
}
