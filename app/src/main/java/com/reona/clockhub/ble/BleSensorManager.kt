package com.reona.clockhub.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.reona.clockhub.model.DiscoveredBleDevice
import com.reona.clockhub.model.SensorState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/**
 * Manages BLE passive monitoring for a bound BTHome v2 sensor and 15-second nearby discovery scans.
 *
 * Scan lifecycle is self-healing: a health watchdog restarts the monitor scan when no advertisement
 * arrives for a while, [onScanFailed] is retried with backoff instead of leaving the sensor dead,
 * adapter ON/OFF transitions re-arm the scan, and an address-filter miss falls back to an unfiltered
 * scan matched in software. Scans start on ON_START and stop on ON_STOP to dodge Android's
 * background scan throttling window (5 starts / 30 s).
 */
class BleSensorManager(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val bluetoothManager: BluetoothManager? =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter
    private val leScanner: BluetoothLeScanner?
        get() = try {
            bluetoothAdapter?.bluetoothLeScanner
        } catch (_: SecurityException) {
            null
        }

    private val bthomeUuid = ParcelUuid.fromString(BTHomeParser.SERVICE_UUID_STRING)

    private val _sensorState = MutableStateFlow(SensorState())
    val sensorState: StateFlow<SensorState> = _sensorState.asStateFlow()

    private val _discoveredDevices = MutableStateFlow<List<DiscoveredBleDevice>>(emptyList())
    val discoveredDevices: StateFlow<List<DiscoveredBleDevice>> = _discoveredDevices.asStateFlow()

    private val _isDiscoveryScanning = MutableStateFlow(false)
    val isDiscoveryScanning: StateFlow<Boolean> = _isDiscoveryScanning.asStateFlow()

    /** True while a monitor scan is actually running (not merely requested). */
    private val _isMonitoring = MutableStateFlow(false)
    val isMonitoring: StateFlow<Boolean> = _isMonitoring.asStateFlow()

    private val discoveredMap = LinkedHashMap<String, DiscoveredBleDevice>()

    private val scanLock = Any()

    private enum class ScanMode {
        NONE,
        MONITOR,
        DISCOVERY
    }

    /**
     * How the monitor scan narrows results. ADDRESS_FILTER is cheap and precise, but some OEM BLE
     * stacks / privacy addresses never match it, so a persistent silence downgrades to ANY_ADDRESS
     * and the MAC is matched in software instead.
     */
    private enum class MatchStrategy {
        ADDRESS_FILTER,
        ANY_ADDRESS
    }

    @Volatile
    private var activeMode: ScanMode = ScanMode.NONE

    @Volatile
    private var monitoredMac: String? = null

    @Volatile
    private var monitorRequested: Boolean = false

    @Volatile
    private var matchStrategy: MatchStrategy = MatchStrategy.ADDRESS_FILTER

    @Volatile
    private var lastPacketElapsedMs: Long = 0L

    @Volatile
    private var scanStartedElapsedMs: Long = 0L

    private val silentRetryCount = AtomicInteger(0)

    private var currentCallback: ScanCallback? = null
    private var discoveryTimeoutJob: Job? = null
    private var watchdogJob: Job? = null
    private var pendingRestartJob: Job? = null

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> {
                    if (!monitorRequested) return
                    // A freshly enabled adapter invalidates every pending scan handle.
                    synchronized(scanLock) {
                        currentCallback = null
                        activeMode = ScanMode.NONE
                    }
                    silentRetryCount.set(0)
                    matchStrategy = MatchStrategy.ADDRESS_FILTER
                    pendingRestartJob?.cancel()
                    pendingRestartJob = null
                    launchMonitorScan()
                }

                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    if (!monitorRequested) return
                    // Do not call stopScan while the adapter is shutting down; it throws on some stacks.
                    synchronized(scanLock) {
                        currentCallback = null
                        activeMode = ScanMode.NONE
                    }
                    _isMonitoring.value = false
                }
            }
        }
    }

    init {
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                bluetoothStateReceiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_EXPORTED
            )
        }
    }

    fun isBluetoothEnabled(): Boolean = try {
        bluetoothAdapter?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    fun hasBleScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            val coarse = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            val fine = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            coarse || fine
        }
    }

    fun hasBleConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun updateBoundMacPreview(mac: String?, name: String?) {
        val normalized = normalizeMac(mac)
        if (monitoredMac != null && monitoredMac != normalized) {
            // Binding changed: forget the previous device's health/fallback state.
            lastPacketElapsedMs = 0L
            silentRetryCount.set(0)
            matchStrategy = MatchStrategy.ADDRESS_FILTER
        }
        _sensorState.update { current ->
            if (current.macAddress == normalized) {
                current.copy(deviceName = name ?: current.deviceName)
            } else {
                SensorState(macAddress = normalized, deviceName = name)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startMonitoring(targetMac: String?) {
        val normalized = normalizeMac(targetMac)
        if (normalized == null || !BluetoothAdapter.checkBluetoothAddress(normalized)) {
            stopMonitoring()
            return
        }

        val macChanged = monitoredMac != normalized
        monitorRequested = true
        monitoredMac = normalized
        if (macChanged) {
            matchStrategy = MatchStrategy.ADDRESS_FILTER
            silentRetryCount.set(0)
            lastPacketElapsedMs = 0L
        }
        _sensorState.update { current ->
            if (current.macAddress == normalized) current else SensorState(macAddress = normalized)
        }

        // Permission/watchdog keeps running even when the adapter is off, so enabling Bluetooth
        // via the system UI recovers without restarting the activity.
        ensureWatchdog()

        val scanRecentlyDelivered = lastPacketElapsedMs > 0L &&
            SystemClock.elapsedRealtime() - lastPacketElapsedMs <= RECENT_PACKET_GRACE_MS
        if (!macChanged && activeMode == ScanMode.MONITOR && scanRecentlyDelivered) {
            return
        }

        silentRetryCount.set(0)
        pendingRestartJob?.cancel()
        pendingRestartJob = null
        launchMonitorScan()
    }

    fun stopMonitoring() {
        monitorRequested = false
        pendingRestartJob?.cancel()
        pendingRestartJob = null
        watchdogJob?.cancel()
        watchdogJob = null
        synchronized(scanLock) {
            if (activeMode == ScanMode.MONITOR) {
                stopScanLocked()
            }
        }
        _isMonitoring.value = false
        scanStartedElapsedMs = 0L
        silentRetryCount.set(0)
    }

    @SuppressLint("MissingPermission")
    fun startDiscoveryScan(durationMs: Long = DISCOVERY_DURATION_MS) {
        if (!isBluetoothEnabled() || !hasBleScanPermission()) {
            _isDiscoveryScanning.value = false
            return
        }
        val scanner = leScanner ?: return

        synchronized(scanLock) {
            stopScanLocked()
            discoveredMap.clear()
            _discoveredDevices.value = emptyList()

            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            val callback = createScanCallback()
            try {
                scanner.startScan(emptyList(), settings, callback)
                currentCallback = callback
                activeMode = ScanMode.DISCOVERY
                _isDiscoveryScanning.value = true
            } catch (_: SecurityException) {
                activeMode = ScanMode.NONE
                currentCallback = null
                _isDiscoveryScanning.value = false
            } catch (_: IllegalStateException) {
                activeMode = ScanMode.NONE
                currentCallback = null
                _isDiscoveryScanning.value = false
            }
        }

        if (activeMode == ScanMode.DISCOVERY) {
            discoveryTimeoutJob?.cancel()
            discoveryTimeoutJob = scope.launch {
                delay(durationMs)
                stopDiscoveryScan()
            }
        }
    }

    fun stopDiscoveryScan() {
        discoveryTimeoutJob?.cancel()
        discoveryTimeoutJob = null
        synchronized(scanLock) {
            if (activeMode == ScanMode.DISCOVERY) {
                stopScanLocked()
            }
        }
        _isDiscoveryScanning.value = false
        // Discovery preempts monitoring; resume it if the desk screen still wants packets.
        if (monitorRequested) {
            launchMonitorScan()
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopScanLocked() {
        val callback = currentCallback
        currentCallback = null
        if (callback != null && hasBleScanPermission()) {
            try {
                leScanner?.stopScan(callback)
            } catch (_: SecurityException) {
            } catch (_: IllegalStateException) {
            }
        }
        activeMode = ScanMode.NONE
        _isMonitoring.value = false
    }

    /**
     * Restarts whichever monitor scan is needed. Called on ON_START, after a scan failure,
     * after an adapter state change, and from the health watchdog.
     */
    @SuppressLint("MissingPermission")
    private fun launchMonitorScan() {
        val target = monitoredMac ?: return
        if (!monitorRequested) return
        if (!isBluetoothEnabled() || !hasBleScanPermission()) {
            _isMonitoring.value = false
            return
        }

        synchronized(scanLock) {
            stopScanLocked()
            val scanner = leScanner ?: return
            val callback = createScanCallback()
            val filters = if (matchStrategy == MatchStrategy.ADDRESS_FILTER) {
                listOf(
                    ScanFilter.Builder()
                        .setDeviceAddress(target)
                        .build()
                )
            } else {
                emptyList()
            }
            // LOW_LATENCY: the sensor advertises every few seconds and this desk screen is
            // mains-powered, so a near-continuous scan window is the reliability/heat trade-off
            // we deliberately take over the previous BALANCED duty cycle.
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()

            try {
                scanner.startScan(filters, settings, callback)
                currentCallback = callback
                activeMode = ScanMode.MONITOR
                scanStartedElapsedMs = SystemClock.elapsedRealtime()
                _isMonitoring.value = true
            } catch (_: SecurityException) {
                activeMode = ScanMode.NONE
                currentCallback = null
                _isMonitoring.value = false
            } catch (_: IllegalStateException) {
                activeMode = ScanMode.NONE
                currentCallback = null
                _isMonitoring.value = false
            }
        }
    }

    private fun ensureWatchdog() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(HEALTH_CHECK_INTERVAL_MS)
                evaluateMonitorHealth()
            }
        }
    }

    /**
     * Detects the silent failure modes BALANCED scans and OEM power managers leave behind:
     * scan never (re)started, scan dropped without a callback, or a bound address that never
     * produces a result. Each of them ends in a scheduled restart with backoff.
     */
    private fun evaluateMonitorHealth() {
        if (!monitorRequested) return
        if (activeMode == ScanMode.DISCOVERY) return

        if (!isBluetoothEnabled() || !hasBleScanPermission()) {
            if (activeMode == ScanMode.MONITOR) {
                synchronized(scanLock) {
                    currentCallback = null
                    activeMode = ScanMode.NONE
                }
            }
            _isMonitoring.value = false
            return
        }

        if (pendingRestartJob?.isActive == true) return

        if (activeMode != ScanMode.MONITOR) {
            scheduleMonitorRestart()
            return
        }

        val reference = if (lastPacketElapsedMs > 0L) lastPacketElapsedMs else scanStartedElapsedMs
        if (reference == 0L) return
        val silentMs = SystemClock.elapsedRealtime() - reference
        if (silentMs < SILENCE_BEFORE_RESTART_MS) return
        scheduleMonitorRestart()
    }

    private fun scheduleMonitorRestart() {
        if (pendingRestartJob?.isActive == true) return
        // Two fruitless address-filtered attempts mean the filter itself is the problem.
        val attempt = silentRetryCount.incrementAndGet()
        if (attempt > 2 && matchStrategy == MatchStrategy.ADDRESS_FILTER) {
            matchStrategy = MatchStrategy.ANY_ADDRESS
        }
        val delayMs = RESTART_BACKOFF_MS[min(attempt, RESTART_BACKOFF_MS.size) - 1]
        pendingRestartJob = scope.launch {
            delay(delayMs)
            launchMonitorScan()
        }
    }

    private fun createScanCallback(): ScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            handleScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            for (result in results) {
                handleScanResult(result)
            }
        }

        override fun onScanFailed(errorCode: Int) {
            handleScanFailed(errorCode, this)
        }
    }

    private fun handleScanFailed(errorCode: Int, callback: ScanCallback) {
        // A stale callback (already replaced by a restart) must not tear down the new scan.
        if (callback !== currentCallback) return
        val failedMode = activeMode
        synchronized(scanLock) {
            currentCallback = null
            activeMode = ScanMode.NONE
        }
        _isMonitoring.value = false
        if (failedMode == ScanMode.DISCOVERY) {
            _isDiscoveryScanning.value = false
            return
        }
        if (monitorRequested) {
            scheduleMonitorRestart()
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val scanRecord = result.scanRecord ?: return
        val serviceData = scanRecord.getServiceData(bthomeUuid) ?: return
        val packet = BTHomeParser.parse(serviceData) ?: return

        val mac = result.device?.address?.uppercase(Locale.US) ?: return
        val name = safeDeviceName(result, scanRecord.deviceName)
        val rssi = result.rssi
        val now = System.currentTimeMillis()

        when (activeMode) {
            ScanMode.MONITOR -> {
                if (mac == monitoredMac) {
                    lastPacketElapsedMs = SystemClock.elapsedRealtime()
                    silentRetryCount.set(0)
                    // Packets started flowing again; a queued restart would only create a gap.
                    pendingRestartJob?.cancel()
                    pendingRestartJob = null
                    if (!_isMonitoring.value) _isMonitoring.value = true
                    _sensorState.update { current ->
                        current.merge(
                            packet = packet,
                            timestampMs = now,
                            mac = mac,
                            name = name,
                            rssi = rssi
                        )
                    }
                }
            }

            ScanMode.DISCOVERY -> {
                val snapshot = synchronized(scanLock) {
                    if (activeMode != ScanMode.DISCOVERY) return
                    val existing = discoveredMap[mac]
                    val updated = existing?.merge(packet, name, rssi, now)
                        ?: DiscoveredBleDevice(
                            macAddress = mac,
                            name = name,
                            rssi = rssi,
                            temperatureC = packet.temperatureC,
                            humidityPercent = packet.humidityPercent,
                            batteryPercent = packet.batteryPercent,
                            lastSeenMs = now
                        )
                    discoveredMap[mac] = updated
                    discoveredMap.values.sortedByDescending { it.rssi }
                }
                _discoveredDevices.value = snapshot
            }

            ScanMode.NONE -> Unit
        }
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(result: ScanResult, recordName: String?): String? {
        if (!recordName.isNullOrBlank()) return recordName
        if (!hasBleConnectPermission()) return null
        return try {
            result.device?.name?.takeIf { it.isNotBlank() }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun normalizeMac(mac: String?): String? =
        mac?.trim()?.uppercase(Locale.US)?.takeIf { it.isNotBlank() }

    companion object {
        const val DISCOVERY_DURATION_MS = 15_000L

        /** A packet this fresh means the current monitor scan is healthy; no restart needed. */
        private const val RECENT_PACKET_GRACE_MS = 5_000L

        /** Silence tolerated before the monitor scan is torn down and restarted. */
        private const val SILENCE_BEFORE_RESTART_MS = 45_000L

        private const val HEALTH_CHECK_INTERVAL_MS = 5_000L

        /** Restart delays indexed by consecutive silent/error attempts. */
        private val RESTART_BACKOFF_MS = longArrayOf(0L, 2_000L, 5_000L, 10_000L, 20_000L, 30_000L, 60_000L)
    }
}
