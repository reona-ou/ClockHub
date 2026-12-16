package com.reona.clockhub.model

import android.graphics.Bitmap

/**
 * Active system media playback metadata and transport state.
 */
data class MediaState(
    val isActive: Boolean = false,
    val isPlaying: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val packageName: String? = null,
    val albumArt: Bitmap? = null
)
