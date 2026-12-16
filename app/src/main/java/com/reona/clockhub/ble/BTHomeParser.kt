package com.reona.clockhub.ble

import com.reona.clockhub.model.BTHomePacket

/**
 * Pure Kotlin BTHome v2 (UUID 0xFCD2) unencrypted service data parser.
 */
object BTHomeParser {

    const val SERVICE_UUID_STRING = "0000fcd2-0000-1000-8000-00805f9b34fb"

    private const val VERSION_MASK = 0xE0
    private const val VERSION_V2 = 0x40
    private const val ENCRYPTED_MASK = 0x01

    private const val OBJ_PACKET_ID = 0x00
    private const val OBJ_BATTERY = 0x01
    private const val OBJ_TEMPERATURE = 0x02
    private const val OBJ_HUMIDITY_16 = 0x03
    private const val OBJ_VOLTAGE = 0x0C
    private const val OBJ_HUMIDITY_8 = 0x2E

    /**
     * Payload lengths of BTHome v2 object IDs we do not decode but must step over.
     * Without this, a frame that carries (for example) pressure before temperature would abort
     * the whole tail and drop the readings; only unknown-length IDs may stop parsing.
     */
    private val SKIPPABLE_OBJECT_LENGTHS = mapOf(
        0x04 to 3, // pressure
        0x05 to 3, // illuminance
        0x06 to 2, // mass (kg)
        0x07 to 2, // mass (lb)
        0x08 to 2, // dew point
        0x09 to 1, // count
        0x0A to 3, // energy
        0x0B to 3, // power
        0x0D to 2, // PM2.5
        0x0E to 2, // PM10
        0x0F to 1, // binary
        0x12 to 2, // CO2
        0x13 to 2, // TVOC
        0x14 to 2, // moisture
        0x3F to 2  // rotation
    )

    /**
     * Parses raw BTHome v2 service data bytes.
     * Returns null if null/empty, not BTHome v2, encrypted, or contains no valid supported fields.
     */
    fun parse(serviceData: ByteArray?): BTHomePacket? {
        if (serviceData == null || serviceData.isEmpty()) return null

        val deviceInfo = serviceData[0].toInt() and 0xFF
        if ((deviceInfo and VERSION_MASK) != VERSION_V2) return null
        if ((deviceInfo and ENCRYPTED_MASK) != 0) return null

        var packetId: Int? = null
        var batteryPercent: Int? = null
        var temperatureC: Double? = null
        var humidityPercent: Double? = null
        var voltageV: Double? = null

        var index = 1
        var parsedAny = false

        while (index < serviceData.size) {
            val objectId = serviceData[index].toInt() and 0xFF
            index += 1

            when (objectId) {
                OBJ_PACKET_ID -> {
                    if (index >= serviceData.size) break
                    packetId = serviceData[index].toInt() and 0xFF
                    index += 1
                    parsedAny = true
                }

                OBJ_BATTERY -> {
                    if (index >= serviceData.size) break
                    batteryPercent = serviceData[index].toInt() and 0xFF
                    index += 1
                    parsedAny = true
                }

                OBJ_TEMPERATURE -> {
                    if (index + 1 >= serviceData.size) break
                    // Little-endian signed 16-bit integer (unit: 0.01 C)
                    val low = serviceData[index].toInt() and 0xFF
                    val high = serviceData[index + 1].toInt()
                    val raw = low or (high shl 8)
                    temperatureC = raw * 0.01
                    index += 2
                    parsedAny = true
                }

                OBJ_HUMIDITY_16 -> {
                    if (index + 1 >= serviceData.size) break
                    // Little-endian unsigned 16-bit integer (unit: 0.01 %)
                    val low = serviceData[index].toInt() and 0xFF
                    val high = serviceData[index + 1].toInt() and 0xFF
                    val raw = low or (high shl 8)
                    humidityPercent = raw * 0.01
                    index += 2
                    parsedAny = true
                }

                OBJ_VOLTAGE -> {
                    if (index + 1 >= serviceData.size) break
                    // Little-endian unsigned 16-bit integer (unit: 0.001 V)
                    val low = serviceData[index].toInt() and 0xFF
                    val high = serviceData[index + 1].toInt() and 0xFF
                    val raw = low or (high shl 8)
                    voltageV = raw * 0.001
                    index += 2
                    parsedAny = true
                }

                OBJ_HUMIDITY_8 -> {
                    if (index >= serviceData.size) break
                    if (humidityPercent == null) {
                        humidityPercent = (serviceData[index].toInt() and 0xFF).toDouble()
                    }
                    index += 1
                    parsedAny = true
                }

                else -> {
                    // Known length but unsupported value: skip it and keep parsing the rest.
                    // Unknown ID length cannot be safely skipped; stop parsing the remaining tail.
                    val skipLength = SKIPPABLE_OBJECT_LENGTHS[objectId] ?: break
                    if (index + skipLength > serviceData.size) break
                    index += skipLength
                }
            }
        }

        if (!parsedAny) return null
        return BTHomePacket(
            packetId = packetId,
            batteryPercent = batteryPercent,
            temperatureC = temperatureC,
            humidityPercent = humidityPercent,
            voltageV = voltageV
        )
    }
}
