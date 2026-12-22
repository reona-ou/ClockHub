package com.reona.clockhub.media

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.view.KeyEvent
import com.reona.clockhub.model.MediaState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.math.max

/**
 * Bridges active system MediaSession playback state, metadata (including downsampled album art),
 * and transport controls via NotificationListenerService.
 */
class DeskMediaListenerService : NotificationListenerService() {

    private var mediaSessionManager: MediaSessionManager? = null
    private var observedController: MediaController? = null
    private val registeredControllers = mutableMapOf<MediaSession.Token, MediaController>()

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refreshFromManager()
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            refreshFromManager()
        }

        override fun onSessionDestroyed() {
            refreshFromManager()
        }
    }

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            updateFromControllers(controllers.orEmpty())
        }

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        val manager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        mediaSessionManager = manager
        val component = ComponentName(this, DeskMediaListenerService::class.java)
        try {
            manager?.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            updateFromControllers(manager?.getActiveSessions(component).orEmpty())
        } catch (_: SecurityException) {
            clearObservedController()
            _mediaState.value = MediaState()
        }
    }

    override fun onListenerDisconnected() {
        clearObservedController()
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Exception) {
        }
        mediaSessionManager = null
        if (instance === this) {
            instance = null
        }
        super.onListenerDisconnected()
    }

    private fun refreshFromManager() {
        val manager = mediaSessionManager ?: return
        val component = ComponentName(this, DeskMediaListenerService::class.java)
        try {
            updateFromControllers(manager.getActiveSessions(component))
        } catch (_: SecurityException) {
            clearObservedController()
            _mediaState.value = MediaState()
        }
    }

    private fun updateFromControllers(controllers: List<MediaController>) {
        // Observe every active session so a transition from NONE/STOPPED/ERROR -> PLAYING
        // is caught even when the active sessions list itself doesn't change.
        val activeTokens = HashSet<MediaSession.Token>(controllers.size)
        for (controller in controllers) {
            val token = controller.sessionToken
            activeTokens.add(token)
            if (!registeredControllers.containsKey(token)) {
                runCatching { controller.registerCallback(controllerCallback) }
                registeredControllers[token] = controller
            }
        }
        val iterator = registeredControllers.entries.iterator()
        while (iterator.hasNext()) {
            val (token, controller) = iterator.next()
            if (token !in activeTokens) {
                runCatching { controller.unregisterCallback(controllerCallback) }
                iterator.remove()
            }
        }

        observedController = selectPreferredController(controllers)
        applySelectedController(applicationContext, observedController)
    }

    private fun clearObservedController() {
        for (controller in registeredControllers.values) {
            runCatching { controller.unregisterCallback(controllerCallback) }
        }
        registeredControllers.clear()
        observedController = null
    }

    companion object {
        private const val MAX_ART_PX = 400
        private const val ART_HTTP_TIMEOUT_MS = 5_000
        private const val MAX_ART_DOWNLOAD_BYTES = 2 * 1024 * 1024

        private val _mediaState = MutableStateFlow(MediaState())
        val mediaState: StateFlow<MediaState> = _mediaState.asStateFlow()

        private val artLock = Any()
        private val artScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        private var lastArtKey: String? = null
        private var cachedAlbumArt: Bitmap? = null
        private var cachedArtworkJpegKey: String? = null
        private var cachedArtworkJpegBytes: ByteArray? = null
        private var artLoadJob: Job? = null
        private var sourceAutoPlayJob: Job? = null

        @Volatile
        private var instance: DeskMediaListenerService? = null

        fun isBound(): Boolean = instance != null

        fun isNotificationListenerEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val target = ComponentName(context, DeskMediaListenerService::class.java).flattenToString()
            val shortTarget = ComponentName(context, DeskMediaListenerService::class.java).flattenToShortString()
            return enabled.split(':').any { it.equals(target, ignoreCase = true) || it.equals(shortTarget, ignoreCase = true) }
        }

        fun refresh(context: Context) {
            val appContext = context.applicationContext
            val svc = instance
            if (svc != null) {
                svc.refreshFromManager()
                return
            }
            if (!isNotificationListenerEnabled(appContext)) {
                _mediaState.value = MediaState()
                return
            }
            val component = ComponentName(appContext, DeskMediaListenerService::class.java)
            runCatching { requestRebind(component) }
            val manager = appContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return
            try {
                val selected = selectPreferredController(manager.getActiveSessions(component))
                applySelectedController(appContext, selected)
            } catch (_: SecurityException) {
                _mediaState.value = MediaState()
            }
        }

        private fun applySelectedController(appContext: Context, selected: MediaController?) {
            if (selected == null) {
                synchronized(artLock) {
                    artLoadJob?.cancel()
                    artLoadJob = null
                    lastArtKey = null
                    cachedAlbumArt = null
                    cachedArtworkJpegKey = null
                    cachedArtworkJpegBytes = null
                }
                _mediaState.value = MediaState(isActive = false)
                return
            }

            val pbState = selected.playbackState
            val playback = pbState?.state
            val isPlaying = playback == PlaybackState.STATE_PLAYING ||
                playback == PlaybackState.STATE_BUFFERING
            val meta = selected.metadata
            val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
                ?.takeIf { it.isNotBlank() }
                ?: ""
            val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?.takeIf { it.isNotBlank() }
                ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?.takeIf { it.isNotBlank() }
                ?: ""
            val durationMs = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)
                ?.takeIf { it > 0L } ?: 0L
            val positionMs = pbState?.position?.takeIf { it >= 0L } ?: 0L
            val positionUpdatedAtMs = if (pbState != null && pbState.position >= 0L) {
                val lastElapsed = pbState.lastPositionUpdateTime
                if (lastElapsed > 0L) {
                    val ageMs = (SystemClock.elapsedRealtime() - lastElapsed).coerceAtLeast(0L)
                    (System.currentTimeMillis() - ageMs).coerceAtLeast(0L)
                } else {
                    System.currentTimeMillis()
                }
            } else {
                0L
            }

            val inlineBitmap = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)

            val artUriString = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?.takeIf { it.isNotBlank() }
                ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?.takeIf { it.isNotBlank() }
                ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
                ?.takeIf { it.isNotBlank() }

            val artKey = buildString {
                append(selected.packageName)
                append('|')
                append(title)
                append('|')
                append(artist)
                append('|')
                append(durationMs)
                append('|')
                append(inlineBitmap?.let { "${it.width}x${it.height}" }.orEmpty())
                append('|')
                append(artUriString.orEmpty())
            }

            val currentArt = synchronized(artLock) {
                if (artKey == lastArtKey) {
                    cachedAlbumArt
                } else {
                    lastArtKey = artKey
                    cachedArtworkJpegKey = null
                    cachedArtworkJpegBytes = null
                    artLoadJob?.cancel()
                    artLoadJob = null
                    if (inlineBitmap != null) {
                        val longest = max(inlineBitmap.width, inlineBitmap.height)
                        if (longest <= MAX_ART_PX) {
                            cachedAlbumArt = inlineBitmap
                            inlineBitmap
                        } else {
                            cachedAlbumArt = null
                            artLoadJob = artScope.launch {
                                val scaled = withContext(Dispatchers.Default) {
                                    runCatching { downscaleBitmap(inlineBitmap, MAX_ART_PX) }.getOrNull()
                                }
                                if (scaled != null) {
                                    val shouldEmit = synchronized(artLock) {
                                        if (lastArtKey == artKey) {
                                            cachedAlbumArt = scaled
                                            cachedArtworkJpegKey = null
                                            cachedArtworkJpegBytes = null
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    if (shouldEmit) {
                                        _mediaState.value = _mediaState.value.copy(
                                            albumArt = scaled,
                                            artworkHash = computeArtworkHash(artKey)
                                        )
                                    }
                                }
                            }
                            null
                        }
                    } else {
                        cachedAlbumArt = null
                        if (artUriString != null) {
                            artLoadJob = artScope.launch {
                                val loaded = loadBitmapFromUri(appContext, artUriString)
                                if (loaded != null) {
                                    val shouldEmit = synchronized(artLock) {
                                        if (lastArtKey == artKey) {
                                            cachedAlbumArt = loaded
                                            cachedArtworkJpegKey = null
                                            cachedArtworkJpegBytes = null
                                            true
                                        } else {
                                            false
                                        }
                                    }
                                    if (shouldEmit) {
                                        _mediaState.value = _mediaState.value.copy(
                                            albumArt = loaded,
                                            artworkHash = computeArtworkHash(artKey)
                                        )
                                    }
                                }
                            }
                        }
                        null
                    }
                }
            }

            _mediaState.value = MediaState(
                isActive = title.isNotBlank() || artist.isNotBlank() || isPlaying,
                isPlaying = isPlaying,
                title = title,
                artist = artist,
                packageName = selected.packageName,
                albumArt = currentArt,
                durationMs = durationMs,
                positionMs = positionMs,
                positionUpdatedAtMs = positionUpdatedAtMs,
                artworkHash = if (currentArt != null) computeArtworkHash(artKey) else null
            )
        }

        private fun computeArtworkHash(artKey: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(artKey.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        fun getArtworkJpeg(quality: Int = 85): Pair<ByteArray, String>? {
            val (bitmap, key) = synchronized(artLock) {
                val bmp = cachedAlbumArt ?: return null
                val artKey = lastArtKey ?: return null
                val cached = cachedArtworkJpegBytes
                if (cachedArtworkJpegKey == artKey && cached != null) {
                    return cached to computeArtworkHash(artKey)
                }
                bmp to artKey
            }
            val out = ByteArrayOutputStream()
            val ok = runCatching {
                bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(50, 100), out)
            }.getOrDefault(false)
            if (!ok) return null
            val bytes = out.toByteArray()
            synchronized(artLock) {
                if (lastArtKey == key) {
                    cachedArtworkJpegKey = key
                    cachedArtworkJpegBytes = bytes
                }
            }
            return bytes to computeArtworkHash(key)
        }

        private suspend fun loadBitmapFromUri(appContext: Context, uriString: String): Bitmap? =
            withContext(Dispatchers.IO) {
                val uri = runCatching { Uri.parse(uriString) }.getOrNull() ?: return@withContext null
                when (uri.scheme?.lowercase()) {
                    "content", "file", "android.resource" -> decodeFromContentUri(appContext, uri)
                    "http", "https" -> decodeFromHttpUrl(uriString)
                    else -> null
                }
            }

        private fun decodeFromContentUri(appContext: Context, uri: Uri): Bitmap? {
            return try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, bounds)
                }
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_ART_PX)
                }
                val decoded = appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                } ?: return null
                downscaleBitmap(decoded, MAX_ART_PX)
            } catch (_: Exception) {
                null
            }
        }

        private fun decodeFromHttpUrl(urlString: String): Bitmap? {
            var connection: HttpURLConnection? = null
            return try {
                connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                    connectTimeout = ART_HTTP_TIMEOUT_MS
                    readTimeout = ART_HTTP_TIMEOUT_MS
                }
                if (connection.responseCode !in 200..299) return null
                val contentLength = connection.contentLengthLong
                if (contentLength > MAX_ART_DOWNLOAD_BYTES) return null
                val bytes = connection.inputStream.use { input ->
                    readBoundedBytes(input, MAX_ART_DOWNLOAD_BYTES)
                } ?: return null
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, MAX_ART_PX)
                }
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
                downscaleBitmap(decoded, MAX_ART_PX)
            } catch (_: Exception) {
                null
            } finally {
                connection?.disconnect()
            }
        }

        private fun readBoundedBytes(input: java.io.InputStream, maxBytes: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            return out.toByteArray()
        }

        internal fun calculateInSampleSize(width: Int, height: Int, maxSize: Int): Int {
            var inSampleSize = 1
            val longest = max(width, height)
            if (longest > maxSize && maxSize > 0) {
                val halfLongest = longest / 2
                while ((halfLongest / inSampleSize) >= maxSize) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize.coerceAtLeast(1)
        }

        private fun downscaleBitmap(source: Bitmap, maxSize: Int): Bitmap {
            val longest = max(source.width, source.height)
            if (longest <= maxSize || longest <= 0) return source
            val ratio = maxSize.toFloat() / longest.toFloat()
            val targetW = (source.width * ratio).toInt().coerceAtLeast(1)
            val targetH = (source.height * ratio).toInt().coerceAtLeast(1)
            return Bitmap.createScaledBitmap(source, targetW, targetH, true)
        }

        private fun selectPreferredController(controllers: List<MediaController>): MediaController? {
            if (controllers.isEmpty()) return null
            val playing = controllers.firstOrNull {
                val state = it.playbackState?.state
                state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING
            }
            if (playing != null) return playing

            return controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PAUSED
            }
        }

        fun play(context: Context) {
            val controller = getActiveController(context)
            if (controller != null) {
                controller.transportControls.play()
            } else {
                dispatchMediaKey(context.applicationContext, KeyEvent.KEYCODE_MEDIA_PLAY)
            }
        }

        fun pause(context: Context) {
            getActiveController(context)?.transportControls?.pause()
        }

        fun stop(context: Context) {
            val controller = getActiveController(context) ?: return
            val actions = controller.playbackState?.actions ?: 0L
            if ((actions and PlaybackState.ACTION_STOP) != 0L) {
                controller.transportControls.stop()
            } else {
                controller.transportControls.pause()
            }
        }

        fun seekTo(context: Context, positionMs: Long) {
            getActiveController(context)?.transportControls?.seekTo(positionMs.coerceAtLeast(0L))
        }

        fun togglePlayPause(context: Context) {
            val controller = getActiveController(context)
            if (controller == null) {
                dispatchMediaKey(context.applicationContext, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                return
            }
            val state = controller.playbackState?.state
            if (state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_BUFFERING) {
                controller.transportControls.pause()
            } else {
                controller.transportControls.play()
            }
        }

        fun skipToNext(context: Context) {
            getActiveController(context)?.transportControls?.skipToNext()
        }

        fun skipToPrevious(context: Context) {
            getActiveController(context)?.transportControls?.skipToPrevious()
        }

        fun selectAndPlayApp(context: Context, packageName: String, autoPlay: Boolean = true): Boolean {
            val appContext = context.applicationContext
            val controllers = getAllActiveControllers(appContext)
            val existing = controllers.firstOrNull { it.packageName == packageName }
            if (existing != null) {
                for (other in controllers) {
                    if (other.packageName != packageName) {
                        val st = other.playbackState?.state
                        if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                            runCatching { other.transportControls.pause() }
                        }
                    }
                }
                if (autoPlay) {
                    runCatching { existing.transportControls.play() }
                }
                return true
            }

            val launchIntent = appContext.packageManager.getLaunchIntentForPackage(packageName)
                ?: return false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            for (other in controllers) {
                val st = other.playbackState?.state
                if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                    runCatching { other.transportControls.pause() }
                }
            }
            val started = runCatching { appContext.startActivity(launchIntent) }.isSuccess
            if (!started) return false

            if (autoPlay) {
                sourceAutoPlayJob?.cancel()
                sourceAutoPlayJob = artScope.launch {
                    for (waitMs in listOf(900L, 1200L)) {
                        delay(waitMs)
                        val target = getAllActiveControllers(appContext)
                            .firstOrNull { it.packageName == packageName }
                        if (target != null) {
                            val st = target.playbackState?.state
                            if (st != PlaybackState.STATE_PLAYING && st != PlaybackState.STATE_BUFFERING) {
                                runCatching { target.transportControls.play() }
                            }
                            return@launch
                        }
                    }
                    dispatchMediaKey(appContext, KeyEvent.KEYCODE_MEDIA_PLAY)
                }
            }
            return true
        }

        fun openActiveMediaApp(context: Context): Boolean {
            val controller = getActiveController(context)
            val sessionIntent = controller?.sessionActivity
            if (sessionIntent != null) {
                try {
                    sessionIntent.send()
                    return true
                } catch (_: Exception) {
                }
            }
            val pkg = controller?.packageName ?: _mediaState.value.packageName ?: return false
            val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return try {
                context.startActivity(launchIntent)
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun dispatchMediaKey(context: Context, keyCode: Int) {
            val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val now = SystemClock.uptimeMillis()
            runCatching {
                audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0))
                audioManager.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0))
            }
        }

        private fun getAllActiveControllers(context: Context): List<MediaController> {
            if (!isNotificationListenerEnabled(context)) return emptyList()
            val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return emptyList()
            val component = ComponentName(context, DeskMediaListenerService::class.java)
            return try {
                manager.getActiveSessions(component).orEmpty()
            } catch (_: SecurityException) {
                emptyList()
            }
        }

        private fun getActiveController(context: Context): MediaController? {
            instance?.observedController?.let { return it }
            val list = getAllActiveControllers(context)
            return list.firstOrNull {
                val st = it.playbackState?.state
                st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
            } ?: list.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED }
        }
    }
}
