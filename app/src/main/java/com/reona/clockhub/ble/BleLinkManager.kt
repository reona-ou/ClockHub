package com.reona.clockhub.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds BLE links to devices that are already bonded to this phone, so Home Assistant can dial a
 * device in and out without touching GATT data.
 *
 * Only the link layer is involved: a GATT client is opened and kept open, or closed. No
 * characteristic is read or written, so no vendor protocol is needed. Two boundaries are enforced
 * here rather than at the HTTP layer: the target must be in [BluetoothAdapter.getBondedDevices]
 * (an "existing device"), and classic-only devices are rejected because Android exposes no public
 * profile-connect API for them.
 *
 * `connectGatt` is marshalled onto the main looper (callbacks are delivered there and must not
 * block), while the caller blocks only until the connection state settles or the timeout fires.
 */
class BleLinkManager(context: Context) {

    data class Link(
        val mac: String,
        val name: String?,
        val connectedAtMs: Long
    )

    data class Paired(
        val mac: String,
        val name: String?,
        val type: String,
        val bondState: String,
        val linked: Boolean
    )

    /** [status] carries the raw `BluetoothGatt` status code for the `gatt_status_*` failures. */
    data class LinkResult(
        val ok: Boolean,
        val error: String? = null,
        val link: Link? = null,
        val status: Int? = null
    )

    private val appContext = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager

    private val gatts = LinkedHashMap<String, BluetoothGatt>()
    private val links = LinkedHashMap<String, Link>()

    /**
     * Proof of ownership for each live link. A callback whose token no longer matches belongs to a
     * connection that was cancelled, timed out, or replaced, and must only clean itself up.
     */
    private val owners = HashMap<String, Any>()

    fun hasConnectPermission(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    fun isBluetoothEnabled(): Boolean = runCatching {
        bluetoothManager?.adapter?.isEnabled == true
    }.getOrDefault(false)

    fun links(): List<Link> = synchronized(lock) { links.values.toList() }

    fun linkFor(mac: String): Link? = synchronized(lock) {
        links[normalize(mac)]
    }

    /**
     * Opens a GATT client and keeps it open. Idempotent: an already held link returns success
     * without touching the stack, which keeps HA retries and double taps harmless.
     */
    @SuppressLint("MissingPermission")
    fun connect(rawMac: String, timeoutMs: Int): LinkResult {
        val mac = normalize(rawMac)
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) return LinkResult(false, "bad_mac")
        if (!hasConnectPermission()) {
            return LinkResult(false, "missing_bluetooth_connect_permission")
        }

        val adapter = bluetoothManager?.adapter
            ?: return LinkResult(false, "bluetooth_adapter_null")
        if (!runCatching { adapter.isEnabled }.getOrDefault(false)) {
            return LinkResult(false, "bluetooth_disabled")
        }

        val device = runCatching { adapter.getRemoteDevice(mac) }.getOrNull()
            ?: return LinkResult(false, "bad_mac")

        val type = runCatching { device.type }.getOrDefault(BluetoothDevice.DEVICE_TYPE_UNKNOWN)
        if (type == BluetoothDevice.DEVICE_TYPE_CLASSIC) {
            return LinkResult(false, "classic_not_supported")
        }

        // "Existing device" means bonded: the endpoint never reaches for arbitrary MACs.
        val bonded = runCatching {
            adapter.bondedDevices?.any { it.address.equals(mac, ignoreCase = true) } == true
        }.getOrDefault(false)
        if (!bonded) return LinkResult(false, "not_bonded")

        synchronized(lock) {
            links[mac]?.let { return LinkResult(true, link = it) }
            if (gatts.size >= MAX_LINKS) return LinkResult(false, "too_many_links")
        }

        val timeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val token = Any()
        synchronized(lock) { owners[mac] = token }

        val latch = CountDownLatch(1)
        val outcome = AtomicReference<LinkResult?>()
        val posted = handler.post { openGatt(device, mac, token, timeout, latch, outcome) }
        if (!posted) {
            synchronized(lock) { owners.remove(mac) }
            return LinkResult(false, "main_looper_unavailable")
        }

        if (!latch.await(timeout.toLong() + SETTLE_GRACE_MS, TimeUnit.MILLISECONDS)) {
            // The attempt is abandoned; only tear down state if this token still owns the slot.
            val stale = synchronized(lock) {
                if (owners[mac] === token) {
                    owners.remove(mac)
                    links.remove(mac)
                    gatts.remove(mac)
                } else {
                    null
                }
            }
            closeQuietly(stale)
            return LinkResult(false, "connect_timeout")
        }
        return outcome.get() ?: LinkResult(false, "unknown_result")
    }

    /** Closes the held link. Idempotent, so HA can turn a switch off twice without an error. */
    @SuppressLint("MissingPermission")
    fun disconnect(rawMac: String): LinkResult {
        val mac = normalize(rawMac)
        if (!BluetoothAdapter.checkBluetoothAddress(mac)) return LinkResult(false, "bad_mac")
        if (!hasConnectPermission()) {
            return LinkResult(false, "missing_bluetooth_connect_permission")
        }

        val gatt = synchronized(lock) {
            if (!gatts.containsKey(mac)) return LinkResult(true)
            owners.remove(mac)
            links.remove(mac)
            gatts.remove(mac)
        } ?: return LinkResult(true)

        val done = CountDownLatch(1)
        handler.post {
            runCatching { gatt.disconnect() }
            runCatching { gatt.close() }
            done.countDown()
        }
        done.await(DISCONNECT_CONFIRM_MS, TimeUnit.MILLISECONDS)
        return LinkResult(true)
    }

