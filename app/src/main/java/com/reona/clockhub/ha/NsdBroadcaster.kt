package com.reona.clockhub.ha

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo

/**
 * Registers ClockHub's inbound HTTP control endpoint via Android's native `NsdManager`
 * (`_clockhub._tcp.`) so Home Assistant can discover it over mDNS without a static DHCP lease.
 */
class NsdBroadcaster(context: Context) {

    private val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val lock = Any()
    private var activeListener: NsdManager.RegistrationListener? = null
    private var activePort: Int = -1

    fun start(port: Int) {
        val manager = nsdManager ?: return
        synchronized(lock) {
            if (activeListener != null && activePort == port) return
            stopLocked(manager)

            val serviceInfo = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                setPort(port)
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(info: NsdServiceInfo) = Unit
                override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                    synchronized(lock) {
                        if (activeListener === this) {
                            activeListener = null
                            activePort = -1
                        }
                    }
                }

                override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
                override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
            }

            activeListener = listener
            activePort = port
            runCatching {
                manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
            }.onFailure {
                activeListener = null
                activePort = -1
            }
        }
    }

    fun stop() {
        val manager = nsdManager ?: return
        synchronized(lock) {
            stopLocked(manager)
        }
    }

    private fun stopLocked(manager: NsdManager) {
        val listener = activeListener ?: return
        activeListener = null
        activePort = -1
        runCatching { manager.unregisterService(listener) }
    }

    companion object {
        const val SERVICE_NAME = "ClockHub"
        const val SERVICE_TYPE = "_clockhub._tcp."
    }
}
