package com.reona.clockhub.ha

import android.content.Context
import com.reona.clockhub.ble.BluetoothAudioProfiles

/** Adapts [BluetoothAudioProfiles] to the plain-JVM [ControlServer.AudioProfileBridge] seam. */
class AndroidAudioProfileBridge(context: Context) : ControlServer.AudioProfileBridge {

    private val appContext = context.applicationContext

    override fun setAudioReleased(released: Boolean): ControlServer.AudioProfilesResult {
        val result = BluetoothAudioProfiles.setReleased(appContext, released)
        return ControlServer.AudioProfilesResult(
            ok = result.ok,
            mask = result.mask,
            error = result.error,
            detail = result.detail
        )
    }

    override fun audioProfileMask(): Int = BluetoothAudioProfiles.currentMask(appContext)

    override fun secureSettingsGranted(): Boolean =
        BluetoothAudioProfiles.isPermissionGranted(appContext)
}
