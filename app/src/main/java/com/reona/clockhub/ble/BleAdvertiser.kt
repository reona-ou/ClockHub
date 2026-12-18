package com.reona.clockhub.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Generic BLE legacy advertiser driven by Home Assistant or local presets.
 *
 * Marshals adapter access and `startAdvertising` onto the main looper (some OEM stacks create
 * their internal handler on the calling thread), while blocking the caller only until the
 * platform confirms advertising start.
 */
object BleAdvertiser {

    private const val START_CONFIRM_TIMEOUT_MS = 1_500L

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeCallback: AdvertiseCallback? = null

    @Volatile
    private var activeAdvertiser: BluetoothLeAdvertiser? = null

    /** `BLUETOOTH_ADVERTISE` only exists from API 31; older platforms gate it behind `BLUETOOTH_ADMIN`. */
    fun hasAdvertisePermission(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context.applicationContext,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    /**
     * Starts (or restarts) a BLE advertisement matching [request] and waits for adapter confirmation.
     */
    fun advertise(context: Context, request: BleAdvertiseSpec.Request): BleAdvertiseSpec.Result {
        val appContext = context.applicationContext
        if (!hasAdvertisePermission(appContext)) {
            return BleAdvertiseSpec.Result(false, "missing_bluetooth_advertise_permission")
        }

        val dataBuilder = AdvertiseData.Builder()
            .setIncludeDeviceName(request.includeDeviceName)
            .setIncludeTxPowerLevel(request.includeTxPower)

        for (rawUuid in request.serviceUuids) {
            val normalized = BleAdvertiseSpec.normalizeUuid(rawUuid)
                ?: return BleAdvertiseSpec.Result(false, "bad_uuid")
            dataBuilder.addServiceUuid(ParcelUuid.fromString(normalized))
        }

        for (entry in request.serviceData) {
            val normalized = BleAdvertiseSpec.normalizeUuid(entry.uuid)
                ?: return BleAdvertiseSpec.Result(false, "bad_service_data_uuid")
            val bytes = BleAdvertiseSpec.parseHexBytes(entry.hex)
                ?: return BleAdvertiseSpec.Result(false, "bad_service_data_hex")
            dataBuilder.addServiceData(ParcelUuid.fromString(normalized), bytes)
        }

        for (entry in request.manufacturerData) {
            if (entry.id !in 0..0xFFFF) {
                return BleAdvertiseSpec.Result(false, "bad_manufacturer_id")
            }
            val bytes = BleAdvertiseSpec.parseHexBytes(entry.hex)
                ?: return BleAdvertiseSpec.Result(false, "bad_manufacturer_hex")
            dataBuilder.addManufacturerData(entry.id, bytes)
        }

        val advertiseMode = when (request.mode) {
            BleAdvertiseSpec.Mode.LOW_POWER -> AdvertiseSettings.ADVERTISE_MODE_LOW_POWER
            BleAdvertiseSpec.Mode.BALANCED -> AdvertiseSettings.ADVERTISE_MODE_BALANCED
            BleAdvertiseSpec.Mode.LOW_LATENCY -> AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(advertiseMode)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(request.connectable)
            .setTimeout(BleAdvertiseSpec.clampDuration(request.durationMs))
            .build()

        val data = dataBuilder.build()
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<BleAdvertiseSpec.Result?>()

        if (Looper.myLooper() == Looper.getMainLooper()) {
            startAdvertising(appContext, settings, data, latch, resultRef)
            return resultRef.get() ?: BleAdvertiseSpec.Result(true, "advertising_requested")
        }

        val posted = mainHandler.post {
            startAdvertising(appContext, settings, data, latch, resultRef)
        }
        if (!posted) return BleAdvertiseSpec.Result(false, "main_looper_unavailable")

        return if (latch.await(START_CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
            resultRef.get() ?: BleAdvertiseSpec.Result(false, "unknown_result")
        } else {
            BleAdvertiseSpec.Result(false, "advertise_start_timeout")
        }
    }

    @SuppressLint("MissingPermission")
    private fun startAdvertising(
        context: Context,
        settings: AdvertiseSettings,
        data: AdvertiseData,
        latch: CountDownLatch,
        resultRef: AtomicReference<BleAdvertiseSpec.Result?>
    ) {
        fun finish(result: BleAdvertiseSpec.Result) {
            resultRef.compareAndSet(null, result)
            latch.countDown()
        }

        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: return finish(BleAdvertiseSpec.Result(false, "bluetooth_service_unavailable"))
        val adapter = manager.adapter
            ?: return finish(BleAdvertiseSpec.Result(false, "bluetooth_adapter_null"))

        val advertiser = try {
            if (!adapter.isEnabled) return finish(BleAdvertiseSpec.Result(false, "bluetooth_disabled"))
            adapter.bluetoothLeAdvertiser
        } catch (_: SecurityException) {
            return finish(BleAdvertiseSpec.Result(false, "missing_bluetooth_connect_permission"))
        } ?: return finish(BleAdvertiseSpec.Result(false, "ble_advertiser_unsupported"))

        val callback = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                finish(BleAdvertiseSpec.Result(true, "advertising_started"))
            }

            override fun onStartFailure(errorCode: Int) {
                finish(BleAdvertiseSpec.Result(false, "advertise_failed", errorCode))
            }
        }

        synchronized(lock) {
            activeCallback?.let { previous ->
                runCatching { activeAdvertiser?.stopAdvertising(previous) }
            }
            activeCallback = callback
            activeAdvertiser = advertiser
            try {
                advertiser.startAdvertising(settings, data, callback)
            } catch (_: SecurityException) {
                activeCallback = null
                finish(BleAdvertiseSpec.Result(false, "missing_bluetooth_advertise_permission"))
            } catch (t: Throwable) {
                activeCallback = null
                finish(BleAdvertiseSpec.Result(false, "start_advertising_error: ${t.message}"))
            }
        }
    }
}
