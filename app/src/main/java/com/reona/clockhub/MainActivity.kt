package com.reona.clockhub

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.TransitionDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.reona.clockhub.databinding.ActivityMainBinding
import com.reona.clockhub.media.DeskMediaListenerService
import com.reona.clockhub.model.MediaState
import com.reona.clockhub.model.NasStatusState
import com.reona.clockhub.model.ScreenBanner
import com.reona.clockhub.model.ScreenControlState
import com.reona.clockhub.model.SensorState
import com.reona.clockhub.model.WeatherState
import com.reona.clockhub.ui.DashboardLayoutPolicy
import com.reona.clockhub.ui.GoogleSansHelper
import com.reona.clockhub.ui.MusicShortcutPolicy
import com.reona.clockhub.ui.NightModePolicy
import com.reona.clockhub.ui.PixelDitherEffect
import com.reona.clockhub.ui.WeatherIconMapper
import com.reona.clockhub.util.AppContainer
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random

/**
 * OLED desk hub screen: clock, indoor BTHome v2 sensor, outdoor Open-Meteo weather,
 * active media controls, gesture dimming, and a layered OLED burn-in guard
 * (randomized 9-point pixel shift + sub-pixel jitter, night minimal layout,
 * brightness ceiling, idle dimming, and an optional deep-sleep window).
 */
