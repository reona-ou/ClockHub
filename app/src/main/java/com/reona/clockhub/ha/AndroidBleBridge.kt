package com.reona.clockhub.ha

import android.content.Context
import com.reona.clockhub.ble.BleLinkManager

/** Adapts [BleLinkManager] to the plain-JVM [ControlServer.BleBridge] seam. */
class AndroidBleBridge(context: Context) : ControlServer.BleBridge {

    private val manager = BleLinkManager(context)

    override fun connect(mac: String, timeoutMs: Int): ControlServer.LinkResult {
        val result = manager.connect(mac, timeoutMs)
        return ControlServer.LinkResult(
            ok = result.ok,
            error = result.error,
            link = result.link?.let { ControlServer.LinkSnapshot(it.mac, it.name, it.connectedAtMs) },
            status = result.status
        )
    }

    override fun disconnect(mac: String): ControlServer.LinkResult {
        val result = manager.disconnect(mac)
        return ControlServer.LinkResult(
            ok = result.ok,
            error = result.error,
            link = null,
            status = result.status
        )
    }

    override fun links(): List<ControlServer.LinkSnapshot> =
        manager.links().map { ControlServer.LinkSnapshot(it.mac, it.name, it.connectedAtMs) }

    override fun paired(): List<ControlServer.PairedSnapshot> =
        manager.pairedDevices().map {
            ControlServer.PairedSnapshot(
                mac = it.mac,
                name = it.name,
                type = it.type,
                bondState = it.bondState,
                linked = it.linked
            )
        }
}
