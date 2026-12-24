package com.reona.clockhub.ui

import java.util.Locale

/**
 * Adaptive dashboard layout policy for MainActivity.
 *
 * Switches to a larger, clock-and-weather-focused layout only when no BLE thermometer
 * is bound, keeping the indoor card visible when a bound sensor is temporarily offline.
 */
object DashboardLayoutPolicy {

    enum class Mode {
        /** Thermometer is bound: standard 2x2 Bento layout with indoor card visible. */
        FULL,

        /** No thermometer bound, media card visible: reclaim left column for larger clock/date. */
        NO_SENSOR,

        /** No thermometer bound and no media card: maximize both clock and outdoor weather. */
        NO_SENSOR_NO_MEDIA
    }

    data class Spec(
        val mode: Mode,
        val showIndoorCard: Boolean,
        val leftColumnWeight: Float,
        val rightColumnWeight: Float,
        val weatherCardWeight: Float,
        val mediaCardWeight: Float,
        val clockMinSp: Int,
        val clockMaxSp: Int,
        val clockCenteredVertically: Boolean,
        val dateSp: Float,
        val holidaySp: Float,
        val batterySp: Float,
        val dateRowTopMarginDp: Int,
        val weatherIconDp: Int,
        val weatherTempSp: Float,
        val weatherDescSp: Float,
        val weatherLocationSp: Float,
        val weatherDetailsSp: Float,
        val weatherDetailsMultiline: Boolean,
        val mediaTitleSp: Float,
        val mediaArtistSp: Float
    )

    fun resolve(
        hasBoundSensor: Boolean,
        hasMediaCard: Boolean,
        hasNasCard: Boolean = false
    ): Mode = when {
        hasBoundSensor || hasNasCard -> Mode.FULL
        hasMediaCard -> Mode.NO_SENSOR
        else -> Mode.NO_SENSOR_NO_MEDIA
    }

    fun specFor(mode: Mode): Spec = when (mode) {
        Mode.FULL -> Spec(
            mode = mode,
            showIndoorCard = true,
            leftColumnWeight = 58f,
            rightColumnWeight = 42f,
            weatherCardWeight = 0.72f,
            mediaCardWeight = 1.28f,
            clockMinSp = 96,
            clockMaxSp = 172,
            clockCenteredVertically = false,
            dateSp = 20f,
            holidaySp = 18f,
            batterySp = 15f,
            dateRowTopMarginDp = 4,
            weatherIconDp = 40,
            weatherTempSp = 32f,
            weatherDescSp = 15f,
            weatherLocationSp = 14f,
            weatherDetailsSp = 13f,
            weatherDetailsMultiline = false,
            mediaTitleSp = 18f,
            mediaArtistSp = 13f
        )

        Mode.NO_SENSOR -> Spec(
            mode = mode,
            showIndoorCard = false,
            leftColumnWeight = 56f,
            rightColumnWeight = 44f,
            weatherCardWeight = 0.85f,
            mediaCardWeight = 1.15f,
            clockMinSp = 112,
            clockMaxSp = 220,
            clockCenteredVertically = true,
            dateSp = 25f,
            holidaySp = 21f,
            batterySp = 17f,
            dateRowTopMarginDp = 10,
            weatherIconDp = 48,
            weatherTempSp = 42f,
            weatherDescSp = 17f,
            weatherLocationSp = 16f,
            weatherDetailsSp = 15f,
            weatherDetailsMultiline = false,
            mediaTitleSp = 20f,
            mediaArtistSp = 15f
        )

        Mode.NO_SENSOR_NO_MEDIA -> Spec(
            mode = mode,
            showIndoorCard = false,
            leftColumnWeight = 56f,
            rightColumnWeight = 44f,
            weatherCardWeight = 1f,
            mediaCardWeight = 0f,
            clockMinSp = 112,
            clockMaxSp = 220,
            clockCenteredVertically = true,
            dateSp = 25f,
            holidaySp = 21f,
            batterySp = 17f,
            dateRowTopMarginDp = 10,
            weatherIconDp = 60,
            weatherTempSp = 54f,
            weatherDescSp = 20f,
            weatherLocationSp = 18f,
            weatherDetailsSp = 16f,
            weatherDetailsMultiline = true,
            mediaTitleSp = 20f,
            mediaArtistSp = 15f
        )
    }

    fun formatWeatherDetails(
        tempMinC: Double?,
        tempMaxC: Double?,
        apparentTempC: Double?,
        humidityPercent: Int?,
        multiline: Boolean
    ): String {
        val rangePart = if (tempMinC != null && tempMaxC != null) {
            String.format(Locale.US, "%.0f°C / %.0f°C", tempMinC, tempMaxC)
        } else {
            null
        }
        val secondaryParts = buildList {
            apparentTempC?.let { add(String.format(Locale.US, "体感 %.1f°C", it)) }
            humidityPercent?.let { add("湿度 $it%") }
        }
        if (multiline && rangePart != null && secondaryParts.isNotEmpty()) {
            return "$rangePart\n${secondaryParts.joinToString("  ·  ")}"
        }
        return buildList {
            rangePart?.let { add(it) }
            addAll(secondaryParts)
        }.joinToString("  ·  ")
    }

    /**
     * Dynamically calculates the largest temperature text size (in sp) that fits both the
     * temperature and humidity readings on one line inside their measured container while keeping
     * a fixed visual ratio between them (`humiditySp = tempSp * humidityRatio`).
     */
    fun computeIndoorTempSp(
        availableWidthPx: Float,
        availableHeightPx: Float,
        tempWidthPerPx: Float,
        humWidthPerPx: Float,
        gapPx: Float,
        scaledDensity: Float,
        maxTempSp: Float = 48f,
        minTempSp: Float = 18f,
        humidityRatio: Float = 0.58f
    ): Float {
        if (availableWidthPx <= 0f || availableHeightPx <= 0f || scaledDensity <= 0f) {
            return maxTempSp
        }
        val combinedFactor = tempWidthPerPx + humWidthPerPx * humidityRatio
        if (combinedFactor <= 0f) return maxTempSp

        val usableWidth = (availableWidthPx - gapPx).coerceAtLeast(1f)
        val widthLimitPx = usableWidth / combinedFactor
        val heightLimitPx = availableHeightPx * 0.85f
        val maxPx = maxTempSp * scaledDensity
        val minPx = minTempSp * scaledDensity

        val rawSp = minOf(widthLimitPx, heightLimitPx, maxPx).coerceAtLeast(minPx) / scaledDensity
        // Quantize to 0.5sp steps to avoid relayout churn from sub-pixel rounding.
        return ((rawSp * 2f).toInt() / 2f).coerceIn(minTempSp, maxTempSp)
    }
}
