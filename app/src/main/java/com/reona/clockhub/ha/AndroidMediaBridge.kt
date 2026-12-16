package com.reona.clockhub.ha

import android.content.Context
import android.media.AudioManager
import com.reona.clockhub.media.DeskMediaListenerService
import kotlin.math.roundToInt

/**
 * Binds [ControlServer]'s transport and volume calls to Android, keeping the HTTP layer free of
 * service lookups: media transport goes through the notification-listener bridge, media-stream
 * volume through [AudioManager].
 */
class AndroidMediaBridge(context: Context) : ControlServer.MediaBridge, ControlServer.AudioBridge {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    override fun playPause() = DeskMediaListenerService.togglePlayPause(appContext)

    override fun next() = DeskMediaListenerService.skipToNext(appContext)

    override fun previous() = DeskMediaListenerService.skipToPrevious(appContext)

    override fun snapshot(): ControlServer.MediaSnapshot {
        val state = DeskMediaListenerService.mediaState.value
        return ControlServer.MediaSnapshot(
            available = state.isActive,
            playing = state.isPlaying,
            title = state.title,
            artist = state.artist,
            app = state.packageName
        )
    }

    override fun notificationAccessEnabled(): Boolean =
        DeskMediaListenerService.isNotificationListenerEnabled(appContext)

    override fun audioSnapshot(): ControlServer.AudioSnapshot {
        val manager = audioManager ?: return ControlServer.AudioSnapshot(volume = 0, max = 0, muted = true)
        val max = runCatching { manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
            .getOrDefault(0)
            .coerceAtLeast(1)
        val volume = runCatching { manager.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrDefault(0)
        return ControlServer.AudioSnapshot(volume = volume, max = max, muted = volume == 0)
    }

    override fun setVolumePercent(percent: Int): ControlServer.AudioSnapshot {
        val manager = audioManager ?: return audioSnapshot()
        val max = runCatching { manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
            .getOrDefault(0)
            .coerceAtLeast(1)
        val target = (percent.coerceIn(0, 100) * max / 100f).roundToInt().coerceIn(0, max)
        // Fixed-volume devices (some TVs / automotive units) reject programmatic changes;
        // report the resulting state instead of failing the HTTP call.
        runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        return audioSnapshot()
    }

    override fun stepVolume(delta: Int): ControlServer.AudioSnapshot {
        val manager = audioManager ?: return audioSnapshot()
        val current = audioSnapshot()
        val target = (current.volume + delta).coerceIn(0, current.max)
        runCatching { manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        return audioSnapshot()
    }
}
