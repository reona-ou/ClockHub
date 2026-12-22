package com.reona.clockhub.ha

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import com.reona.clockhub.media.DeskMediaListenerService
import com.reona.clockhub.ui.MusicShortcutPolicy
import kotlin.math.roundToInt

/**
 * Binds [ControlServer]'s transport, source-switching, artwork, and volume calls to Android,
 * keeping the HTTP layer free of service lookups: media transport goes through the
 * notification-listener bridge, media-stream volume through [AudioManager].
 */
class AndroidMediaBridge(context: Context) : ControlServer.MediaBridge, ControlServer.AudioBridge {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val sourcesLock = Any()
    private var cachedSources: List<ControlServer.MediaSource> = emptyList()
    private var cachedSourcesAtMs: Long = 0L

    override fun playPause() = DeskMediaListenerService.togglePlayPause(appContext)

    override fun play() = DeskMediaListenerService.play(appContext)

    override fun pause() = DeskMediaListenerService.pause(appContext)

    override fun stop() = DeskMediaListenerService.stop(appContext)

    override fun next() = DeskMediaListenerService.skipToNext(appContext)

    override fun previous() = DeskMediaListenerService.skipToPrevious(appContext)

    override fun seekTo(positionMs: Long) = DeskMediaListenerService.seekTo(appContext, positionMs)

    override fun artwork(): ControlServer.MediaArtwork? {
        val (bytes, hash) = DeskMediaListenerService.getArtworkJpeg() ?: return null
        return ControlServer.MediaArtwork(bytes = bytes, contentType = "image/jpeg", hash = hash)
    }

    override fun selectSource(source: String, autoPlay: Boolean): Boolean {
        val needle = source.trim()
        if (needle.isEmpty()) return false
        val sources = resolveSources(forceRefresh = true)
        val matched = sources.firstOrNull {
            it.id.equals(needle, ignoreCase = true) || it.name.equals(needle, ignoreCase = true)
        }
        val targetPackage = matched?.id ?: needle.takeIf { '.' in it } ?: return false
        return DeskMediaListenerService.selectAndPlayApp(appContext, targetPackage, autoPlay)
    }

    override fun snapshot(): ControlServer.MediaSnapshot {
        val state = DeskMediaListenerService.mediaState.value
        return ControlServer.MediaSnapshot(
            available = state.isActive,
            playing = state.isPlaying,
            title = state.title,
            artist = state.artist,
            app = state.packageName,
            durationMs = state.durationMs,
            positionMs = state.positionMs,
            positionUpdatedAtMs = state.positionUpdatedAtMs,
            artworkHash = state.artworkHash,
            sources = resolveSources(forceRefresh = false)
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

    private fun resolveSources(forceRefresh: Boolean): List<ControlServer.MediaSource> {
        val now = SystemClock.elapsedRealtime()
        synchronized(sourcesLock) {
            if (!forceRefresh && cachedSourcesAtMs > 0L && (now - cachedSourcesAtMs) < SOURCES_CACHE_TTL_MS) {
                return cachedSources
            }
        }
        val pm = appContext.packageManager
        val installedPreferred = LinkedHashSet<String>()
        for (pkg in MusicShortcutPolicy.PREFERRED_PACKAGES) {
            if (pm.getLaunchIntentForPackage(pkg) != null) {
                installedPreferred.add(pkg)
            }
        }
        val categoryQuery = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC)
        val fallbackPackages = LinkedHashSet<String>()
        runCatching { pm.queryIntentActivities(categoryQuery, 0) }
            .getOrDefault(emptyList())
            .forEach { info ->
                val pkg = info.activityInfo?.packageName
                if (!pkg.isNullOrBlank()) {
                    fallbackPackages.add(pkg)
                }
            }

        val selected = MusicShortcutPolicy.selectPackages(
            installedPreferred = installedPreferred,
            fallbackCategoryPackages = fallbackPackages,
            selfPackage = appContext.packageName
        )

        val resolved = selected.mapNotNull { pkg ->
            val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
            val label = runCatching { pm.getApplicationLabel(appInfo).toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkg
            ControlServer.MediaSource(id = pkg, name = label)
        }
        synchronized(sourcesLock) {
            cachedSources = resolved
            cachedSourcesAtMs = now
        }
        return resolved
    }

    companion object {
        private const val SOURCES_CACHE_TTL_MS = 60_000L
    }
}
