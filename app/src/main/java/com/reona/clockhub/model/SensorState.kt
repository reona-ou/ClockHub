package com.reona.clockhub.model

/**
 * Decoded measurement packet from a single BTHome v2 advertisement payload.
 */
data class BTHomePacket(
    val packetId: Int? = null,
    val batteryPercent: Int? = null,
    val temperatureC: Double? = null,
    val humidityPercent: Double? = null,
    val voltageV: Double? = null
)

/**
 * Aggregated indoor sensor state across alternating BTHome v2 packets (e.g. MJWSD06MMC data1 & data2).
 */
data class SensorState(
    val macAddress: String? = null,
    val deviceName: String? = null,
    val rssi: Int? = null,
    val packetId: Int? = null,
    val temperatureC: Double? = null,
    val humidityPercent: Double? = null,
    val batteryPercent: Int? = null,
    val voltageV: Double? = null,
    val lastPacketTimeMs: Long = 0L
) {
    /**
     * Incrementally merges non-null fields from [packet], preserving previously valid fields
     * that were omitted from the current advertisement frame.
     */
    fun merge(
        packet: BTHomePacket,
        timestampMs: Long = System.currentTimeMillis(),
        mac: String? = this.macAddress,
        name: String? = this.deviceName,
        rssi: Int? = this.rssi
    ): SensorState = copy(
        macAddress = mac ?: this.macAddress,
        deviceName = name ?: this.deviceName,
        rssi = rssi ?: this.rssi,
        packetId = packet.packetId ?: this.packetId,
        temperatureC = packet.temperatureC ?: this.temperatureC,
        humidityPercent = packet.humidityPercent ?: this.humidityPercent,
        batteryPercent = packet.batteryPercent ?: this.batteryPercent,
        voltageV = packet.voltageV ?: this.voltageV,
        lastPacketTimeMs = timestampMs
    )

    fun isOnline(
        nowMs: Long = System.currentTimeMillis(),
        timeoutMs: Long = OFFLINE_TIMEOUT_MS
    ): Boolean = lastPacketTimeMs > 0L && (nowMs - lastPacketTimeMs) <= timeoutMs

    fun hasReadings(): Boolean = temperatureC != null || humidityPercent != null

    companion object {
        const val OFFLINE_TIMEOUT_MS: Long = 90_000L
    }
}

/**
 * Nearby unencrypted BTHome v2 device discovered in SettingsActivity scan.
 */
data class DiscoveredBleDevice(
    val macAddress: String,
    val name: String? = null,
    val rssi: Int,
    val temperatureC: Double? = null,
    val humidityPercent: Double? = null,
    val batteryPercent: Int? = null,
    val lastSeenMs: Long = System.currentTimeMillis()
) {
    fun merge(
        packet: BTHomePacket,
        name: String?,
        rssi: Int,
        nowMs: Long = System.currentTimeMillis()
    ): DiscoveredBleDevice = copy(
        name = name?.takeIf { it.isNotBlank() } ?: this.name,
        rssi = rssi,
        temperatureC = packet.temperatureC ?: this.temperatureC,
        humidityPercent = packet.humidityPercent ?: this.humidityPercent,
        batteryPercent = packet.batteryPercent ?: this.batteryPercent,
        lastSeenMs = nowMs
    )
}
