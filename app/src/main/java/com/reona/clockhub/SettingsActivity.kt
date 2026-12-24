package com.reona.clockhub

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.reona.clockhub.ble.BluetoothAudioProfiles
import com.reona.clockhub.ble.BleAdvertiser
import com.reona.clockhub.databinding.ActivitySettingsBinding
import com.reona.clockhub.ui.GoogleSansHelper
import com.reona.clockhub.databinding.ItemBleDeviceBinding
import com.reona.clockhub.ha.ControlServer
import com.reona.clockhub.ha.HaClient
import com.reona.clockhub.ha.HaSyncManager
import com.reona.clockhub.ha.NasStatusParser
import com.reona.clockhub.media.DeskMediaListenerService
import com.reona.clockhub.model.DiscoveredBleDevice
import com.reona.clockhub.model.SensorState
import com.reona.clockhub.util.AppContainer
import com.reona.clockhub.util.AppUpdateManager
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Full-screen Material 3 dark settings page for BLE sensor binding,
 * light-sensor / scheduled OLED protection, Open-Meteo location, and permission self-check.
 */
class SettingsActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var container: AppContainer

    /** Pins a connection-test result above the live sync status for a few seconds. */
    private var haTestResult: String? = null
    private var nasTestResult: String? = null

    private val blePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionRows()
        if (container.bleSensorManager.hasBleScanPermission() &&
            container.bleSensorManager.isBluetoothEnabled()
        ) {
            container.bleSensorManager.startDiscoveryScan()
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        refreshPermissionRows()
        if (container.locationProvider.hasLocationPermission() &&
            container.locationProvider.isLocationEnabled()
        ) {
            refreshLocationAndWeather()
        }
    }

    private var pendingInstallApk: File? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateBatteryHealthRow(intent)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        GoogleSansHelper.applyToHierarchy(
            binding.root,
            skipViewIds = setOf(R.id.textHaEndpoint)
        )

        container = AppContainer.get(this)

        binding.btnBack.setOnClickListener { finish() }

        setupSensorSection()
        setupNightModeSection()
        setupOledAdvancedSection()
        setupWeatherLocationSection()
        setupHomeAssistantSection()
        setupPermissionRows()
        setupUpdateSection()
        observeBleFlows()
        observeHaFlows()
    }

    override fun onResume() {
        super.onResume()
        refreshBoundSensorHeader(container.bleSensorManager.sensorState.value)
        refreshLocationSummary()
        refreshPermissionRows()
        refreshSystemBrightnessStatus()
        refreshHaStatus()
        refreshHaControlSummary()
        refreshAudioReleaseRow()

        // The monitor samples around the clock, so paint the last known value immediately: a
        // steady light source may not produce another event for a long while.
        val lightMonitor = container.ambientLightMonitor
        if (!lightMonitor.attach(this)) {
            binding.textCurrentLux.text = "当前设备无光线传感器，建议使用定时夜间模式"
        } else {
            lightMonitor.state.value.rawLux?.let { lux ->
                binding.textCurrentLux.text = String.format(Locale.US, "当前光感：%.1f lux", lux)
            }
        }

        val batteryIntent = registerReceiver(
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        )
        updateBatteryHealthRow(batteryIntent)

        val pendingApk = pendingInstallApk
        if (pendingApk != null && pendingApk.isFile && container.appUpdateManager.canInstallPackages()) {
            pendingInstallApk = null
            launchApkInstaller(pendingApk)
        }
    }

    override fun onPause() {
        container.bleSensorManager.stopDiscoveryScan()
        container.ambientLightMonitor.detach(this)
        try {
            unregisterReceiver(batteryReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onPause()
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_LIGHT) {
            val lux = event.values.firstOrNull() ?: return
            binding.textCurrentLux.text = String.format(Locale.US, "当前光感：%.1f lux", lux)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun setupSensorSection() {
        binding.btnUnbindSensor.setOnClickListener {
            container.prefsManager.clearBoundSensor()
            container.bleSensorManager.updateBoundMacPreview(null, null)
            binding.etCustomSensorName.setText("")
            refreshBoundSensorHeader(SensorState())
            Toast.makeText(this, "已解除温湿度计绑定", Toast.LENGTH_SHORT).show()
        }

        binding.etCustomSensorName.setText(container.prefsManager.customSensorName.orEmpty())
        binding.btnSaveSensorName.setOnClickListener {
            val customName = binding.etCustomSensorName.text?.toString()?.trim().orEmpty()
            container.prefsManager.customSensorName = customName
            refreshBoundSensorHeader(container.bleSensorManager.sensorState.value)
            val msg = if (customName.isBlank()) "已恢复默认设备名" else "已保存名称：$customName"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        binding.btnScanBle.setOnClickListener {
            val ble = container.bleSensorManager
            if (ble.isDiscoveryScanning.value) {
                ble.stopDiscoveryScan()
                return@setOnClickListener
            }
            if (!ble.hasBleScanPermission()) {
                requestBlePermissions()
                return@setOnClickListener
            }
            if (!ble.isBluetoothEnabled()) {
                Toast.makeText(this, "请先打开系统蓝牙", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                return@setOnClickListener
            }
            ble.startDiscoveryScan()
        }

        binding.btnToggleManualMac.setOnClickListener {
            val visible = binding.manualMacGroup.visibility == View.VISIBLE
            binding.manualMacGroup.visibility = if (visible) View.GONE else View.VISIBLE
            if (!visible) {
                binding.etManualMac.setText(container.prefsManager.boundMac.orEmpty())
            }
        }

        binding.btnBindManualMac.setOnClickListener {
            val rawMac = binding.etManualMac.text?.toString()?.trim()?.uppercase(Locale.US).orEmpty()
            if (!BluetoothAdapter.checkBluetoothAddress(rawMac)) {
                Toast.makeText(this, "MAC 地址格式无效，示例 AA:BB:CC:DD:EE:FF", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            bindSensor(rawMac, null)
            binding.manualMacGroup.visibility = View.GONE
        }
    }

    private fun bindSensor(mac: String, name: String?) {
        container.bleSensorManager.stopDiscoveryScan()
        val previousMac = container.prefsManager.boundMac
        if (previousMac != null && !previousMac.equals(mac, ignoreCase = true)) {
            container.prefsManager.customSensorName = null
            binding.etCustomSensorName.setText("")
        }
        container.prefsManager.boundMac = mac
        container.prefsManager.boundDeviceName = name
        container.bleSensorManager.updateBoundMacPreview(mac, name)
        refreshBoundSensorHeader(container.bleSensorManager.sensorState.value)
        Toast.makeText(this, "已绑定 $mac", Toast.LENGTH_SHORT).show()
    }

    private fun observeBleFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    container.bleSensorManager.isDiscoveryScanning.collect { scanning ->
                        binding.progressBleScan.visibility = if (scanning) View.VISIBLE else View.GONE
                        binding.btnScanBle.setText(
                            if (scanning) R.string.btn_stop_scan else R.string.btn_scan_ble
                        )
                        updateScanEmptyHint(
                            scanning,
                            container.bleSensorManager.discoveredDevices.value
                        )
                    }
                }

                launch {
                    container.bleSensorManager.discoveredDevices.collect { list ->
                        renderDiscoveredDevices(list)
                        updateScanEmptyHint(
                            container.bleSensorManager.isDiscoveryScanning.value,
                            list
                        )
                    }
                }

                launch {
                    container.bleSensorManager.sensorState.collect { state ->
                        refreshBoundSensorHeader(state)
                    }
                }
            }
        }
    }

    private fun updateScanEmptyHint(scanning: Boolean, list: List<DiscoveredBleDevice>) {
        if (list.isNotEmpty()) {
            binding.textScanEmpty.visibility = View.GONE
            return
        }
        if (scanning) {
            binding.textScanEmpty.text = "正在扫描附近 0xFCD2 明文 BTHome v2 设备（约 15 秒）…"
            binding.textScanEmpty.visibility = View.VISIBLE
        } else {
            binding.textScanEmpty.visibility = View.GONE
        }
    }

    private fun renderDiscoveredDevices(devices: List<DiscoveredBleDevice>) {
        binding.bleDevicesContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (device in devices) {
            val item = ItemBleDeviceBinding.inflate(inflater, binding.bleDevicesContainer, false)
            val title = if (!device.name.isNullOrBlank()) {
                "${device.name} (${device.macAddress})"
            } else {
                "BTHome 设备 (${device.macAddress})"
            }
            item.textDeviceName.text = title
            item.textDeviceRssi.text = "${device.rssi} dBm"

            val previewParts = mutableListOf<String>()
            device.temperatureC?.let { previewParts += String.format(Locale.US, "%.2f°C", it) }
            device.humidityPercent?.let { previewParts += String.format(Locale.US, "%.1f%%", it) }
            device.batteryPercent?.let { previewParts += "电量 $it%" }
            item.textDevicePreview.text = if (previewParts.isEmpty()) {
                "已收到 BTHome v2 广播"
            } else {
                previewParts.joinToString(" · ")
            }

            item.root.setOnClickListener {
                bindSensor(device.macAddress, device.name)
            }
            binding.bleDevicesContainer.addView(item.root)
        }
    }

    private fun refreshBoundSensorHeader(state: SensorState) {
        val mac = container.prefsManager.boundMac
        if (mac.isNullOrBlank()) {
            binding.textBoundSensorStatus.text = "尚未绑定温湿度计"
            binding.textBoundSensorReading.text = "点击下方按钮扫描附近 BTHome v2 设备或手动输入 MAC"
            binding.btnUnbindSensor.visibility = View.GONE
            binding.customSensorNameGroup.visibility = View.GONE
            tintStatusDot(binding.dotBoundSensor, R.color.status_offline)
            return
        }

        binding.btnUnbindSensor.visibility = View.VISIBLE
        binding.customSensorNameGroup.visibility = View.VISIBLE
        val online = state.isOnline()
        val statusLabel = when {
            online -> "在线"
            state.lastPacketTimeMs > 0L -> "已离线"
            else -> "待连接"
        }
        val displayName = container.prefsManager.getSensorDisplayName()
        val namePrefix = displayName?.let { "$it · " } ?: ""
        binding.textBoundSensorStatus.text = "已绑定：$namePrefix$mac ($statusLabel)"
        tintStatusDot(
            binding.dotBoundSensor,
            if (online) R.color.status_online else R.color.status_offline
        )

        val parts = mutableListOf<String>()
        state.temperatureC?.let { parts += String.format(Locale.US, "%.2f°C", it) }
        state.humidityPercent?.let { parts += String.format(Locale.US, "%.1f%%", it) }
        state.batteryPercent?.let { parts += "电量 $it%" }
        state.rssi?.let { parts += "RSSI $it dBm" }
        binding.textBoundSensorReading.text = if (parts.isEmpty()) {
            "返回桌面后将自动开始监听广播"
        } else {
            "最近读数：${parts.joinToString(" · ")}"
        }
    }

    private fun setupNightModeSection() {
        val prefs = container.prefsManager

        binding.switchLightSensor.isChecked = prefs.lightSensorEnabled
        binding.switchLightSensor.setOnCheckedChangeListener { _, isChecked ->
            prefs.lightSensorEnabled = isChecked
        }

        binding.switchSystemBrightness.isChecked = prefs.systemBrightnessEnabled
        binding.switchSystemBrightness.setOnCheckedChangeListener { _, isChecked ->
            prefs.systemBrightnessEnabled = isChecked
            refreshSystemBrightnessStatus()
        }
        binding.textSystemBrightnessStatus.setOnClickListener {
            startActivity(Intent(Settings.ACTION_DISPLAY_SETTINGS))
        }
        refreshSystemBrightnessStatus()

        binding.sliderLightThreshold.value = prefs.lightThresholdLux
        binding.textLightThresholdLabel.text = "暗光触发阈值：${prefs.lightThresholdLux.roundToInt()} lux"
        binding.sliderLightThreshold.addOnChangeListener { _, value, fromUser ->
            if (fromUser) prefs.lightThresholdLux = value
            binding.textLightThresholdLabel.text = "暗光触发阈值：${value.roundToInt()} lux"
        }

        val nightBrightPct = (prefs.nightBrightness * 100f).roundToInt().coerceIn(1, 30)
        binding.sliderNightBrightness.value = nightBrightPct.toFloat()
        binding.textNightBrightnessLabel.text = "夜间窗口亮度：$nightBrightPct%"
        binding.sliderNightBrightness.addOnChangeListener { _, value, fromUser ->
            val pct = value.roundToInt()
            if (fromUser) prefs.nightBrightness = pct / 100f
            binding.textNightBrightnessLabel.text = "夜间窗口亮度：$pct%"
        }

        val nightAlphaPct = (prefs.nightAlpha * 100f).roundToInt().coerceIn(20, 90)
        // Step size is 2 on slider (20..90)
        val snappedAlpha = ((nightAlphaPct / 2) * 2).coerceIn(20, 90)
        binding.sliderNightAlpha.value = snappedAlpha.toFloat()
        binding.textNightAlphaLabel.text = "夜间内容透明度：$snappedAlpha%"
        binding.sliderNightAlpha.addOnChangeListener { _, value, fromUser ->
            val pct = value.roundToInt()
            if (fromUser) prefs.nightAlpha = pct / 100f
            binding.textNightAlphaLabel.text = "夜间内容透明度：$pct%"
        }

        binding.switchScheduledNight.isChecked = prefs.scheduledNightEnabled
        binding.switchScheduledNight.setOnCheckedChangeListener { _, isChecked ->
            prefs.scheduledNightEnabled = isChecked
        }

        binding.switchPixelShift.isChecked = prefs.pixelShiftEnabled
        binding.switchPixelShift.setOnCheckedChangeListener { _, isChecked ->
            prefs.pixelShiftEnabled = isChecked
        }

        binding.switchSwipeBrightness.isChecked = prefs.swipeBrightnessEnabled
        binding.switchSwipeBrightness.setOnCheckedChangeListener { _, isChecked ->
            prefs.swipeBrightnessEnabled = isChecked
        }

        binding.switchSwipeVolume.isChecked = prefs.swipeVolumeEnabled
        binding.switchSwipeVolume.setOnCheckedChangeListener { _, isChecked ->
            prefs.swipeVolumeEnabled = isChecked
        }
    }

    private fun setupOledAdvancedSection() {
        val prefs = container.prefsManager

        val ditherSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        binding.switchPixelDither.isEnabled = ditherSupported
        binding.switchPixelDither.isChecked = ditherSupported && prefs.pixelDitherEnabled
        if (!ditherSupported) {
            binding.textPixelDitherDesc.text = "当前系统低于 Android 13，不支持运行时着色器，此项不可用"
        }

        val ditherLevel = prefs.pixelDitherLevel
        binding.sliderPixelDitherCell.value = ditherLevel.toFloat()
        binding.textPixelDitherCellLabel.text = ditherStrengthLabel(ditherLevel)

        val ditherInterval = prefs.pixelDitherIntervalSec
        binding.sliderPixelDitherInterval.value = ditherInterval.toFloat()
        binding.textPixelDitherIntervalLabel.text = ditherIntervalLabel(ditherInterval)

        binding.sliderPixelDitherCell.isEnabled =
            ditherSupported && binding.switchPixelDither.isChecked
        binding.sliderPixelDitherInterval.isEnabled =
            ditherSupported && binding.switchPixelDither.isChecked

        binding.switchPixelDither.setOnCheckedChangeListener { _, isChecked ->
            prefs.pixelDitherEnabled = isChecked
            binding.sliderPixelDitherCell.isEnabled = ditherSupported && isChecked
            binding.sliderPixelDitherInterval.isEnabled = ditherSupported && isChecked
        }

        binding.sliderPixelDitherCell.addOnChangeListener { _, value, fromUser ->
            val level = value.roundToInt()
            if (fromUser) prefs.pixelDitherLevel = level
            binding.textPixelDitherCellLabel.text = ditherStrengthLabel(level)
        }

        binding.sliderPixelDitherInterval.addOnChangeListener { _, value, fromUser ->
            val sec = value.roundToInt()
            if (fromUser) prefs.pixelDitherIntervalSec = sec
            binding.textPixelDitherIntervalLabel.text = ditherIntervalLabel(sec)
        }

        binding.switchNightMinimal.isChecked = prefs.nightMinimalEnabled
        binding.switchNightMinimal.setOnCheckedChangeListener { _, isChecked ->
            prefs.nightMinimalEnabled = isChecked
        }

        val snappedMax = (((prefs.maxBrightness * 100f).roundToInt() / 5) * 5).coerceIn(30, 100)
        binding.sliderMaxBrightness.value = snappedMax.toFloat()
        binding.textMaxBrightnessLabel.text = "亮度上限：$snappedMax%"
        binding.sliderMaxBrightness.addOnChangeListener { _, value, fromUser ->
            val pct = value.roundToInt()
            if (fromUser) prefs.maxBrightness = pct / 100f
            binding.textMaxBrightnessLabel.text = "亮度上限：$pct%"
        }

        binding.switchDeepSleep.isChecked = prefs.deepSleepEnabled
        binding.switchDeepSleep.setOnCheckedChangeListener { _, isChecked ->
            prefs.deepSleepEnabled = isChecked
            refreshDeepSleepRangeLabel()
        }

        binding.sliderSleepStart.value = prefs.deepSleepStartHour.toFloat()
        binding.sliderSleepEnd.value = prefs.deepSleepEndHour.toFloat()
        refreshDeepSleepRangeLabel()
        binding.sliderSleepStart.addOnChangeListener { _, value, fromUser ->
            if (fromUser) prefs.deepSleepStartHour = value.roundToInt()
            refreshDeepSleepRangeLabel()
        }
        binding.sliderSleepEnd.addOnChangeListener { _, value, fromUser ->
            if (fromUser) prefs.deepSleepEndHour = value.roundToInt()
            refreshDeepSleepRangeLabel()
        }
    }

    private fun ditherStrengthLabel(level: Int): String = when (level) {
        1 -> "抖动强度：2×1 竖条纹 · 亮度 1/2 · 单像素老化 1/2"
        2 -> "抖动强度：3×1 竖条纹 · 亮度 1/3 · 单像素老化 1/3"
        3 -> "抖动强度：2×2 · 亮度 1/4 · 单像素老化 1/4"
        4 -> "抖动强度：3×2 · 亮度 1/6 · 单像素老化 1/6"
        5 -> "抖动强度：3×3 · 亮度 1/9 · 单像素老化 1/9"
        6 -> "抖动强度：4×3 · 亮度 1/12 · 单像素老化 1/12"
        else -> "抖动强度：4×4 · 亮度 1/16 · 单像素老化 1/16"
    }

    private fun refreshSystemBrightnessStatus() {
        val autoOn = try {
            Settings.System.getInt(
                contentResolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE
            ) == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
        } catch (_: Settings.SettingNotFoundException) {
            false
        }
        binding.textSystemBrightnessStatus.text = if (autoOn) {
            "系统自动亮度：已开启（点击打开系统显示设置）"
        } else {
            "系统自动亮度：未开启，需在系统设置中打开「自动调节亮度」（点击前往）"
        }
    }
    private fun ditherIntervalLabel(sec: Int): String =
        if (sec >= 60 && sec % 60 == 0) "轮换周期：${sec / 60} 分钟" else "轮换周期：$sec 秒"

    private fun refreshDeepSleepRangeLabel() {
        val prefs = container.prefsManager
        val start = prefs.deepSleepStartHour
        val end = prefs.deepSleepEndHour
        binding.textDeepSleepRangeLabel.text = if (start == end) {
            "休眠时段：起止相同，深度休眠不会生效（开始 / 结束）"
        } else {
            String.format(
                Locale.US,
                "休眠时段：%02d:00 – %02d:00（开始 / 结束）",
                start,
                end
            )
        }
    }

    private fun setupWeatherLocationSection() {
        val prefs = container.prefsManager

        binding.switchAutoLocation.isChecked = prefs.autoLocationEnabled
        binding.manualLocationGroup.visibility =
            if (prefs.autoLocationEnabled) View.GONE else View.VISIBLE

        prefs.getManualLocation()?.let { (lat, lon) ->
            binding.etManualLat.setText(String.format(Locale.US, "%.4f", lat))
            binding.etManualLon.setText(String.format(Locale.US, "%.4f", lon))
        }

        binding.switchAutoLocation.setOnCheckedChangeListener { _, isChecked ->
            prefs.autoLocationEnabled = isChecked
            binding.manualLocationGroup.visibility = if (isChecked) View.GONE else View.VISIBLE
            refreshLocationSummary()
        }

        binding.btnRefreshLocation.setOnClickListener {
            if (!container.locationProvider.hasLocationPermission()) {
                requestLocationPermissions()
                return@setOnClickListener
            }
            if (!container.locationProvider.isLocationEnabled()) {
                Toast.makeText(this, "请先开启系统位置信息", Toast.LENGTH_SHORT).show()
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                return@setOnClickListener
            }
            refreshLocationAndWeather()
        }

        binding.btnSaveManualLocation.setOnClickListener {
            val lat = binding.etManualLat.text?.toString()?.trim()?.toDoubleOrNull()
            val lon = binding.etManualLon.text?.toString()?.trim()?.toDoubleOrNull()
            if (lat == null || lon == null || lat !in -90.0..90.0 || lon !in -180.0..180.0) {
                Toast.makeText(this, "请输入有效的纬度 (-90~90) 与经度 (-180~180)", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.saveManualLocation(lat, lon)
            refreshLocationSummary()
            lifecycleScope.launch {
                val details = container.locationProvider.resolveLocationDetails(lat, lon)
                val res = container.weatherRepository.fetchWeather(lat, lon, details.displayName)
                container.holidayRepository.getTodayHoliday(details.countryCode)
                refreshLocationSummary()
                val msg = if (res.isSuccess) "手动坐标天气已更新" else "坐标已保存，天气拉取失败"
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun refreshLocationAndWeather() {
        binding.btnRefreshLocation.isEnabled = false
        binding.textLocationStatus.text = "正在获取系统定位与天气…"
        lifecycleScope.launch {
            val coords = container.locationProvider.getLocation(forceRefresh = true)
            if (coords == null) {
                binding.btnRefreshLocation.isEnabled = true
                refreshLocationSummary()
                Toast.makeText(this@SettingsActivity, "定位超时，请检查位置开关或改用手动坐标", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val details = container.locationProvider.resolveLocationDetails(coords.first, coords.second)
            val res = container.weatherRepository.fetchWeather(coords.first, coords.second, details.displayName)
            container.holidayRepository.getTodayHoliday(details.countryCode)
            binding.btnRefreshLocation.isEnabled = true
            refreshLocationSummary()
            Toast.makeText(
                this@SettingsActivity,
                if (res.isSuccess) "定位并刷新天气成功" else "定位成功，天气拉取失败",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun refreshLocationSummary() {
        val prefs = container.prefsManager
        val coords = prefs.getEffectiveCoordinates()
        binding.textLocationStatus.text = if (coords == null) {
            if (prefs.autoLocationEnabled) "尚未缓存定位坐标" else "尚未保存手动坐标"
        } else {
            val coordText = String.format(Locale.US, "%.4f, %.4f", coords.first, coords.second)
            val locName = prefs.getCachedLocationNameFor(coords.first, coords.second)
            val prefix = if (!locName.isNullOrBlank()) "$locName ($coordText)" else coordText
            if (prefs.autoLocationEnabled && prefs.locationUpdatedAtMs > 0L) {
                val timeStr = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                    .format(Date(prefs.locationUpdatedAtMs))
                "当前位置：$prefix · 定位时间 $timeStr"
            } else {
                "当前位置：$prefix"
            }
        }
    }

    private fun setupHomeAssistantSection() {
        val prefs = container.prefsManager
        binding.switchHaEnabled.isChecked = prefs.haEnabled
        binding.etHaBaseUrl.setText(prefs.haBaseUrl.orEmpty())
        binding.switchHaControl.isChecked = prefs.haControlEnabled
        binding.switchNasMonitor.isChecked = prefs.nasMonitorEnabled
        binding.etNasCustomName.setText(prefs.nasCustomName)
        binding.etNasCpuUse.setText(prefs.nasCpuUseEntity)
        binding.etNasCpuTemp.setText(prefs.nasCpuTempEntity)
        binding.etNasRamUse.setText(prefs.nasRamUseEntity)
        lifecycleScope.launch {
            val savedToken = withContext(Dispatchers.IO) { prefs.haToken.orEmpty() }
            if (binding.etHaToken.text.isNullOrEmpty() && savedToken.isNotEmpty()) {
                binding.etHaToken.setText(savedToken)
            }
        }

        binding.switchHaEnabled.setOnCheckedChangeListener { _, checked ->
            prefs.haEnabled = checked
            container.applyHaConfiguration()
            refreshHaStatus()
        }

        binding.switchNasMonitor.setOnCheckedChangeListener { _, checked ->
            prefs.nasMonitorEnabled = checked
            saveNasEntityInputs()
            container.applyHaConfiguration()
            refreshNasMonitorStatus()
        }

        binding.switchHaControl.setOnCheckedChangeListener { _, checked ->
            prefs.haControlEnabled = checked
            container.applyHaConfiguration()
            refreshHaControlSummary()
        }

        binding.btnHaSaveTest.setOnClickListener { saveAndTestHaConnection() }
        binding.btnNasSaveTest.setOnClickListener { saveAndTestNasMonitor() }

        binding.btnHaRegenToken.setOnClickListener {
            prefs.regenerateHaControlToken()
            refreshHaControlSummary()
            Toast.makeText(this, "已生成新的配对令牌，请同步更新 HA 配置", Toast.LENGTH_LONG).show()
        }

        refreshHaStatus()
        refreshNasMonitorStatus()
        refreshHaControlSummary()
    }

    /**
     * Mirrors `bluetooth_disabled_profiles` as a switch. The state lives in the system setting, not
     * in app preferences, so HA and this switch always see the same value — and the speaker can be
     * taken back from the phone even when HA is offline.
     */
    private fun refreshAudioReleaseRow() {
        val mask = BluetoothAudioProfiles.currentMask(this)
        val granted = BluetoothAudioProfiles.isPermissionGranted(this)
        val visible = granted || mask != 0
        binding.audioReleaseSection.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        binding.switchAudioRelease.setOnCheckedChangeListener(null)
        binding.switchAudioRelease.isChecked = mask != 0
        binding.switchAudioRelease.setOnCheckedChangeListener { _, checked ->
            applyAudioRelease(checked)
        }

        binding.textAudioReleaseStatus.text = when {
            mask != 0 -> "已禁用（profile_mask = $mask）· 蓝牙音频链路已断开"
            !granted -> "需要授权一次：adb shell pm grant $packageName " +
                "${BluetoothAudioProfiles.PERMISSION}（HyperOS / MIUI 需加 su -c）"
            else -> "未禁用 · 蓝牙音频正常"
        }
    }

    private fun applyAudioRelease(released: Boolean) {
        binding.switchAudioRelease.isEnabled = false
        binding.textAudioReleaseStatus.text = if (released) "正在禁用…" else "正在恢复…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                BluetoothAudioProfiles.setReleased(applicationContext, released)
            }
            binding.switchAudioRelease.isEnabled = true
            if (result.ok) {
                Toast.makeText(
                    this@SettingsActivity,
                    if (released) "已禁用蓝牙音频，设备可被其他主机连接" else "已恢复蓝牙音频，设备会重新连回手机",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(
                    this@SettingsActivity,
                    "操作失败：${result.detail ?: result.error ?: "未知错误"}",
                    Toast.LENGTH_LONG
                ).show()
            }
            refreshAudioReleaseRow()
        }
    }

    private fun saveAndTestHaConnection() {
        val url = HaClient.normalizeBaseUrl(binding.etHaBaseUrl.text?.toString())
        val token = binding.etHaToken.text?.toString()?.trim().orEmpty()
        if (url == null || token.isEmpty()) {
            showHaTestResult("请填写 HA 地址与长期访问令牌")
            return
        }

        val prefs = container.prefsManager
        prefs.haBaseUrl = url
        binding.etHaBaseUrl.setText(url)
        binding.textHaSyncStatus.text = "正在测试连接…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                prefs.haToken = token
                HaClient.create(url, token)?.ping()
            }
            container.applyHaConfiguration()
            val message = if (result?.ok == true) {
                "连接成功 · ${result.message.takeIf { it.isNotBlank() } ?: "API running"}"
            } else {
                "连接失败：${result?.message ?: "地址或令牌不完整"}"
            }
            showHaTestResult(message)
        }
    }

    private fun saveNasEntityInputs(): NasStatusParser.EntityConfig {
        val prefs = container.prefsManager
        val customName = binding.etNasCustomName.text?.toString()?.trim().orEmpty()
        val cpuUse = binding.etNasCpuUse.text?.toString()?.trim().orEmpty()
        val cpuTemp = binding.etNasCpuTemp.text?.toString()?.trim().orEmpty()
        val ramUse = binding.etNasRamUse.text?.toString()?.trim().orEmpty()
        prefs.nasCustomName = customName
        prefs.nasCpuUseEntity = cpuUse
        prefs.nasCpuTempEntity = cpuTemp
        prefs.nasRamUseEntity = ramUse
        return NasStatusParser.EntityConfig(cpuUse, cpuTemp, ramUse)
    }

    private fun saveAndTestNasMonitor() {
        val config = saveNasEntityInputs()
        val template = NasStatusParser.buildTemplate(config)
        if (template == null) {
            container.applyHaConfiguration()
            showNasTestResult("请至少填写一个格式正确的实体 ID（如 sensor.xxx）")
            return
        }

        val prefs = container.prefsManager
        val url = HaClient.normalizeBaseUrl(binding.etHaBaseUrl.text?.toString()) ?: prefs.haBaseUrl
        val inputToken = binding.etHaToken.text?.toString()?.trim().orEmpty()
        binding.textNasMonitorStatus.text = "正在测试拉取 NAS 状态…"

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val token = inputToken.ifEmpty { prefs.haToken.orEmpty() }
                if (url != null) {
                    prefs.haBaseUrl = url
                }
                if (inputToken.isNotEmpty()) {
                    prefs.haToken = inputToken
                }
                val client = HaClient.create(url, token) ?: return@withContext null
                client.renderTemplate(template)
            }
            container.applyHaConfiguration()
            val message = when {
                result == null -> "请先在上方填写 HA 地址与长期访问令牌"
                !result.ok -> "拉取失败：${result.message}"
                else -> {
                    val parsed = NasStatusParser.parseResponse(result.message, enabled = true)
                    val compact = parsed?.formatCompact()
                    if (compact != null) {
                        val suffix = if (prefs.nasMonitorEnabled) "" else "（当前开关未开启）"
                        "拉取成功 · $compact$suffix"
                    } else {
                        "已连通，但实体暂无有效数值（请检查实体 ID 是否存在）"
                    }
                }
            }
            showNasTestResult(message)
        }
    }

    private fun showNasTestResult(message: String) {
        nasTestResult = message
        binding.textNasMonitorStatus.text = message
        lifecycleScope.launch {
            delay(HA_TEST_PIN_MS)
            if (nasTestResult == message) {
                nasTestResult = null
                refreshNasMonitorStatus()
            }
        }
    }

    private fun refreshNasMonitorStatus() {
        val pinned = nasTestResult
        if (pinned != null) {
            binding.textNasMonitorStatus.text = pinned
            return
        }
        val prefs = container.prefsManager
        val state = container.nasStatusMonitor.state.value
        binding.textNasMonitorStatus.text = when {
            !prefs.nasMonitorEnabled -> "未开启：主界面不显示 NAS 状态"
            state.lastError != null -> "拉取异常：${state.lastError}"
            state.hasAnyMetric() && state.updatedAtMs > 0L ->
                "拉取正常 · ${state.formatCompact()}（${formatClock(state.updatedAtMs)}）"
            else -> "已开启，等待首次拉取…"
        }
    }

    private fun showHaTestResult(message: String) {
        haTestResult = message
        binding.textHaSyncStatus.text = message
        lifecycleScope.launch {
            delay(HA_TEST_PIN_MS)
            if (haTestResult == message) {
                haTestResult = null
                refreshHaStatus()
            }
        }
    }

    private fun refreshHaStatus() {
        binding.textHaEntities.text = buildString {
            append(getString(R.string.ha_entities_label)).append("（推送，无需轮询）").append('\n')
            append("温湿度计  ").append(HaSyncManager.ENTITY_TEMPERATURE).append('\n')
            append("          ").append(HaSyncManager.ENTITY_HUMIDITY).append('\n')
            append("          ").append(HaSyncManager.ENTITY_BATTERY).append('\n')
            append("          ").append(HaSyncManager.ENTITY_RSSI).append('\n')
            append("本机      ").append(HaSyncManager.ENTITY_ILLUMINANCE).append('\n')
            append("          ").append(HaSyncManager.ENTITY_MEDIA).append('\n')
            append("          ").append(HaSyncManager.ENTITY_MEDIA_PLAYING).append('\n')
            append("          ").append(HaSyncManager.ENTITY_VOLUME).append('\n')
            append("          ").append(HaSyncManager.ENTITY_AUDIO_RELEASED).append('\n')
            append("          ").append(HaSyncManager.ENTITY_IP)
        }

        val pinned = haTestResult
        if (pinned != null) {
            binding.textHaSyncStatus.text = pinned
            return
        }

        val prefs = container.prefsManager
        val status = container.haSyncManager.status.value
        binding.textHaSyncStatus.text = when {
            !prefs.haEnabled -> "未启用：读数只在本机显示"
            !status.configured -> status.lastError ?: "已启用，等待填写地址与令牌"
            status.lastError != null ->
                "上报异常（连续 ${status.consecutiveFailures} 次）：${status.lastError}"
            status.lastSuccessMs > 0L -> "上报正常 · 最近 ${formatClock(status.lastSuccessMs)}"
            else -> "已启用，等待传感器首个读数…"
        }
    }

    private fun refreshHaControlSummary() {
        val prefs = container.prefsManager
        val status = container.controlServer.status.value
        val ip = ControlServer.localIpv4Address(this) ?: "<手机IP>"
        val base = "http://$ip:${prefs.haControlPort}"
        val token = prefs.haControlToken

        binding.textHaEndpoint.text = buildString {
            append(getString(R.string.ha_endpoint_label)).append('\n')
            append("GET  ").append(base).append("/api/clockhub/status").append('\n')
            append("POST ").append(base).append("/api/clockhub/media/playpause").append('\n')
            append("POST ").append(base).append("/api/clockhub/media/next").append('\n')
            append("POST ").append(base).append("/api/clockhub/media/previous").append('\n')
            append("POST ").append(base).append("/api/clockhub/ble/advertise").append('\n')
            append("X-ClockHub-Token: ").append(token).append('\n')
            append("HA 模板  {{ state_attr('").append(HaSyncManager.ENTITY_IP)
                .append("', 'base_url') }}")
        }

        binding.textHaControlStatus.text = when {
            !prefs.haControlEnabled -> "未开启：HA 无法主动访问本机"
            status.running && status.port == prefs.haControlPort -> buildString {
                append("监听中 · 端口 ").append(status.port)
                if (status.lastAction != null) {
                    append(" · 最近 ").append(status.lastAction)
                        .append(' ').append(formatClock(status.lastActionAtMs))
                }
            }
            else -> "监听失败：${status.lastError ?: "正在启动…"}"
        }
    }

    private fun formatClock(epochMs: Long): String =
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(epochMs))

    private fun observeHaFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { container.haSyncManager.status.collect { refreshHaStatus() } }
                launch { container.nasStatusMonitor.state.collect { refreshNasMonitorStatus() } }
                launch { container.controlServer.status.collect { refreshHaControlSummary() } }
            }
        }
    }

    private fun setupPermissionRows() {
        binding.rowPermBluetooth.setOnClickListener {
            if (!container.bleSensorManager.hasBleScanPermission() ||
                !container.bleSensorManager.hasBleConnectPermission() ||
                !BleAdvertiser.hasAdvertisePermission(this)
            ) {
                requestBlePermissions()
            } else {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            }
        }

        binding.rowPermLocation.setOnClickListener {
            if (!container.locationProvider.hasLocationPermission()) {
                requestLocationPermissions()
            } else {
                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            }
        }

        binding.rowPermNotification.setOnClickListener {
            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                )
            }
        }
    }

    private fun refreshPermissionRows() {
        val ble = container.bleSensorManager
        val blePermOk = ble.hasBleScanPermission() && ble.hasBleConnectPermission()
        val advertiseOk = BleAdvertiser.hasAdvertisePermission(this)
        val btOn = ble.isBluetoothEnabled()
        val bleReady = blePermOk && advertiseOk && btOn
        tintStatusDot(binding.dotPermBluetooth, if (bleReady) R.color.status_online else R.color.status_warn)
        binding.textPermBluetoothStatus.text = when {
            !blePermOk -> "缺少蓝牙扫描/连接权限（点击授权）"
            !advertiseOk -> "缺少蓝牙广播权限，BLE 广播不可用（点击授权）"
            !btOn -> "蓝牙总开关未开启（点击打开）"
            else -> "已就绪（含扫描、连接与 BLE 广播）"
        }

        val loc = container.locationProvider
        val locPermOk = loc.hasLocationPermission()
        val locOn = loc.isLocationEnabled()
        val locReady = locPermOk && locOn
        tintStatusDot(binding.dotPermLocation, if (locReady) R.color.status_online else R.color.status_warn)
        binding.textPermLocationStatus.text = when {
            !locPermOk -> "缺少定位权限（点击授权）"
            !locOn -> "系统位置信息未开启（点击打开）"
            else -> "已就绪"
        }

        val notifReady = DeskMediaListenerService.isNotificationListenerEnabled(this)
        tintStatusDot(binding.dotPermNotification, if (notifReady) R.color.status_online else R.color.status_warn)
        binding.textPermNotificationStatus.text = if (notifReady) {
            "已就绪（媒体控制可用）"
        } else {
            "未授权（点击开启通知使用权）"
        }
    }

    private fun setupUpdateSection() {
        val updater = container.appUpdateManager
        binding.textAppVersion.text = "当前版本：v${updater.currentVersionName()}"
        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates()
        }
    }

    private fun checkForUpdates() {
        val updater = container.appUpdateManager
        binding.btnCheckUpdate.isEnabled = false
        binding.textAppVersion.text = "当前版本：v${updater.currentVersionName()} · 正在检查更新…"

        lifecycleScope.launch {
            val result = updater.checkForUpdate()
            binding.btnCheckUpdate.isEnabled = true
            when (result) {
                is AppUpdateManager.CheckResult.UpToDate -> {
                    binding.textAppVersion.text = "当前版本：v${result.currentVersion} · 已是最新"
                    Toast.makeText(this@SettingsActivity, "已是最新版本", Toast.LENGTH_SHORT).show()
                }
                is AppUpdateManager.CheckResult.Error -> {
                    binding.textAppVersion.text = "当前版本：v${updater.currentVersionName()} · ${result.message}"
                    Toast.makeText(this@SettingsActivity, result.message, Toast.LENGTH_SHORT).show()
                }
                is AppUpdateManager.CheckResult.UpdateAvailable -> {
                    val release = result.release
                    binding.textAppVersion.text =
                        "当前版本：v${result.currentVersion} · 发现新版本 v${release.versionName}"
                    showUpdateDialog(release)
                }
            }
        }
    }

    private fun showUpdateDialog(release: AppUpdateManager.ReleaseInfo) {
        val sizeStr = if (release.apkSizeBytes > 0L) {
            String.format(Locale.US, " (%.1f MB)", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            ""
        }
        val notes = release.releaseNotes.ifBlank { "暂无更新说明" }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("发现新版本 v${release.versionName}$sizeStr")
            .setMessage(notes)
            .setNegativeButton("暂不更新", null)
            .setNeutralButton("Release 页面") { _, _ ->
                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.htmlUrl)))
                }
            }
        if (!release.apkUrl.isNullOrBlank()) {
            builder.setPositiveButton("下载并安装") { _, _ ->
                downloadAndInstallUpdate(release.apkUrl, release.tagName)
            }
        }
        builder.show()
    }

    private fun downloadAndInstallUpdate(apkUrl: String, tagName: String) {
        val updater = container.appUpdateManager
        binding.btnCheckUpdate.isEnabled = false
        binding.textAppVersion.text = "正在下载更新… 0%"

        lifecycleScope.launch {
            val downloadResult = updater.downloadApk(apkUrl, tagName) { pct ->
                runOnUiThread {
                    binding.textAppVersion.text = "正在下载更新… $pct%"
                }
            }
            binding.btnCheckUpdate.isEnabled = true
            downloadResult.fold(
                onSuccess = { apkFile ->
                    binding.textAppVersion.text = "当前版本：v${updater.currentVersionName()} · 下载完成"
                    if (updater.canInstallPackages()) {
                        launchApkInstaller(apkFile)
                    } else {
                        pendingInstallApk = apkFile
                        Toast.makeText(
                            this@SettingsActivity,
                            "请先允许「安装未知应用」权限，返回后将自动安装",
                            Toast.LENGTH_LONG
                        ).show()
                        runCatching { startActivity(updater.buildInstallPermissionIntent()) }
                    }
                },
                onFailure = { err ->
                    binding.textAppVersion.text =
                        "当前版本：v${updater.currentVersionName()} · 下载失败"
                    Toast.makeText(
                        this@SettingsActivity,
                        "下载失败：${err.message ?: "未知错误"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            )
        }
    }

    private fun launchApkInstaller(apkFile: File) {
        runCatching {
            startActivity(container.appUpdateManager.buildInstallIntent(apkFile))
        }.onFailure { err ->
            Toast.makeText(
                this,
                "无法打开安装器：${err.message ?: err.javaClass.simpleName}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun updateBatteryHealthRow(intent: Intent?) {
        if (intent == null) return
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)

        val tempStr = if (tempTenths >= 0) String.format(Locale.US, "%.1f°C", tempTenths / 10.0) else "--°C"
        val pctStr = if (level >= 0) "${(level * 100f / scale).roundToInt()}%" else "--%"
        val powerStr = if (plugged != 0) "外接供电中" else "电池供电"

        binding.textBatteryHealthStatus.text = "$tempStr · $powerStr · $pctStr"
        val warn = tempTenths >= 380
        tintStatusDot(binding.dotBatteryHealth, if (warn) R.color.status_warn else R.color.status_online)
    }

    private fun requestBlePermissions() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            )
        } else {
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
        blePermissionLauncher.launch(perms)
    }

    private fun requestLocationPermissions() {
        locationPermissionLauncher.launch(
            arrayOf(
                Manifest.permission.ACCESS_COARSE_LOCATION,
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        )
    }

    private fun tintStatusDot(view: View, colorRes: Int) {
        ViewCompat.setBackgroundTintList(
            view,
            ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        )
    }

    companion object {
        private const val HA_TEST_PIN_MS = 6_000L
    }
}
