package com.reona.clockhub.ha

import com.reona.clockhub.model.PhoneBatterySnapshot

/**
 * Feeds [HaSyncManager] the Android facts that no `StateFlow` carries: the media-stream volume,
 * the classic-audio profile mask, whether `WRITE_SECURE_SETTINGS` was granted, this phone's
 * LAN IPv4, and the host phone's battery telemetry.
 *
 * All of it is delegated to the bridges [ControlServer] already uses, so the "it works from HA"
 * and "it is reported to HA" paths can never drift apart. Keeping it behind
 * [HaSyncManager.DeviceBridge] leaves the sync loop plain-JVM testable.
 */
class AndroidHaDeviceBridge(
    private val audio: ControlServer.AudioBridge,
    private val profiles: ControlServer.AudioProfileBridge,
    private val ipv4: () -> String?,
    private val battery: () -> PhoneBatterySnapshot
) : HaSyncManager.DeviceBridge {

    override fun audioSnapshot(): ControlServer.AudioSnapshot = audio.audioSnapshot()

    override fun audioProfileMask(): Int = profiles.audioProfileMask()

    override fun secureSettingsGranted(): Boolean = profiles.secureSettingsGranted()

    override fun localIpv4(): String? = ipv4()

    override fun phoneBattery(): PhoneBatterySnapshot = battery()
}