class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivityMainBinding
    private lateinit var container: AppContainer

    private var audioManager: AudioManager? = null

    private var lightHysteresis = NightModePolicy.LightHysteresisState()
    private var lightDarkHoldJob: Job? = null
    private var isScheduledNightActive: Boolean = false
    private var lastNightActive: Boolean = false
    private var currentAppliedBrightness: Float = -1f
    private var nightBrightnessOverride: Float? = null
    private var pendingDayBrightnessToPersist: Float? = null

    private var pixelShiftIndex: Int = 0
    private var pixelShiftTick: Int = 0
    private var ditherEffect: PixelDitherEffect? = null
    private var deepSleepActive: Boolean = false
    private var deepSleepWakeUntilMs: Long = 0L
    private var deepSleepWakeJob: Job? = null
    private var lastSleepOverride: Boolean? = null
    private var brightnessHudHideJob: Job? = null
    private var bannerHideJob: Job? = null
    private var lastBannerId: Long = 0L
    private var lastBrightnessNonce: Long = 0L
    private var refreshRateLockJob: Job? = null
    private var lastHolidayDate: LocalDate? = null
    private var cachedMusicShortcuts: List<MusicShortcut> = emptyList()
    private var musicShortcutResolved: Boolean = false
    private var lastRenderedSensorKey: SensorRenderKey? = null
    private var lastRenderedAlbumArt: Bitmap? = null
    private var lastAppliedLayoutMode: DashboardLayoutPolicy.Mode? = null
    private var lastWeatherState: WeatherState? = null
    private var unboundHintShown: Boolean = false

    private data class SensorRenderKey(
        val boundMac: String?,
        val label: String?,
        val state: SensorState,
        val online: Boolean,
        val hasBlePerm: Boolean,
        val btEnabled: Boolean,
        val monitoring: Boolean
    )

    private data class MusicShortcut(
        val packageName: String,
        val label: CharSequence,
        val icon: Drawable?,
        val launchIntent: Intent
    )

    private enum class SwipeMode {
        NONE,
        BRIGHTNESS,
        VOLUME
    }

    // Touch gesture state for left brightness / right volume swipe & long-press settings entry
    private var touchSlop: Int = 0
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var startBrightness: Float = 0.35f
    private var startVolume: Int = 0
    private var maxVolume: Int = 15
    private var lastAppliedVolume: Int = -1
    private var candidateSwipeMode: SwipeMode = SwipeMode.NONE
    private var activeSwipeMode: SwipeMode = SwipeMode.NONE
    private var touchStartedOnMediaButton: Boolean = false

    private lateinit var longPressDetector: GestureDetector
    private lateinit var hotspotDoubleTapDetector: GestureDetector

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateBatteryWarning(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        GoogleSansHelper.applyToHierarchy(binding.root, mediumViewIds = MEDIUM_FONT_VIEW_IDS)

        container = AppContainer.get(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        touchSlop = ViewConfiguration.get(this).scaledTouchSlop

        setupWindowFlags()
        setupMediaControls()
        setupGestures()
        setupDynamicIndoorSizing()
        observeFlows()
        // Re-apply HA sync / control endpoint in case settings changed while the process lived on.
        container.applyHaConfiguration()
    }

    override fun onStart() {
        super.onStart()
        applyImmersiveMode()

        val prefs = container.prefsManager
        val boundMac = prefs.boundMac
        container.bleSensorManager.updateBoundMacPreview(boundMac, prefs.boundDeviceName)
        container.bleSensorManager.startMonitoring(boundMac)
        renderSensorState(container.bleSensorManager.sensorState.value)
        renderNasStatus(container.nasStatusMonitor.state.value)

        musicShortcutResolved = false
        DeskMediaListenerService.refresh(this)
        renderMediaState(DeskMediaListenerService.mediaState.value)
        applyDashboardLayout()

        if (boundMac.isNullOrBlank() && !unboundHintShown) {
            unboundHintShown = true
            showHud(getString(R.string.hud_unbound_settings_hint))
            scheduleBrightnessHudHide(UNBOUND_HINT_HUD_TIMEOUT_MS)
        }

        prefs.getCachedWeather()?.let { renderWeatherState(it) }

        // Passenger on the app-scoped monitor: it samples on its own for HA, we only attach
        // while visible so the night-mode hysteresis keeps receiving raw events.
        val lightMonitor = container.ambientLightMonitor
        if (prefs.lightSensorEnabled && lightMonitor.attach(this)) {
            lightMonitor.state.value.rawLux?.let { evaluateLightLevel(it) }
        } else {
            lightDarkHoldJob?.cancel()
            lightDarkHoldJob = null
            lightHysteresis = NightModePolicy.LightHysteresisState()
        }

        val batteryIntent = registerReceiver(
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        updateBatteryWarning(batteryIntent)

        setupPixelDither()
        if (!prefs.pixelShiftEnabled) {
            binding.bentoContainer.animate().cancel()
            binding.bentoContainer.translationX = 0f
            binding.bentoContainer.translationY = 0f
        }
        scheduleRefreshRateLockAfterTransition()
        evaluateNightMode(forceBrightness = true)
    }

    override fun onStop() {
        refreshRateLockJob?.cancel()
        lightDarkHoldJob?.cancel()
        lightDarkHoldJob = null
        container.bleSensorManager.stopMonitoring()
        container.ambientLightMonitor.detach(this)
        setDitherEnabled(false)
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            applyImmersiveMode()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_LIGHT) return
        val lux = event.values.firstOrNull() ?: return
        evaluateLightLevel(lux)
    }

    /**
     * Night-mode state machine over a raw lux reading: below the threshold for [LIGHT_DARK_HOLD_MS]
     * turns the minimal layout on, above threshold + [LIGHT_HYSTERESIS_LUX] turns it off, and the
     * deadband in between is ignored so a passing shadow cannot flap the panel.
     */
    private fun evaluateLightLevel(lux: Float) {
        val prefs = container.prefsManager
        if (!prefs.lightSensorEnabled) {
            lightDarkHoldJob?.cancel()
            lightDarkHoldJob = null
            lightHysteresis = NightModePolicy.LightHysteresisState()
            evaluateNightMode()
            return
        }

        val now = System.currentTimeMillis()
        val prev = lightHysteresis
        val next = NightModePolicy.evaluateLightSample(
            current = prev,
            lux = lux,
            thresholdLux = prefs.lightThresholdLux,
            nowMs = now
        )
        lightHysteresis = next

        if (next.isLightNightActive || next.lightDarkSinceMs == 0L) {
            lightDarkHoldJob?.cancel()
            lightDarkHoldJob = null
        } else if (prev.lightDarkSinceMs == 0L || lightDarkHoldJob?.isActive != true) {
            val remainingMs = (NightModePolicy.LIGHT_DARK_HOLD_MS - (now - next.lightDarkSinceMs)).coerceAtLeast(0L)
            lightDarkHoldJob?.cancel()
            lightDarkHoldJob = lifecycleScope.launch {
                delay(remainingMs)
                val updated = NightModePolicy.evaluatePendingDarkHold(
                    current = lightHysteresis,
                    nowMs = System.currentTimeMillis()
                )
                if (updated.isLightNightActive != lightHysteresis.isLightNightActive) {
                    lightHysteresis = updated
                    evaluateNightMode()
                }
            }
        }

        if (next.isLightNightActive != prev.isLightNightActive) {
            evaluateNightMode()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        // Deep-sleep window: the black overlay swallows input; any tap wakes the panel briefly.
        if (deepSleepActive) {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
                wakeFromDeepSleep()
            }
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                activeSwipeMode = SwipeMode.NONE
                touchStartedOnMediaButton = isTouchInsideMediaButtons(ev.rawX, ev.rawY)
                val inEdgeZone = isInSystemGestureEdge(ev.x, ev.y)
                val prefs = container.prefsManager
                val rootWidth = binding.root.width.coerceAtLeast(1)
                val isLeftHalf = ev.x < (rootWidth / 2f)

                candidateSwipeMode = when {
                    inEdgeZone || touchStartedOnMediaButton -> SwipeMode.NONE
                    isLeftHalf && prefs.swipeBrightnessEnabled -> SwipeMode.BRIGHTNESS
                    !isLeftHalf && prefs.swipeVolumeEnabled -> SwipeMode.VOLUME
                    else -> SwipeMode.NONE
                }

                startBrightness = currentEffectiveBrightness()
                val am = audioManager
                if (am != null) {
                    maxVolume = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    startVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    lastAppliedVolume = startVolume
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (candidateSwipeMode != SwipeMode.NONE) {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (activeSwipeMode == SwipeMode.NONE && abs(dy) > touchSlop && abs(dy) > abs(dx)) {
                        activeSwipeMode = candidateSwipeMode
                        // Cancel pending long-press and child ripple/click once vertical swipe engages
                        val cancel = MotionEvent.obtain(ev).apply {
                            action = MotionEvent.ACTION_CANCEL
                        }
                        longPressDetector.onTouchEvent(cancel)
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }

                    when (activeSwipeMode) {
                        SwipeMode.BRIGHTNESS -> {
                            val prefs = container.prefsManager
                            if (prefs.systemBrightnessEnabled) {
                                // Never silently flip the user's setting: just explain why the
                                // swipe does nothing while the system owns the backlight.
                                showHud(getString(R.string.hud_system_brightness_locked))
                                scheduleBrightnessHudHide()
                                return true
                            }
                            val viewHeight = binding.rootFrame.height.coerceAtLeast(1).toFloat()
                            val deltaFraction = -dy / (viewHeight * 0.75f)
                            val newBrightness = (startBrightness + deltaFraction)
                                .coerceIn(0.01f, prefs.maxBrightness)
                            applyWindowBrightness(newBrightness)
                            if (effectiveNightActive()) {
                                nightBrightnessOverride = newBrightness
                            } else {
                                pendingDayBrightnessToPersist = newBrightness
                            }
                            val percent = (newBrightness * 100f).roundToInt().coerceIn(1, 100)
                            showHud("亮度 $percent%")
                            return true
                        }

                        SwipeMode.VOLUME -> {
                            val viewHeight = binding.rootFrame.height.coerceAtLeast(1).toFloat()
                            val deltaFraction = -dy / (viewHeight * 0.65f)
                            val targetVolume = (startVolume + deltaFraction * maxVolume)
                                .roundToInt()
                                .coerceIn(0, maxVolume)
                            if (targetVolume != lastAppliedVolume) {
                                audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, targetVolume, 0)
                                lastAppliedVolume = targetVolume
                            }
                            val percent = (targetVolume * 100f / maxVolume).roundToInt().coerceIn(0, 100)
                            showHud("媒体音量 $percent%")
                            return true
                        }

                        SwipeMode.NONE -> Unit
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                pendingDayBrightnessToPersist?.let { value ->
                    container.prefsManager.dayBrightness = value
                    pendingDayBrightnessToPersist = null
                }
                if (activeSwipeMode != SwipeMode.NONE) {
                    activeSwipeMode = SwipeMode.NONE
                    candidateSwipeMode = SwipeMode.NONE
                    scheduleBrightnessHudHide()
                    return true
                }
                candidateSwipeMode = SwipeMode.NONE
            }
        }

        if (!touchStartedOnMediaButton) {
            longPressDetector.onTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun setupWindowFlags() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyImmersiveMode()
        setDisplayRefreshMode(highForTransition = false)
    }

    /**
     * Locks the idle desk-clock window to the lowest supported refresh rate (target 30 Hz;
     * 60 Hz minimum on K40 Pro) so burn-in shifts and periodic updates never wake VRR 120 Hz,
     * while allowing 120 Hz during activity transitions.
     */
    private fun setDisplayRefreshMode(highForTransition: Boolean) {
        val activeDisplay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display ?: @Suppress("DEPRECATION") windowManager.defaultDisplay
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay
        } ?: return

        val currentMode = activeDisplay.mode
        val sameResModes = activeDisplay.supportedModes.filter {
            it.physicalWidth == currentMode.physicalWidth &&
                it.physicalHeight == currentMode.physicalHeight
        }
        val targetMode = if (highForTransition) {
            sameResModes.maxByOrNull { it.refreshRate }
        } else {
            sameResModes
                .filter { it.refreshRate >= 29f }
                .minByOrNull { abs(it.refreshRate - 30f) }
        }

        val targetModeId = targetMode?.modeId ?: 0
        val targetRate = if (highForTransition) {
            targetMode?.refreshRate ?: 120f
        } else {
            30f
        }

        val attrs = window.attributes
        if (attrs.preferredDisplayModeId == targetModeId && attrs.preferredRefreshRate == targetRate) {
            return
        }
        window.attributes = attrs.apply {
            if (targetModeId != 0) {
                preferredDisplayModeId = targetModeId
            }
            preferredRefreshRate = targetRate
        }
    }

    private fun scheduleRefreshRateLockAfterTransition() {
        refreshRateLockJob?.cancel()
        setDisplayRefreshMode(highForTransition = true)
        refreshRateLockJob = lifecycleScope.launch {
            delay(TRANSITION_HIGH_REFRESH_HOLD_MS)
            setDisplayRefreshMode(highForTransition = false)
        }
    }

    private fun applyImmersiveMode() {
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupMediaControls() {
        binding.cardMedia.setOnClickListener {
            val active = DeskMediaListenerService.isNotificationListenerEnabled(this) &&
                DeskMediaListenerService.mediaState.value.isActive
            if (active) {
                DeskMediaListenerService.openActiveMediaApp(this)
            } else if (cachedMusicShortcuts.size == 1) {
                openMusicShortcut(cachedMusicShortcuts.first())
            }
        }
        binding.btnMediaPrev.setOnClickListener { btn ->
            animateMediaButtonTap(btn)
            DeskMediaListenerService.skipToPrevious(this)
        }
        binding.btnMediaPlayPause.setOnClickListener { btn ->
            animateMediaButtonTap(btn)
            DeskMediaListenerService.togglePlayPause(this)
        }
        binding.btnMediaNext.setOnClickListener { btn ->
            animateMediaButtonTap(btn)
            DeskMediaListenerService.skipToNext(this)
        }
    }

    private fun animateMediaButtonTap(view: View) {
        view.animate().cancel()
        view.animate()
            .scaleX(0.92f)
            .scaleY(0.92f)
            .setDuration(80L)
            .setInterpolator(DECELERATE)
            .withEndAction {
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(110L)
                    .setInterpolator(FAST_OUT_SLOW_IN)
                    .start()
            }
            .start()
    }

    private fun setupGestures() {
        longPressDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onLongPress(e: MotionEvent) {
                    if (activeSwipeMode == SwipeMode.NONE) {
                        openSettings()
                    }
                }
            }
        )

        hotspotDoubleTapDetector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    openSettings()
                    return true
                }
            }
        )
        binding.settingsHotspot.setOnTouchListener { _, event ->
            hotspotDoubleTapDetector.onTouchEvent(event)
            true
        }
        binding.cardHaBanner.setOnClickListener {
            hideHaBanner()
        }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    container.bleSensorManager.sensorState.collect { state ->
                        renderSensorState(state)
                    }
                }

                launch {
                    DeskMediaListenerService.mediaState.collect { media ->
                        renderMediaState(media)
                    }
                }

                launch {
                    container.screenControl.collect { ctrl ->
                        applyScreenControl(ctrl)
                    }
                }

                launch {
                    container.nasStatusMonitor.state.collect { nas ->
                        renderNasStatus(nas)
                    }
                }

                // Offline watchdog, midnight holiday check, and scheduled night-mode check (every 10 seconds)
                launch {
                    while (isActive) {
                        renderSensorState(container.bleSensorManager.sensorState.value)
                        renderNasStatus(container.nasStatusMonitor.state.value)
                        if (DeskMediaListenerService.isNotificationListenerEnabled(this@MainActivity) &&
                            (!DeskMediaListenerService.isBound() || !DeskMediaListenerService.mediaState.value.isActive)
                        ) {
                            DeskMediaListenerService.refresh(this@MainActivity)
                        }
                        evaluateNightMode()
                        val today = LocalDate.now()
                        if (today != lastHolidayDate) {
                            refreshHolidayForCountry(null, today)
                        }
                        delay(WATCHDOG_INTERVAL_MS)
                    }
                }

                // OLED guard: randomized 9-point hop every 2 min + sub-pixel jitter every 30 s
                launch {
                    while (isActive) {
                        delay(PIXEL_JITTER_INTERVAL_MS)
                        performPixelShift()
                    }
                }

                // Weather refresh loop
                launch {
                    runWeatherLoop()
                }
            }
        }
    }


    private suspend fun runWeatherLoop() {
        while (true) {
            val success = fetchWeatherOnce()
            val delayMs = if (success) WEATHER_REFRESH_MS else WEATHER_RETRY_MS
            delay(delayMs)
        }
    }

    private suspend fun fetchWeatherOnce(): Boolean {
        val prefs = container.prefsManager
        val coords = if (prefs.autoLocationEnabled) {
            container.locationProvider.getLocation(forceRefresh = false)
        } else {
            prefs.getManualLocation()
        }

        if (coords == null) {
            if (prefs.getCachedWeather() == null) {
                showWeatherUnconfigured()
            } else {
                binding.textWeatherLocation.text = prefs.getCachedWeather()?.locationName
                    ?: getString(R.string.weather_location_unset)
            }
            return false
        }

        val fallbackCoordLabel = String.format(Locale.US, "%.2f°, %.2f°", coords.first, coords.second)
        return coroutineScope {
            val locDetailsDeferred = async {
                container.locationProvider.resolveLocationDetails(coords.first, coords.second)
            }
            val weatherDeferred = async {
                container.weatherRepository.fetchWeather(coords.first, coords.second)
            }

            val locDetails = locDetailsDeferred.await()
            val resolvedName = locDetails.displayName?.takeIf { it.isNotBlank() } ?: fallbackCoordLabel
            val holidayJob = launch {
                refreshHolidayForCountry(locDetails.countryCode, LocalDate.now())
            }

            val result = weatherDeferred.await()
            holidayJob.join()
            result.fold(
                onSuccess = { weather ->
                    val withName = weather.copy(locationName = resolvedName)
                    prefs.saveCachedWeather(withName)
                    renderWeatherState(withName)
                    true
                },
                onFailure = {
                    val cached = prefs.getCachedWeather()
                    if (cached != null) {
                        renderWeatherState(cached.copy(locationName = cached.locationName ?: resolvedName))
                    } else {
                        binding.textWeatherLocation.text = resolvedName
                    }
                    false
                }
            )
        }
    }

    private suspend fun refreshHolidayForCountry(countryCode: String?, date: LocalDate) {
        val holiday = container.holidayRepository.getTodayHoliday(countryCode, date)
        lastHolidayDate = date
        if (!holiday.isNullOrBlank()) {
            binding.textHoliday.text = "· $holiday"
            binding.textHoliday.visibility = View.VISIBLE
        } else {
            binding.textHoliday.visibility = View.GONE
        }
    }

    private fun renderSensorState(state: SensorState) {
        val boundMac = container.prefsManager.boundMac
        val label = container.prefsManager.getSensorDisplayName()
            ?: getString(R.string.indoor_title)
        val online = state.isOnline()
        val ble = container.bleSensorManager
        val hasBlePerm = ble.hasBleScanPermission()
        val btEnabled = ble.isBluetoothEnabled()
        val monitoring = ble.isMonitoring.value
        val renderKey = SensorRenderKey(
            boundMac = boundMac,
            label = label,
            state = state,
            online = online,
            hasBlePerm = hasBlePerm,
            btEnabled = btEnabled,
            monitoring = monitoring
        )
        if (renderKey == lastRenderedSensorKey) return
        lastRenderedSensorKey = renderKey

        if (boundMac.isNullOrBlank()) {
            binding.textIndoorLabel.text = getString(R.string.indoor_title)
            binding.indoorReadingsGroup.visibility = View.GONE
            binding.textSensorHint.visibility = View.VISIBLE
            binding.textSensorMeta.text = ""
            binding.textSensorMeta.visibility = View.GONE
            tintStatusDot(binding.viewSensorStatusDot, R.color.status_offline)
            applyDashboardLayout()
            return
        }

        applyDashboardLayout()
        binding.textIndoorLabel.text = label
        binding.indoorReadingsGroup.visibility = View.VISIBLE
        binding.textSensorHint.visibility = View.GONE

        if (!state.hasReadings()) {
            binding.textIndoorTemp.text = "--.-°C"
            binding.textIndoorHumidity.text = "--.-%"
            binding.indoorReadingsGroup.alpha = 0.55f
            binding.textSensorMeta.text = when {
                !hasBlePerm -> getString(R.string.indoor_need_ble_permission)
                !btEnabled -> getString(R.string.indoor_bt_off)
                monitoring -> getString(R.string.indoor_waiting_packet)
                else -> getString(R.string.indoor_scan_retrying)
            }
            binding.textSensorMeta.visibility = View.VISIBLE
            tintStatusDot(binding.viewSensorStatusDot, R.color.status_offline)
            fitIndoorReadingsText()
            return
        }

        binding.textIndoorTemp.text = state.temperatureC?.let {
            String.format(Locale.US, "%.1f°C", it)
        } ?: "--.-°C"
        binding.textIndoorHumidity.text = state.humidityPercent?.let {
            String.format(Locale.US, "%.1f%%", it)
        } ?: "--.-%"

        binding.indoorReadingsGroup.alpha = if (online) 1.0f else OFFLINE_ALPHA
        tintStatusDot(
            binding.viewSensorStatusDot,
            if (online) R.color.status_online else R.color.status_offline
        )

        val batteryText = state.batteryPercent?.let { "$it%" }
            ?: state.voltageV?.let { String.format(Locale.US, "%.2fV", it) }
        val metaText = when {
            !online && batteryText != null -> "$batteryText · ${getString(R.string.indoor_offline)}"
            !online -> getString(R.string.indoor_offline)
            batteryText != null -> batteryText
            else -> ""
        }
        binding.textSensorMeta.text = metaText
        binding.textSensorMeta.visibility = if (metaText.isEmpty()) View.GONE else View.VISIBLE
        fitIndoorReadingsText()
    }

    private fun renderWeatherState(state: WeatherState) {
        lastWeatherState = state
        if (!state.hasData()) {
            showWeatherUnconfigured()
            return
        }

        binding.weatherDataGroup.visibility = View.VISIBLE
        binding.textWeatherDetails.visibility = View.VISIBLE
        binding.textWeatherHint.visibility = View.GONE

        binding.textWeatherLocation.text = state.locationName?.takeIf { it.isNotBlank() }
            ?: container.prefsManager.getEffectiveCoordinates()?.let {
                container.prefsManager.getCachedLocationNameFor(it.first, it.second)
                    ?: String.format(Locale.US, "%.2f°, %.2f°", it.first, it.second)
            }
            ?: getString(R.string.weather_location_unset)

        binding.imageWeatherIcon.setImageResource(WeatherIconMapper.iconRes(state.weatherCode))
        binding.textWeatherTemp.text = state.temperatureC?.let {
            String.format(Locale.US, "%.1f°C", it)
        } ?: "--°C"
        binding.textWeatherDesc.text = WeatherIconMapper.description(state.weatherCode)

        val multiline = lastAppliedLayoutMode == DashboardLayoutPolicy.Mode.NO_SENSOR_NO_MEDIA
        binding.textWeatherDetails.text = DashboardLayoutPolicy.formatWeatherDetails(
            tempMinC = state.tempMinC,
            tempMaxC = state.tempMaxC,
            apparentTempC = state.apparentTemperatureC,
            humidityPercent = state.humidityPercent,
            multiline = multiline
        )

        if (state.updatedAtMs > 0L) {
            val timeStr = Instant.ofEpochMilli(state.updatedAtMs)
                .atZone(ZoneId.systemDefault())
                .format(TIME_FORMATTER)
            binding.textWeatherUpdated.text = if (state.isFromCache) {
                timeStr + getString(R.string.weather_cache_suffix)
            } else {
                timeStr
            }
        } else {
            binding.textWeatherUpdated.text = ""
        }
    }

    private fun showWeatherUnconfigured() {
        binding.textWeatherLocation.text = getString(R.string.weather_location_unset)
        binding.weatherDataGroup.visibility = View.GONE
        binding.textWeatherDetails.visibility = View.GONE
        binding.textWeatherHint.visibility = View.VISIBLE
        binding.textWeatherUpdated.text = ""
    }

    private fun renderMediaState(state: MediaState) {
        val permitted = DeskMediaListenerService.isNotificationListenerEnabled(this)
        if (!permitted || !state.isActive) {
            lastRenderedAlbumArt = null
            binding.textMediaTitle.isSelected = false
            val shortcuts = resolveMusicShortcuts()
            if (shortcuts.isEmpty()) {
                binding.cardMedia.visibility = View.GONE
                applyDashboardLayout()
                return
            }
            binding.cardMedia.visibility = View.VISIBLE
            binding.cardMedia.isClickable = shortcuts.size == 1
            binding.imageMediaArt.setImageDrawable(null)
            binding.imageMediaArt.visibility = View.GONE
            binding.viewMediaArtScrim.visibility = View.GONE
            binding.mediaActiveGroup.visibility = View.GONE
            binding.mediaShortcutGroup.visibility = View.VISIBLE
            if (shortcuts.size == 1) {
                val single = shortcuts.first()
                binding.mediaShortcutSingleGroup.visibility = View.VISIBLE
                binding.mediaShortcutGrid.visibility = View.GONE
                binding.imageMediaShortcutIcon.setImageDrawable(single.icon)
                binding.textMediaShortcutLabel.text = single.label
            } else {
                binding.mediaShortcutSingleGroup.visibility = View.GONE
                binding.mediaShortcutGrid.visibility = View.VISIBLE
                renderMusicShortcutGrid(shortcuts)
            }
            applyDashboardLayout()
            syncNightMinimalAlpha(animated = false)
            return
        }

        binding.cardMedia.visibility = View.VISIBLE
        binding.cardMedia.isClickable = true
        binding.mediaShortcutGroup.visibility = View.GONE
        binding.mediaActiveGroup.visibility = View.VISIBLE
        updateAlbumArtWithCrossfade(if (state.isPlaying) state.albumArt else null)
        binding.textMediaTitle.text = state.title.ifBlank { getString(R.string.media_unknown_title) }
        binding.textMediaTitle.isSelected = state.isPlaying && !effectiveNightActive()
        binding.textMediaArtist.text = state.artist.ifBlank { getString(R.string.media_unknown_artist) }
        binding.btnMediaPlayPause.setIconResource(
            if (state.isPlaying) R.drawable.ic_media_pause else R.drawable.ic_media_play
        )
        applyDashboardLayout()
        // A card that just became visible must respect an active night minimal layout
        syncNightMinimalAlpha(animated = false)
    }

    private fun updateAlbumArtWithCrossfade(newArt: Bitmap?) {
        if (newArt == null) {
            lastRenderedAlbumArt = null
            binding.imageMediaArt.setImageDrawable(null)
            binding.imageMediaArt.visibility = View.GONE
            binding.viewMediaArtScrim.visibility = View.GONE
            return
        }
        val previous = lastRenderedAlbumArt
        if (previous === newArt && binding.imageMediaArt.visibility == View.VISIBLE) {
            return
        }
        lastRenderedAlbumArt = newArt
        binding.imageMediaArt.visibility = View.VISIBLE
        binding.viewMediaArtScrim.visibility = View.VISIBLE
        val nextDrawable = BitmapDrawable(resources, newArt)
        if (previous != null) {
            val transition = TransitionDrawable(arrayOf(BitmapDrawable(resources, previous), nextDrawable))
            transition.isCrossFadeEnabled = true
            binding.imageMediaArt.setImageDrawable(transition)
            transition.startTransition(ALBUM_ART_CROSSFADE_MS)
        } else {
            binding.imageMediaArt.setImageDrawable(nextDrawable)
        }
    }

    private fun performPixelShift() {
        binding.bentoContainer.animate().cancel()
        if (!container.prefsManager.pixelShiftEnabled) {
            if (binding.bentoContainer.translationX != 0f || binding.bentoContainer.translationY != 0f) {
                binding.bentoContainer.translationX = 0f
                binding.bentoContainer.translationY = 0f
            }
            return
        }

        pixelShiftTick++
        val ticksPerHop = (PIXEL_SHIFT_INTERVAL_MS / PIXEL_JITTER_INTERVAL_MS).toInt().coerceAtLeast(1)
        val hop = pixelShiftTick % ticksPerHop == 0
        if (hop) {
            pixelShiftIndex = nextPixelShiftIndex()
        }

        val density = resources.displayMetrics.density
        val (dxDp, dyDp) = PIXEL_SHIFT_GRID_DP[pixelShiftIndex]
        // ±2 px jitter keeps each pixel's duty cycle even while a hop point is held.
        // Snap to integer physical pixels in a single frame: fractional animated translation
        // causes sub-pixel resampling shimmer across the dither grid and triggers 120 Hz VRR boosts.
        val jitterX = Random.nextInt(5) - 2
        val jitterY = Random.nextInt(5) - 2
        binding.bentoContainer.translationX = ((dxDp * density).roundToInt() + jitterX).toFloat()
        binding.bentoContainer.translationY = ((dyDp * density).roundToInt() + jitterY).toFloat()
    }

    /** Picks a random grid point other than the current one, so the drift shows no visible rhythm. */
    private fun nextPixelShiftIndex(): Int {
        if (PIXEL_SHIFT_GRID_DP.size <= 1) return 0
        var next = pixelShiftIndex
        while (next == pixelShiftIndex) {
            next = Random.nextInt(PIXEL_SHIFT_GRID_DP.size)
        }
        return next
    }

    private fun evaluateNightMode(forceBrightness: Boolean = false) {
        val prefs = container.prefsManager
        if (prefs.lightSensorEnabled) {
            lightHysteresis = NightModePolicy.evaluatePendingDarkHold(
                current = lightHysteresis,
                nowMs = System.currentTimeMillis()
            )
        }
        evaluateDeepSleep()

        isScheduledNightActive = if (prefs.scheduledNightEnabled) {
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            NightModePolicy.isInScheduledNight(hour)
        } else {
            false
        }

        val night = effectiveNightActive()
        if (!night && lastNightActive) {
            nightBrightnessOverride = null
        }
        if (night != lastNightActive) {
            lastNightActive = night
            binding.textMediaTitle.isSelected = DeskMediaListenerService.mediaState.value.isPlaying && !night
        }

        val targetAlpha = if (night) prefs.nightAlpha else 1.0f
        if (abs(binding.bentoContainer.alpha - targetAlpha) > 0.01f) {
            binding.bentoContainer.animate().cancel()
            binding.bentoContainer.animate()
                .alpha(targetAlpha)
                .setStartDelay(if (night) 80L else 0L)
                .setDuration(if (night) 600L else 450L)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .start()
        }

        // Night minimal layout: kill the secondary cards so only clock/date pixels stay lit.
        syncNightMinimalAlpha(night = night, animated = true)

        // System brightness mode: drop our override and let the OS (including its own
        // auto-brightness) drive the panel. Night mode and deep sleep still override.
        val useSystemBrightness = prefs.systemBrightnessEnabled && !night && !deepSleepActive
        val targetBrightness: Float? = when {
            deepSleepActive -> DEEP_SLEEP_BRIGHTNESS
            night -> nightBrightnessOverride ?: prefs.nightBrightness
            useSystemBrightness -> null
            else -> prefs.dayBrightness
        }

        if (targetBrightness == null) {
            clearWindowBrightnessOverride()
        } else {
            val clamped = targetBrightness.coerceAtMost(prefs.maxBrightness)
            if (forceBrightness || abs(currentAppliedBrightness - clamped) > 0.005f) {
                applyWindowBrightness(clamped)
            }
        }
        val effectivePct = (currentEffectiveBrightness() * 100f).roundToInt().coerceIn(1, 100)
        container.updateScreenStatus(deepSleepActive, night, effectivePct)
    }

    /** Hands brightness control back to the system (screenBrightness = -1). */
    private fun clearWindowBrightnessOverride() {
        if (currentAppliedBrightness == -1f) return
        currentAppliedBrightness = -1f
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    /**
     * Fades the indoor / weather / media cards to alpha 0 during night hours.
     * The views stay in the hierarchy (INVISIBLE would re-layout the clock and resize it).
     */
    private fun syncNightMinimalAlpha(
        night: Boolean = effectiveNightActive(),
        animated: Boolean
    ) {
        val hide = night && container.prefsManager.nightMinimalEnabled
        val target = if (hide) 0f else 1f
        for (view in listOf(binding.cardIndoor, binding.cardNas, binding.cardWeather, binding.cardMedia)) {
            if (view.visibility != View.VISIBLE) continue
            if (abs(view.alpha - target) < 0.01f) continue
            view.animate().cancel()
            if (animated) {
                view.animate()
                    .alpha(target)
                    .setStartDelay(if (hide) 0L else 80L)
                    .setDuration(if (hide) 450L else 500L)
                    .setInterpolator(FAST_OUT_SLOW_IN)
                    .start()
            } else {
                view.alpha = target
            }
        }
    }

    private fun syncBottomCardsLayout() {
        val showIndoor = !container.prefsManager.boundMac.isNullOrBlank()
        val showNas = container.nasStatusMonitor.state.value.enabled
        val density = resources.displayMetrics.density

        binding.bottomCardsRow.visibility = if (showIndoor || showNas) View.VISIBLE else View.GONE
        binding.cardIndoor.visibility = if (showIndoor) View.VISIBLE else View.GONE
        binding.cardNas.visibility = if (showNas) View.VISIBLE else View.GONE

        if (showIndoor && showNas) {
            setLinearWeight(binding.cardIndoor, 62f)
            setLinearWeight(binding.cardNas, 38f)
            (binding.cardNas.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetMargin = (12 * density).roundToInt()
                if (lp.marginStart != targetMargin) {
                    lp.marginStart = targetMargin
                    binding.cardNas.layoutParams = lp
                }
            }
            val padH = (16 * density).roundToInt()
            val padV = (10 * density).roundToInt()
            binding.indoorCardContent.setPadding(padH, padV, padH, padV)
            (binding.textIndoorHumidity.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                val targetMargin = (10 * density).roundToInt()
                if (lp.marginStart != targetMargin) {
                    lp.marginStart = targetMargin
                    binding.textIndoorHumidity.layoutParams = lp
                }
            }
        } else {
            if (showIndoor) {
                setLinearWeight(binding.cardIndoor, 100f)
                val padH = (20 * density).roundToInt()
                val padV = (14 * density).roundToInt()
                binding.indoorCardContent.setPadding(padH, padV, padH, padV)
                (binding.textIndoorHumidity.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    val targetMargin = (16 * density).roundToInt()
                    if (lp.marginStart != targetMargin) {
                        lp.marginStart = targetMargin
                        binding.textIndoorHumidity.layoutParams = lp
                    }
                }
            }
            if (showNas) {
                setLinearWeight(binding.cardNas, 100f)
                (binding.cardNas.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
                    if (lp.marginStart != 0) {
                        lp.marginStart = 0
                        binding.cardNas.layoutParams = lp
                    }
                }
            }
        }
        fitIndoorReadingsText()
    }

    private fun setupDynamicIndoorSizing() {
        binding.indoorReadingsGroup.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                binding.indoorReadingsGroup.post { fitIndoorReadingsText() }
            }
        }
        binding.cardWeather.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                binding.cardWeather.post { fitWeatherCard() }
            }
        }
        binding.cardMedia.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                binding.cardMedia.post { fitMediaCard() }
            }
        }
    }

    private fun fitWeatherCard() {
        val hDp = binding.cardWeather.height / resources.displayMetrics.density
        if (hDp <= 0f) return
        val mode = lastAppliedLayoutMode ?: DashboardLayoutPolicy.Mode.FULL
        val spec = DashboardLayoutPolicy.specFor(mode)
        // Gently compact the weather icon and primary temp on short screens (e.g. 720p) while
        // preserving full spec sizes on normal/tall displays.
        val scale = (hDp / 132f).coerceIn(0.80f, 1.0f)
        val density = resources.displayMetrics.density
        val iconPx = (spec.weatherIconDp * scale * density).roundToInt()
        val iconLp = binding.imageWeatherIcon.layoutParams
        if (iconLp.width != iconPx || iconLp.height != iconPx) {
            iconLp.width = iconPx
            iconLp.height = iconPx
            binding.imageWeatherIcon.layoutParams = iconLp
        }
        val targetTempSp = (spec.weatherTempSp * scale * 2f).toInt() / 2f
        @Suppress("DEPRECATION")
        val scaledDensity = resources.displayMetrics.scaledDensity.takeIf { it > 0f } ?: density
        if (abs(binding.textWeatherTemp.textSize / scaledDensity - targetTempSp) >= 0.5f) {
            binding.textWeatherTemp.setTextSize(TypedValue.COMPLEX_UNIT_SP, targetTempSp)
        }
    }

    private fun fitMediaCard() {
        val hDp = binding.cardMedia.height / resources.displayMetrics.density
        if (hDp <= 0f) return
        val density = resources.displayMetrics.density
        val scale = (hDp / 210f).coerceIn(0.78f, 1.0f)
        val btnTopMargin = (14f * scale * density).roundToInt()
        (binding.mediaButtonsRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            if (lp.topMargin != btnTopMargin) {
                lp.topMargin = btnTopMargin
                binding.mediaButtonsRow.layoutParams = lp
            }
        }
        val playH = (52f * scale * density).roundToInt()
        val playW = (68f * scale * density).roundToInt()
        val playLp = binding.btnMediaPlayPause.layoutParams
        if (playLp.height != playH || playLp.width != playW) {
            playLp.height = playH
            playLp.width = playW
            binding.btnMediaPlayPause.layoutParams = playLp
        }
        val sideSize = (48f * scale * density).roundToInt()
        for (btn in listOf(binding.btnMediaPrev, binding.btnMediaNext)) {
            val lp = btn.layoutParams
            if (lp.height != sideSize || lp.width != sideSize) {
                lp.height = sideSize
                lp.width = sideSize
                btn.layoutParams = lp
            }
        }
        val mode = lastAppliedLayoutMode ?: DashboardLayoutPolicy.Mode.FULL
        val spec = DashboardLayoutPolicy.specFor(mode)
        val targetTitleSp = (spec.mediaTitleSp * scale.coerceAtLeast(0.86f) * 2f).toInt() / 2f
        @Suppress("DEPRECATION")
        val scaledDensity = resources.displayMetrics.scaledDensity.takeIf { it > 0f } ?: density
        if (abs(binding.textMediaTitle.textSize / scaledDensity - targetTitleSp) >= 0.5f) {
            binding.textMediaTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, targetTitleSp)
        }
    }

    private fun fitIndoorReadingsText() {
        val group = binding.indoorReadingsGroup
        val availW = group.width.toFloat()
        val availH = group.height.toFloat()
        if (availW <= 0f || availH <= 0f) return

        val tempText = binding.textIndoorTemp.text?.toString().orEmpty()
        val humText = binding.textIndoorHumidity.text?.toString().orEmpty()
        // Use a stable width floor ("88.8°C" / "88.8%") so digits don't rescale on minor changes,
        // while longer strings like "-12.3°C" or "100.0%" shrink automatically.
        val tempSample = if (tempText.length > 6) tempText else "88.8°C"
        val humSample = if (humText.length > 5) humText else "88.8%"

        val refPx = 100f
        val tempPaint = android.text.TextPaint(binding.textIndoorTemp.paint).apply { textSize = refPx }
        val humPaint = android.text.TextPaint(binding.textIndoorHumidity.paint).apply { textSize = refPx }
        val gapPx = ((binding.textIndoorHumidity.layoutParams as? ViewGroup.MarginLayoutParams)?.marginStart ?: 0).toFloat()
        val dualCard = binding.cardNas.visibility == View.VISIBLE
        val maxTempSp = if (dualCard) 46f else 54f
        val density = resources.displayMetrics.density

        @Suppress("DEPRECATION")
        val scaledDensity = resources.displayMetrics.scaledDensity.takeIf { it > 0f } ?: density
        val targetTempSp = DashboardLayoutPolicy.computeIndoorTempSp(
            availableWidthPx = availW * 0.96f,
            availableHeightPx = availH,
            tempWidthPerPx = tempPaint.measureText(tempSample) / refPx,
            humWidthPerPx = humPaint.measureText(humSample) / refPx,
            gapPx = gapPx,
            scaledDensity = scaledDensity,
            maxTempSp = maxTempSp
        )
        val targetHumSp = (targetTempSp * 0.58f * 2f).toInt() / 2f

        val currentTempSp = binding.textIndoorTemp.textSize / scaledDensity
        val currentHumSp = binding.textIndoorHumidity.textSize / scaledDensity
        if (abs(currentTempSp - targetTempSp) >= 0.5f) {
            binding.textIndoorTemp.setTextSize(TypedValue.COMPLEX_UNIT_SP, targetTempSp)
        }
        if (abs(currentHumSp - targetHumSp) >= 0.5f) {
            binding.textIndoorHumidity.setTextSize(TypedValue.COMPLEX_UNIT_SP, targetHumSp)
        }
    }

    private fun renderNasStatus(state: NasStatusState) {
        val wasVisible = binding.cardNas.visibility == View.VISIBLE
        syncBottomCardsLayout()
        val isNowVisible = binding.cardNas.visibility == View.VISIBLE
        if (wasVisible != isNowVisible) {
            applyDashboardLayout()
        }
        if (!state.enabled) return
        if (!wasVisible) {
            syncNightMinimalAlpha(animated = false)
        }
        binding.textNasLabel.text = container.prefsManager.nasCustomName
            .ifBlank { getString(R.string.nas_title_default) }

        if (!state.hasAnyMetric()) {
            binding.nasMetricsGroup.visibility = View.GONE
            binding.textNasOffline.visibility = View.VISIBLE
            binding.textNasOffline.text = if (state.lastError != null) "离线" else "拉取中…"
            binding.textNasOffline.alpha = 0.7f
            tintStatusDot(binding.viewNasStatusDot, R.color.status_offline)
            return
        }

        val stale = state.isStale()
        val tempWarn = !stale && state.cpuTempC != null && state.cpuTempC >= NasStatusState.WARN_TEMP_C
        val ramWarn = !stale && state.ramPercent != null && state.ramPercent >= NasStatusState.WARN_RAM_PERCENT
        val dotColor = when {
            stale -> R.color.status_offline
            tempWarn || ramWarn -> R.color.status_warn
            else -> R.color.status_online
        }

        binding.nasMetricsGroup.visibility = View.VISIBLE
        binding.nasMetricsGroup.alpha = if (stale) 0.45f else 1f
        binding.textNasOffline.visibility = View.GONE
        tintStatusDot(binding.viewNasStatusDot, dotColor)

        val cpu = state.cpuPercent
        binding.rowNasCpu.visibility = if (cpu != null) View.VISIBLE else View.GONE
        if (cpu != null) {
            binding.textNasCpuValue.text = String.format(java.util.Locale.US, "%.0f%%", cpu)
        }

        val temp = state.cpuTempC
        binding.rowNasTemp.visibility = if (temp != null) View.VISIBLE else View.GONE
        if (temp != null) {
            binding.textNasTempValue.text = String.format(java.util.Locale.US, "%.0f°C", temp)
            binding.textNasTempValue.setTextColor(
                ContextCompat.getColor(this, if (tempWarn) R.color.status_warn else R.color.text_primary)
            )
        }

        val ram = state.ramPercent
        binding.rowNasRam.visibility = if (ram != null) View.VISIBLE else View.GONE
        if (ram != null) {
            binding.textNasRamValue.text = String.format(java.util.Locale.US, "%.0f%%", ram)
            binding.textNasRamValue.setTextColor(
                ContextCompat.getColor(this, if (ramWarn) R.color.status_warn else R.color.text_primary)
            )
        }
    }

    /**
     * Sub-pixel dithering (API 33+) applied to the non-translating [ditherContainer] so the
     * physical-pixel mask never shifts or blurs when [bentoContainer] moves. Paused during deep sleep.
     */
    private fun setupPixelDither() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val prefs = container.prefsManager
        if (ditherEffect == null) {
            ditherEffect = PixelDitherEffect(binding.ditherContainer)
        }
        ditherEffect?.setLevel(prefs.pixelDitherLevel)
        ditherEffect?.setIntervalMs(prefs.pixelDitherIntervalSec * 1000L)
        setDitherEnabled(prefs.pixelDitherEnabled && !deepSleepActive)
    }

    /** Pixel dithering only exists on API 33+; guard the call for the lint API contract. */
    private fun setDitherEnabled(enabled: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ditherEffect?.setEnabled(enabled)
        }
    }

    /**
     * Optional deep-sleep window: content is fully blacked out (no lit pixels at all),
     * and a tap wakes the panel for [DEEP_SLEEP_WAKE_MS] before it goes dark again.
     */
    private fun evaluateDeepSleep() {
        val prefs = container.prefsManager
        val active = NightModePolicy.shouldDeepSleep(
            sleepOverride = container.screenControl.value.sleepOverride,
            deepSleepEnabled = prefs.deepSleepEnabled,
            hourOfDay = Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
            startHour = prefs.deepSleepStartHour,
            endHour = prefs.deepSleepEndHour,
            nowMs = System.currentTimeMillis(),
            wakeUntilMs = deepSleepWakeUntilMs
        )
        setDeepSleepMask(active)
    }

    private fun applyScreenControl(ctrl: ScreenControlState) {
        val forceBrightness = ctrl.brightnessNonce != lastBrightnessNonce
        if (forceBrightness) {
            lastBrightnessNonce = ctrl.brightnessNonce
            nightBrightnessOverride = null
        }
        if (ctrl.sleepOverride == true && lastSleepOverride != true) {
            deepSleepWakeUntilMs = 0L
        }
        lastSleepOverride = ctrl.sleepOverride
        evaluateNightMode(forceBrightness = forceBrightness)

        val banner = ctrl.banner
        if (banner != null && banner.id != lastBannerId && banner.expiresAtMs > System.currentTimeMillis()) {
            lastBannerId = banner.id
            showHaBanner(banner)
        } else if (banner == null && binding.cardHaBanner.visibility == View.VISIBLE) {
            hideHaBanner()
        }
    }

    private fun showHaBanner(banner: ScreenBanner) {
        bannerHideJob?.cancel()
        binding.cardHaBanner.animate().cancel()
        if (banner.title.isNotBlank()) {
            binding.textHaBannerTitle.text = banner.title
            binding.textHaBannerTitle.visibility = View.VISIBLE
        } else {
            binding.textHaBannerTitle.visibility = View.GONE
        }
        binding.textHaBannerMessage.text = banner.message
        val slidePx = 24f * resources.displayMetrics.density
        binding.cardHaBanner.alpha = 0f
        binding.cardHaBanner.translationY = -slidePx
        binding.cardHaBanner.visibility = View.VISIBLE
        binding.cardHaBanner.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(280L)
            .setInterpolator(FAST_OUT_SLOW_IN)
            .start()

        val remainingMs = (banner.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(500L)
        bannerHideJob = lifecycleScope.launch {
            delay(remainingMs)
            hideHaBanner()
            container.dismissBanner(banner.id)
        }
    }

    private fun hideHaBanner() {
        bannerHideJob?.cancel()
        if (binding.cardHaBanner.visibility != View.VISIBLE) return
        val slidePx = 16f * resources.displayMetrics.density
        binding.cardHaBanner.animate().cancel()
        binding.cardHaBanner.animate()
            .alpha(0f)
            .translationY(-slidePx)
            .setDuration(200L)
            .setInterpolator(FAST_OUT_SLOW_IN)
            .withEndAction {
                binding.cardHaBanner.visibility = View.GONE
                binding.cardHaBanner.alpha = 1f
                binding.cardHaBanner.translationY = 0f
            }
            .start()
    }

    private fun setDeepSleepMask(active: Boolean) {
        if (deepSleepActive == active) return
        deepSleepActive = active
        binding.viewSleepMask.animate().cancel()
        if (active) {
            setDitherEnabled(false)
            binding.viewSleepMask.alpha = 0f
            binding.viewSleepMask.visibility = View.VISIBLE
            binding.viewSleepMask.animate()
                .alpha(1f)
                .setDuration(1200L)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .start()
        } else {
            binding.viewSleepMask.animate()
                .alpha(0f)
                .setDuration(600L)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .withEndAction {
                    if (!deepSleepActive) binding.viewSleepMask.visibility = View.GONE
                }
                .start()
            setDitherEnabled(container.prefsManager.pixelDitherEnabled)
        }
    }

    private fun wakeFromDeepSleep() {
        deepSleepWakeUntilMs = System.currentTimeMillis() + DEEP_SLEEP_WAKE_MS
        evaluateNightMode(forceBrightness = true)
        deepSleepWakeJob?.cancel()
        deepSleepWakeJob = lifecycleScope.launch {
            delay(DEEP_SLEEP_WAKE_MS)
            evaluateNightMode(forceBrightness = true)
        }
    }

    private fun isNightActive(): Boolean {
        val prefs = container.prefsManager
        return (prefs.lightSensorEnabled && lightHysteresis.isLightNightActive) ||
            (prefs.scheduledNightEnabled && isScheduledNightActive)
    }

    private fun effectiveNightActive(): Boolean =
        container.screenControl.value.nightOverride ?: isNightActive()

    private fun currentEffectiveBrightness(): Float =
        if (currentAppliedBrightness in 0.01f..1.0f) {
            currentAppliedBrightness
        } else {
            container.prefsManager.dayBrightness
        }

    private fun applyWindowBrightness(brightness: Float) {
        val clamped = brightness.coerceIn(0.01f, container.prefsManager.maxBrightness)
        currentAppliedBrightness = clamped
        window.attributes = window.attributes.apply {
            screenBrightness = clamped
        }
    }

    private fun showHud(text: String) {
        brightnessHudHideJob?.cancel()
        binding.textBrightnessHud.animate().cancel()
        binding.textBrightnessHud.text = text
        if (binding.textBrightnessHud.visibility != View.VISIBLE) {
            binding.textBrightnessHud.alpha = 0f
            binding.textBrightnessHud.scaleX = 0.94f
            binding.textBrightnessHud.scaleY = 0.94f
            binding.textBrightnessHud.visibility = View.VISIBLE
            binding.textBrightnessHud.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(120L)
                .setInterpolator(DECELERATE)
                .start()
        } else {
            binding.textBrightnessHud.alpha = 1f
            binding.textBrightnessHud.scaleX = 1f
            binding.textBrightnessHud.scaleY = 1f
        }
    }

    private fun scheduleBrightnessHudHide(timeoutMs: Long = BRIGHTNESS_HUD_TIMEOUT_MS) {
        brightnessHudHideJob?.cancel()
        brightnessHudHideJob = lifecycleScope.launch {
            delay(timeoutMs)
            binding.textBrightnessHud.animate().cancel()
            binding.textBrightnessHud.animate()
                .alpha(0f)
                .scaleX(0.96f)
                .scaleY(0.96f)
                .setDuration(220L)
                .setInterpolator(FAST_OUT_SLOW_IN)
                .withEndAction {
                    binding.textBrightnessHud.visibility = View.GONE
                    binding.textBrightnessHud.alpha = 1f
                    binding.textBrightnessHud.scaleX = 1f
                    binding.textBrightnessHud.scaleY = 1f
                }
                .start()
        }
    }

    private fun updateBatteryWarning(intent: Intent?) {
        if (intent == null) return
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)

        val pct = if (level >= 0) (level * 100f / scale).roundToInt().coerceIn(0, 100) else null
        val pctText = pct?.let { "$it%" } ?: "--%"
        if (tempTenths >= BATTERY_WARN_TENTHS) {
            val tempC = tempTenths / 10.0
            binding.textPhoneBattery.text = String.format(Locale.US, "⚠ %s · %.1f°C", pctText, tempC)
            binding.textPhoneBattery.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
        } else {
            val prefix = if (plugged != 0) "⚡ " else "电量 "
            binding.textPhoneBattery.text = "$prefix$pctText"
            binding.textPhoneBattery.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
        }
    }

    private fun isInSystemGestureEdge(x: Float, y: Float): Boolean {
        val width = binding.root.width
        val height = binding.root.height
        if (width <= 0 || height <= 0) return false

        val density = resources.displayMetrics.density
        val insets = ViewCompat.getRootWindowInsets(binding.root)
            ?.getInsets(WindowInsetsCompat.Type.systemGestures())

        val topExclusion = maxOf(insets?.top ?: 0, (44f * density).toInt())
        val bottomExclusion = maxOf(insets?.bottom ?: 0, (48f * density).toInt())
        val leftExclusion = maxOf(insets?.left ?: 0, (32f * density).toInt())
        val rightExclusion = maxOf(insets?.right ?: 0, (32f * density).toInt())

        return y < topExclusion ||
            y > (height - bottomExclusion) ||
            x < leftExclusion ||
            x > (width - rightExclusion)
    }

    private fun isTouchInsideMediaButtons(rawX: Float, rawY: Float): Boolean {
        if (binding.cardMedia.visibility != View.VISIBLE) return false
        val buttons = listOf(binding.btnMediaPrev, binding.btnMediaPlayPause, binding.btnMediaNext)
        val loc = IntArray(2)
        for (btn in buttons) {
            if (!btn.isShown) continue
            btn.getLocationOnScreen(loc)
            if (rawX >= loc[0] && rawX <= loc[0] + btn.width &&
                rawY >= loc[1] && rawY <= loc[1] + btn.height
            ) {
                return true
            }
        }
        return false
    }

    private fun tintStatusDot(view: View, colorRes: Int) {
        if (view.tag == colorRes) return
        view.tag = colorRes
        ViewCompat.setBackgroundTintList(
            view,
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        )
    }

    /**
     * Dynamically adapts column weights, clock auto-size, and card typography when no
     * thermometer is bound, maximizing readability for clock, date, weather, and media.
     */
    private fun applyDashboardLayout() {
        val hasBoundSensor = !container.prefsManager.boundMac.isNullOrBlank()
        val hasNasCard = container.nasStatusMonitor.state.value.enabled
        val hasMediaCard = binding.cardMedia.isVisible
        val mode = DashboardLayoutPolicy.resolve(
            hasBoundSensor = hasBoundSensor,
            hasMediaCard = hasMediaCard,
            hasNasCard = hasNasCard
        )
        if (mode == lastAppliedLayoutMode) return
        lastAppliedLayoutMode = mode

        val spec = DashboardLayoutPolicy.specFor(mode)
        val density = resources.displayMetrics.density

        syncBottomCardsLayout()
        if (spec.showIndoorCard || binding.cardNas.isVisible) {
            syncNightMinimalAlpha(animated = false)
        }

        setLinearWeight(binding.leftColumn, spec.leftColumnWeight)
        setLinearWeight(binding.rightColumn, spec.rightColumnWeight)
        setLinearWeight(binding.cardWeather, spec.weatherCardWeight)
        if (spec.mediaCardWeight > 0f) {
            setLinearWeight(binding.cardMedia, spec.mediaCardWeight)
        }

        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            binding.textClock,
            spec.clockMinSp,
            spec.clockMaxSp,
            2,
            TypedValue.COMPLEX_UNIT_SP
        )
        binding.textClock.gravity = if (spec.clockCenteredVertically) {
            Gravity.CENTER_VERTICAL or Gravity.START
        } else {
            Gravity.BOTTOM or Gravity.START
        }

        binding.textDate.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.dateSp)
        binding.textHoliday.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.holidaySp)
        binding.textPhoneBattery.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.batterySp)
        (binding.dateRow.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.topMargin = (spec.dateRowTopMarginDp * density).roundToInt()
            binding.dateRow.layoutParams = lp
        }

        val weatherIconPx = (spec.weatherIconDp * density).roundToInt()
        binding.imageWeatherIcon.layoutParams = binding.imageWeatherIcon.layoutParams.apply {
            width = weatherIconPx
            height = weatherIconPx
        }
        binding.textWeatherTemp.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.weatherTempSp)
        binding.textWeatherDesc.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.weatherDescSp)
        binding.textWeatherLocation.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.weatherLocationSp)
        binding.textWeatherDetails.maxLines = if (spec.weatherDetailsMultiline) 3 else 1
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
            binding.textWeatherDetails,
            9,
            spec.weatherDetailsSp.roundToInt(),
            1,
            TypedValue.COMPLEX_UNIT_SP
        )
        binding.textMediaTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.mediaTitleSp)
        binding.textMediaArtist.setTextSize(TypedValue.COMPLEX_UNIT_SP, spec.mediaArtistSp)
        fitWeatherCard()
        fitMediaCard()

        lastWeatherState?.takeIf { it.hasData() }?.let { state ->
            binding.textWeatherDetails.text = DashboardLayoutPolicy.formatWeatherDetails(
                tempMinC = state.tempMinC,
                tempMaxC = state.tempMaxC,
                apparentTempC = state.apparentTemperatureC,
                humidityPercent = state.humidityPercent,
                multiline = spec.weatherDetailsMultiline
            )
        }

        binding.bentoContainer.requestLayout()
    }

    private fun setLinearWeight(view: View, weight: Float) {
        val lp = view.layoutParams as? LinearLayout.LayoutParams ?: return
        if (lp.weight != weight) {
            lp.weight = weight
            view.layoutParams = lp
        }
    }

    /**
     * Resolves installed music apps for idle shortcuts: prioritizes YouTube Music, Apple Music,
     * QQ Music, and NetEase Cloud Music, falling back to generic CATEGORY_APP_MUSIC apps.
     */
    private fun resolveMusicShortcuts(): List<MusicShortcut> {
        if (musicShortcutResolved) return cachedMusicShortcuts
        musicShortcutResolved = true
        val pm = packageManager

        val preferredIntents = LinkedHashMap<String, Intent>()
        for (pkg in MusicShortcutPolicy.PREFERRED_PACKAGES) {
            val launch = pm.getLaunchIntentForPackage(pkg)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (launch != null) {
                preferredIntents[pkg] = launch
            }
        }

        val categoryQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
        val categoryMatches = pm.queryIntentActivities(categoryQuery, 0)
        val categoryByPkg = LinkedHashMap<String, Intent>()
        for (info in categoryMatches) {
            val act = info.activityInfo ?: continue
            if (act.packageName == packageName || act.packageName in categoryByPkg) continue
            categoryByPkg[act.packageName] = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_APP_MUSIC)
                component = ComponentName(act.packageName, act.name)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        val selectedPackages = MusicShortcutPolicy.selectPackages(
            installedPreferred = preferredIntents.keys,
            fallbackCategoryPackages = categoryByPkg.keys,
            selfPackage = packageName
        )

        cachedMusicShortcuts = selectedPackages.mapNotNull { pkg ->
            val launchIntent = preferredIntents[pkg] ?: categoryByPkg[pkg] ?: return@mapNotNull null
            val appInfo = try {
                pm.getApplicationInfo(pkg, 0)
            } catch (_: Exception) {
                null
            } ?: return@mapNotNull null
            MusicShortcut(
                packageName = pkg,
                label = pm.getApplicationLabel(appInfo),
                icon = pm.getApplicationIcon(appInfo),
                launchIntent = launchIntent
            )
        }
        return cachedMusicShortcuts
    }

    private fun renderMusicShortcutGrid(shortcuts: List<MusicShortcut>) {
        val containerView = binding.mediaShortcutGrid
        containerView.removeAllViews()
        val density = resources.displayMetrics.density
        val isTwoByTwo = shortcuts.size >= 4
        val rows = if (isTwoByTwo) shortcuts.chunked(2) else listOf(shortcuts)
        val iconSizePx = ((if (isTwoByTwo) 38f else if (shortcuts.size == 3) 42f else 46f) * density).roundToInt()
        val labelSp = if (isTwoByTwo || shortcuts.size == 3) 12.5f else 14f
        val tilePadPx = (6f * density).roundToInt()
        val labelTopPx = ((if (isTwoByTwo) 5f else 8f) * density).roundToInt()

        val rippleAttr = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, rippleAttr, true)
        val primaryColor = ContextCompat.getColor(this, R.color.text_primary)
        val labelTypeface = GoogleSansHelper.medium(this)

        for (rowItems in rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
            for (shortcut in rowItems) {
                val tile = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    isClickable = true
                    isFocusable = true
                    setPadding(tilePadPx, tilePadPx, tilePadPx, tilePadPx)
                    if (rippleAttr.resourceId != 0) {
                        setBackgroundResource(rippleAttr.resourceId)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1f
                    )
                    setOnClickListener { v ->
                        animateMediaButtonTap(v)
                        openMusicShortcut(shortcut)
                    }
                }
                val iconView = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(iconSizePx, iconSizePx)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = shortcut.label
                    setImageDrawable(shortcut.icon)
                }
                val labelView = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = labelTopPx
                    }
                    gravity = Gravity.CENTER_HORIZONTAL
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(primaryColor)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, labelSp)
                    typeface = labelTypeface
                    includeFontPadding = false
                    text = shortcut.label
                }
                tile.addView(iconView)
                tile.addView(labelView)
                row.addView(tile)
            }
            containerView.addView(row)
        }
    }

    private fun openMusicShortcut(shortcut: MusicShortcut) {
        try {
            startActivity(shortcut.launchIntent)
        } catch (_: Exception) {
        }
    }

    private fun openSettings() {
        refreshRateLockJob?.cancel()
        setDisplayRefreshMode(highForTransition = true)
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    companion object {
        private const val OFFLINE_ALPHA = 0.38f
        private const val WATCHDOG_INTERVAL_MS = 10_000L
        private const val PIXEL_SHIFT_INTERVAL_MS = 120_000L
        private const val PIXEL_JITTER_INTERVAL_MS = 30_000L
        private const val TRANSITION_HIGH_REFRESH_HOLD_MS = 600L
        private const val DEEP_SLEEP_BRIGHTNESS = 0.01f
        private const val DEEP_SLEEP_WAKE_MS = 20_000L
        private const val WEATHER_REFRESH_MS = 30L * 60L * 1000L
        private const val WEATHER_RETRY_MS = 5L * 60L * 1000L
        private const val BRIGHTNESS_HUD_TIMEOUT_MS = 1_500L
        private const val UNBOUND_HINT_HUD_TIMEOUT_MS = 4_000L
        private const val BATTERY_WARN_TENTHS = 380
        private const val ALBUM_ART_CROSSFADE_MS = 250
        private val FAST_OUT_SLOW_IN = PathInterpolator(0.4f, 0f, 0.2f, 1f)
        private val DECELERATE = DecelerateInterpolator()
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        private val MEDIUM_FONT_VIEW_IDS = setOf(
            R.id.textClock,
            R.id.textIndoorTemp,
            R.id.textIndoorHumidity,
            R.id.textNasCpuValue,
            R.id.textNasTempValue,
            R.id.textNasRamValue,
            R.id.textWeatherTemp,
            R.id.textMediaShortcutLabel
        )

        private val PIXEL_SHIFT_GRID_DP = listOf(
            0f to 0f,
            10f to 0f,
            10f to 10f,
            0f to 10f,
            -10f to 10f,
            -10f to 0f,
            -10f to -10f,
            0f to -10f,
            10f to -10f
        )
    }
}