    /** Bonded devices only: this is the list HA picks a MAC from. */
    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<Paired> {
        if (!hasConnectPermission()) return emptyList()
        val adapter = bluetoothManager?.adapter ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices }.getOrNull() ?: return emptyList()
        val held = synchronized(lock) { links.keys.toSet() }

        return bonded.map { device ->
            val mac = normalize(device.address)
            Paired(
                mac = mac,
                name = safeName(device),
                type = when (runCatching { device.type }.getOrDefault(-1)) {
                    BluetoothDevice.DEVICE_TYPE_CLASSIC -> "classic"
                    BluetoothDevice.DEVICE_TYPE_LE -> "le"
                    BluetoothDevice.DEVICE_TYPE_DUAL -> "dual"
                    else -> "unknown"
                },
                bondState = when (runCatching { device.bondState }.getOrDefault(-1)) {
                    BluetoothDevice.BOND_BONDED -> "bonded"
                    BluetoothDevice.BOND_BONDING -> "bonding"
                    else -> "none"
                },
                linked = mac in held
            )
        }.sortedWith(compareBy({ it.name ?: it.mac }, { it.mac }))
    }

    /** Main-looper half of [connect]; every exit path resolves the latch exactly once. */
    @SuppressLint("MissingPermission")
    private fun openGatt(
        device: BluetoothDevice,
        mac: String,
        token: Any,
        timeoutMs: Int,
        latch: CountDownLatch,
        outcome: AtomicReference<LinkResult?>
    ) {
        fun finish(result: LinkResult) {
            outcome.compareAndSet(null, result)
            latch.countDown()
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val owned = synchronized(lock) { owners[mac] === token }
                if (!owned) {
                    closeQuietly(gatt)
                    finish(LinkResult(false, "connection_cancelled"))
                    return
                }

                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            synchronized(lock) {
                                owners.remove(mac)
                                gatts.remove(mac)
                                links.remove(mac)
                            }
                            closeQuietly(gatt)
                            finish(LinkResult(false, "gatt_status_$status", status = status))
                            return
                        }
                        val link = Link(mac, safeName(device), System.currentTimeMillis())
                        synchronized(lock) {
                            gatts[mac] = gatt
                            links[mac] = link
                        }
                        // Some peripherals drop a link that never issues a GATT request; a short
                        // settle window keeps those from being reported as a healthy connection.
                        handler.postDelayed({
                            val stillLinked = synchronized(lock) {
                                links[mac]?.mac == mac && owners[mac] === token
                            }
                            if (stillLinked) {
                                finish(LinkResult(true, link = link))
                            } else {
                                finish(LinkResult(false, "connection_closed"))
                            }
                        }, SETTLE_MS)
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        synchronized(lock) {
                            owners.remove(mac)
                            gatts.remove(mac)
                            links.remove(mac)
                        }
                        closeQuietly(gatt)
                        finish(
                            LinkResult(
                                false,
                                if (status == BluetoothGatt.GATT_SUCCESS) "connection_closed"
                                else "gatt_status_$status",
                                status = status.takeIf { it != BluetoothGatt.GATT_SUCCESS }
                            )
                        )
                    }
                }
            }
        }

        val gatt = try {
            device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (_: SecurityException) {
            synchronized(lock) { owners.remove(mac) }
            finish(LinkResult(false, "missing_bluetooth_connect_permission"))
            return
        } catch (t: Throwable) {
            synchronized(lock) { owners.remove(mac) }
            finish(LinkResult(false, "connect_error: ${t.message ?: t.javaClass.simpleName}"))
            return
        }

        if (gatt == null) {
            synchronized(lock) { owners.remove(mac) }
            finish(LinkResult(false, "connect_error: null_gatt"))
            return
        }

        // The state callback normally lands after connectGatt returns, but the map is only
        // populated by the callback; a cancelled attempt must not leak this client.
        val stillOwned = synchronized(lock) { owners[mac] === token }
        if (!stillOwned) closeQuietly(gatt)

        handler.postDelayed({
            if (outcome.get() == null) {
                val abandoned = synchronized(lock) {
                    if (owners[mac] === token) {
                        owners.remove(mac)
                        gatts.remove(mac)
                    } else {
                        null
                    }
                }
                closeQuietly(abandoned ?: gatt)
                finish(LinkResult(false, "connect_timeout"))
            }
        }, timeoutMs.toLong())
    }

    @SuppressLint("MissingPermission")
    private fun safeName(device: BluetoothDevice): String? = runCatching {
        if (!hasConnectPermission()) return@runCatching null
        device.name?.takeIf { it.isNotBlank() }
    }.getOrNull()

    @SuppressLint("MissingPermission")
    private fun closeQuietly(gatt: BluetoothGatt?) {
        if (gatt == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { gatt.close() }
        } else {
            handler.post { runCatching { gatt.close() } }
        }
    }

    private fun normalize(mac: String): String = mac.trim().uppercase(Locale.US)

    companion object {
        const val DEFAULT_TIMEOUT_MS = 8_000
        const val MIN_TIMEOUT_MS = 3_000
        const val MAX_TIMEOUT_MS = 15_000

        /** The stack supports far more, but every held link costs a connection slot system-wide. */
        const val MAX_LINKS = 4

        /** Slack added on top of the requested timeout before the caller gives up. */
        private const val SETTLE_GRACE_MS = 1_000L

        /** How long a freshly connected link must survive before it is reported as healthy. */
        private const val SETTLE_MS = 300L

        private const val DISCONNECT_CONFIRM_MS = 500L
    }
}
