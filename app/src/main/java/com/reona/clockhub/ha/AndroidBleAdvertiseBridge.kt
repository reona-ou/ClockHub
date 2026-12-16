package com.reona.clockhub.ha

import android.content.Context
import com.reona.clockhub.ble.BleAdvertiseSpec
import com.reona.clockhub.ble.BleAdvertiser

/** Adapts [BleAdvertiser] to the plain-JVM [ControlServer.BleAdvertiseBridge] seam. */
class AndroidBleAdvertiseBridge(context: Context) : ControlServer.BleAdvertiseBridge {

    private val appContext = context.applicationContext

    override fun advertise(request: BleAdvertiseSpec.Request): BleAdvertiseSpec.Result =
        BleAdvertiser.advertise(appContext, request)
}
