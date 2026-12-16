package com.reona.clockhub.ui

import androidx.annotation.DrawableRes
import com.reona.clockhub.R

/**
 * Maps Open-Meteo WMO weather codes to local Material Symbols VectorDrawables and Chinese labels.
 */
object WeatherIconMapper {

    @DrawableRes
    fun iconRes(weatherCode: Int?): Int = when (weatherCode) {
        0 -> R.drawable.ic_weather_sunny
        1, 2 -> R.drawable.ic_weather_partly_cloudy
        3 -> R.drawable.ic_weather_cloud
        45, 48 -> R.drawable.ic_weather_foggy
        51, 53, 55 -> R.drawable.ic_weather_grain
        56, 57, 66, 67 -> R.drawable.ic_weather_mix
        61, 63, 65 -> R.drawable.ic_weather_rainy
        71, 73, 75, 77 -> R.drawable.ic_weather_snowy
        80, 81, 82 -> R.drawable.ic_weather_showers
        85, 86 -> R.drawable.ic_weather_snowing
        95, 96, 99 -> R.drawable.ic_weather_thunderstorm
        else -> R.drawable.ic_weather_cloud
    }

    fun description(weatherCode: Int?): String = when (weatherCode) {
        0 -> "晴"
        1 -> "大部晴"
        2 -> "局部多云"
        3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55 -> "毛毛雨"
        56, 57 -> "冻毛毛雨"
        61 -> "小雨"
        63 -> "中雨"
        65 -> "大雨"
        66, 67 -> "冻雨"
        71 -> "小雪"
        73 -> "中雪"
        75 -> "大雪"
        77 -> "米雪"
        80, 81, 82 -> "阵雨"
        85, 86 -> "阵雪"
        95 -> "雷阵雨"
        96, 99 -> "雷阵雨伴冰雹"
        else -> "多云"
    }
}
