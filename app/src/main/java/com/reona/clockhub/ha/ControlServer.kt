package com.reona.clockhub.ha

import android.content.Context
import android.net.ConnectivityManager
import com.reona.clockhub.ble.BleAdvertiseSpec
import com.reona.clockhub.ble.BleLinkManager
import com.reona.clockhub.ble.BlePayloadTemplate
import com.reona.clockhub.model.AmbientLightState
import com.reona.clockhub.model.PhoneBatterySnapshot
import com.reona.clockhub.model.ScreenBanner
import com.reona.clockhub.model.ScreenStatusSnapshot
import com.reona.clockhub.model.SensorState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

/**
 * Tiny inbound HTTP endpoint so Home Assistant can pull a status snapshot and drive the local media
 * transport and media-stream volume (`rest_command` → play/pause/next/previous/volume).
 *
 * Deliberately hand-rolled over ServerSocket: the project keeps a strict dependency whitelist, and
 * a handful of GET/POST routes need nothing more than that. Requests are serialized on one thread,
 * every route requires the locally generated pairing token, and comparisons are constant-time.
 *
 * Android specifics live behind [MediaBridge], [AudioBridge] and [BleAdvertiseBridge] so the HTTP layer
 * stays testable on the JVM.
 */
class ControlServer(
    private val sensorProvider: () -> SensorState,
    private val ambientLightProvider: () -> AmbientLightState,
    private val media: MediaBridge,
    private val audio: AudioBridge,
    private val bleAdvertiser: BleAdvertiseBridge,
    private val ble: BleBridge,
    private val audioProfiles: AudioProfileBridge,
    private val tokenProvider: () -> String,
    private val phoneBatteryProvider: () -> PhoneBatterySnapshot = { PhoneBatterySnapshot() },
    private val screen: ScreenBridge? = null
) {

    data class MediaSource(
        val id: String,
        val name: String
    )

    data class MediaArtwork(
        val bytes: ByteArray,
        val contentType: String = "image/jpeg",
        val hash: String
    )

    data class MediaSnapshot(
        val available: Boolean,
        val playing: Boolean,
        val title: String,
        val artist: String,
        val app: String?,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val positionUpdatedAtMs: Long = 0L,
        val artworkHash: String? = null,
        val sources: List<MediaSource> = emptyList()
    )

    /** Media-stream volume in platform steps; [max] is the device's index ceiling. */
    data class AudioSnapshot(
        val volume: Int,
        val max: Int,
        val muted: Boolean
    ) {
        /** 0–100 of the stream ceiling, the unit both HA and the settings UI speak. */
        val percent: Int
            get() = (volume * 100f / max.coerceAtLeast(1)).roundToInt().coerceIn(0, 100)
    }

    interface MediaBridge {
        fun playPause()
        fun play() = playPause()
        fun pause() = playPause()
        fun stop() = pause()
        fun next()
        fun previous()
        fun seekTo(positionMs: Long) {}
        fun selectSource(source: String, autoPlay: Boolean = true): Boolean = false
        fun artwork(): MediaArtwork? = null
        fun snapshot(): MediaSnapshot
        fun notificationAccessEnabled(): Boolean
    }

    interface AudioBridge {
        fun audioSnapshot(): AudioSnapshot

        /** Applies a 0–100 percentage of the stream ceiling. */
        fun setVolumePercent(percent: Int): AudioSnapshot

        /** Applies a relative one-step (or n-step) change, clamped by the platform. */
        fun stepVolume(delta: Int): AudioSnapshot
    }

    /** Generic BLE advertising bridge; see [com.reona.clockhub.ble.BleAdvertiser]. */
    interface BleAdvertiseBridge {
        fun advertise(request: BleAdvertiseSpec.Request): BleAdvertiseSpec.Result
    }

    /** A held GATT link; [connectedAtMs] is wall-clock so HA can report link age. */
    data class LinkSnapshot(
        val mac: String,
        val name: String?,
        val connectedAtMs: Long
    )

    /** A device already bonded to the phone, i.e. the only targets [BleBridge.connect] accepts. */
    data class PairedSnapshot(
        val mac: String,
        val name: String?,
        val type: String,
        val bondState: String,
        val linked: Boolean
    )

    data class LinkResult(
        val ok: Boolean,
        val error: String? = null,
        val link: LinkSnapshot? = null,
        val status: Int? = null
    )

    /**
     * Link-layer only: open and hold a GATT client, or close it. No characteristic is read or
     * written, so no vendor protocol sits behind this seam.
     */
    interface BleBridge {
        fun connect(mac: String, timeoutMs: Int): LinkResult
        fun disconnect(mac: String): LinkResult
        fun links(): List<LinkSnapshot>
        fun paired(): List<PairedSnapshot>
    }

    data class AudioProfilesResult(
        val ok: Boolean,
        val mask: Int? = null,
        val error: String? = null,
        val detail: String? = null
    )

    /**
     * Releases the classic-audio profiles so another device can take a paired speaker over, while
     * GATT/LE keeps running; see [com.reona.clockhub.ble.BluetoothAudioProfiles].
     */
    interface AudioProfileBridge {
        fun setAudioReleased(released: Boolean): AudioProfilesResult
        fun audioProfileMask(): Int
        fun secureSettingsGranted(): Boolean
    }

    /** Remote screen controls (deep sleep, night override, brightness, transient banner). */
    interface ScreenBridge {
        fun screenStatus(): ScreenStatusSnapshot
        fun setSleepOverride(sleep: Boolean?): ScreenStatusSnapshot
        fun setNightOverride(night: Boolean?): ScreenStatusSnapshot
        fun setBrightnessPercent(percent: Int?): ScreenStatusSnapshot
        fun showNotification(title: String, message: String, durationMs: Int): ScreenBanner
    }

    data class Status(
        val running: Boolean = false,
        val port: Int = 0,
        val lastError: String? = null,
        val lastAction: String? = null,
        val lastActionAtMs: Long = 0L
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    @Volatile
    private var running = false

    private var serverSocket: ServerSocket? = null
    private var thread: Thread? = null
    private var workerPool: ExecutorService? = null
    private var startedAtMs = 0L

    /** Starts, stops, or rebinds the server to match the current settings. */
    @Synchronized
    fun apply(enabled: Boolean, port: Int) {
        if (!enabled) {
            stop()
            return
        }
        if (running && _status.value.port == port) return
        stop()
        start(port)
    }

    @Synchronized
    private fun start(port: Int) {
        if (port !in 1024..65535) {
            _status.value = Status(running = false, port = port, lastError = "端口需在 1024–65535 之间")
            return
        }
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", port), BACKLOG)
            }
        } catch (e: Exception) {
            _status.value = Status(
                running = false,
                port = port,
                lastError = "端口 $port 无法监听：${e.message ?: e.javaClass.simpleName}"
            )
            return
        }

        serverSocket = socket
        startedAtMs = System.currentTimeMillis()
        running = true
        val workerCounter = AtomicInteger(1)
        val pool = ThreadPoolExecutor(
            WORKER_CORE_THREADS,
            WORKER_MAX_THREADS,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(WORKER_QUEUE_CAPACITY),
            ThreadFactory { runnable ->
                Thread(runnable, "clockhub-ha-worker-${workerCounter.getAndIncrement()}").apply {
                    isDaemon = true
                }
            }
        ).apply { allowCoreThreadTimeOut(true) }
        workerPool = pool
        _status.value = Status(running = true, port = port)
        thread = Thread({ acceptLoop(socket, pool) }, "clockhub-ha-http").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        thread = null
        startedAtMs = 0L
        _status.update { it.copy(running = false) }
    }

    private fun acceptLoop(socket: ServerSocket, pool: ExecutorService) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                if (!running) break else continue
            }
            try {
                pool.execute {
                    try {
                        handle(client)
                    } catch (_: Exception) {
                        // A malformed request must never tear down the listener.
                    } finally {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: RejectedExecutionException) {
                runCatching {
                    respond(client.getOutputStream(), 503, JSONObject().put("ok", false).put("error", "server_busy"))
                }
                runCatching { client.close() }
            }
        }
    }

    private fun handle(client: Socket) {
        client.soTimeout = READ_TIMEOUT_MS
        val input = BufferedInputStream(client.getInputStream())
        val output = client.getOutputStream()

        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            respond(output, 400, JSONObject().put("ok", false).put("error", "bad_request"))
            return
        }
        val method = parts[0].uppercase(Locale.US)
        val target = parts[1]

        val headers = HashMap<String, String>()
        var headerCount = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADERS) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "too_many_headers"))
                return
            }
            val separator = line.indexOf(':')
            if (separator > 0) {
                headers[line.substring(0, separator).trim().lowercase(Locale.US)] =
                    line.substring(separator + 1).trim()
            }
        }

        val path = target.substringBefore('?')
        val query = try {
            parseQuery(target.substringAfter('?', ""))
        } catch (_: IllegalArgumentException) {
            respond(output, 400, JSONObject().put("ok", false).put("error", "bad_query"))
            return
        }
        val rawContentLengthHeader = headers["content-length"]
        val contentLength = if (rawContentLengthHeader != null) {
            val parsed = rawContentLengthHeader.toIntOrNull()
            if (parsed == null || parsed < 0) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_content_length"))
                return
            }
            if (parsed > MAX_BODY_CHARS) {
                respond(output, 413, JSONObject().put("ok", false).put("error", "payload_too_large"))
                return
            }
            parsed
        } else {
            0
        }
        val body = if (contentLength > 0) readBody(input, contentLength) else ""
        val suppliedToken = headers["x-clockhub-token"]
            ?: headers["authorization"]?.removePrefix("Bearer ")?.trim()
            ?: query["token"]

        if (!tokenMatches(suppliedToken)) {
            respond(
                output,
                401,
                JSONObject().put("ok", false).put("error", "unauthorized")
            )
            return
        }

        when {
            method == "GET" && path == "/api/clockhub/ping" ->
                respond(output, 200, JSONObject().put("ok", true).put("name", "ClockHub"))

            method == "GET" && path == "/api/clockhub/status" ->
                respond(output, 200, statusPayload())

            (method == "POST" || method == "GET") && path.startsWith(MEDIA_PREFIX) -> {
                val action = path.removePrefix(MEDIA_PREFIX)
                handleMediaAction(output, method, action, query, body)
            }

            (method == "POST" || method == "GET") && path == VOLUME_PATH ->
                handleVolume(output, query)

            (method == "POST" || method == "GET") && path == BLE_ADVERTISE_PATH ->
                handleBleAdvertise(output, query, body)

            method == "GET" && path == BLE_LINKS_PATH ->
                handleBleLinks(output, query)

            method == "GET" && path == BLE_PAIRED_PATH ->
                handleBlePaired(output)

            method == "POST" && path == BLE_CONNECT_PATH ->
                handleBleConnect(output, query)

            method == "POST" && path == BLE_DISCONNECT_PATH ->
                handleBleDisconnect(output, query)

            method == "POST" && path == BT_AUDIO_PATH ->
                handleBluetoothAudio(output, query)

            method == "POST" && path == SCREEN_SLEEP_PATH ->
                handleScreenSleep(output, query)

            method == "POST" && path == SCREEN_NIGHT_PATH ->
                handleScreenNight(output, query)

            (method == "POST" || method == "GET") && path == SCREEN_BRIGHTNESS_PATH ->
                handleScreenBrightness(output, query)

            method == "POST" && path == SCREEN_NOTIFY_PATH ->
                handleScreenNotify(output, query, body)

            else -> respond(
                output,
                404,
                JSONObject().put("ok", false).put("error", "not_found")
            )
        }
    }

    private fun handleMediaAction(
        output: OutputStream,
        method: String,
        action: String,
        query: Map<String, String>,
        body: String
    ) {
        if (action == "artwork") {
            if (method != "GET") {
                respond(output, 404, JSONObject().put("ok", false).put("error", "not_found"))
                return
            }
            val art = media.artwork()
            if (art == null) {
                respond(output, 404, JSONObject().put("ok", false).put("error", "no_artwork"))
            } else {
                respondBytes(output, 200, art.contentType, art.bytes, art.hash)
            }
            return
        }

        val label = when (action) {
            "play" -> {
                media.play()
                "play"
            }

            "pause" -> {
                media.pause()
                "pause"
            }

            "stop" -> {
                media.stop()
                "stop"
            }

            "playpause", "play_pause", "toggle" -> {
                media.playPause()
                "play_pause"
            }

            "next" -> {
                media.next()
                "next"
            }

            "previous", "prev" -> {
                media.previous()
                "previous"
            }

            "seek" -> {
                val json = parseOptionalJson(body)
                val rawPos = query["position_ms"]?.trim()
                    ?: query["position"]?.trim()
                    ?: json?.optString("position_ms", "")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: json?.optString("position", "")?.trim()?.takeIf { it.isNotEmpty() }
                val posMs = rawPos?.toDoubleOrNull()?.toLong()
                if (posMs == null || posMs < 0L) {
                    respond(
                        output,
                        400,
                        JSONObject().put("ok", false).put("error", "invalid_position")
                    )
                    return
                }
                media.seekTo(posMs)
                "seek"
            }

            "source" -> {
                val json = parseOptionalJson(body)
                val target = query["source"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: query["app"]?.trim()?.takeIf { it.isNotEmpty() }
                    ?: json?.optString("source", "")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: json?.optString("app", "")?.trim()?.takeIf { it.isNotEmpty() }
                if (target == null) {
                    respond(
                        output,
                        400,
                        JSONObject().put("ok", false).put("error", "missing_source")
                    )
                    return
                }
                val autoPlay = parseQueryBool(query["auto_play"])
                    ?: if (json != null && json.has("auto_play")) json.optBoolean("auto_play", true) else true
                val ok = media.selectSource(target, autoPlay)
                if (!ok) {
                    respond(
                        output,
                        404,
                        JSONObject().put("ok", false).put("error", "source_not_found")
                    )
                    return
                }
                "source"
            }

            else -> {
                respond(
                    output,
                    404,
                    JSONObject().put("ok", false).put("error", "unknown_action")
                )
                return
            }
        }

        _status.update { it.copy(lastAction = label, lastActionAtMs = System.currentTimeMillis()) }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("action", label)
                .put("media", mediaPayload())
        )
    }

    private fun parseOptionalJson(body: String): JSONObject? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { JSONObject(trimmed) }.getOrNull()
    }

    /**
     * `?value=0-100` sets an absolute percentage; `?step=n|up|down` moves a relative number of
     * platform steps. Values live in the query string on purpose: the server never reads bodies.
     */
    private fun handleVolume(output: OutputStream, query: Map<String, String>) {
        val value = query["value"]?.trim()
        val step = query["step"]?.trim()

        val updated: AudioSnapshot = when {
            value != null -> {
                val percent = value.toIntOrNull()
                if (percent == null || percent !in 0..100) {
                    respond(
                        output,
                        400,
                        JSONObject().put("ok", false).put("error", "bad_value").put("expected", "0-100")
                    )
                    return
                }
                audio.setVolumePercent(percent)
            }

            step != null -> {
                // URL 解码会把裸 `+1` 变成 " 1"，所以统一 trim 后再解析。
                val delta = step.toIntOrNull() ?: when (step.lowercase(Locale.US)) {
                    "up", "raise" -> 1
                    "down", "lower" -> -1
                    else -> null
                }
                if (delta == null || delta == 0) {
                    respond(
                        output,
                        400,
                        JSONObject().put("ok", false).put("error", "bad_step").put("expected", "n|up|down")
                    )
                    return
                }
                audio.stepVolume(delta)
            }

            else -> {
                respond(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "missing_value").put("expected", "value|step")
                )
                return
            }
        }

        _status.update {
            it.copy(lastAction = "volume", lastActionAtMs = System.currentTimeMillis())
        }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("action", "volume")
                .put("audio", audioPayload(updated))
        )
    }

    /**
     * Generic BLE advertising endpoint for Home Assistant. Accepts a JSON body on POST or query
     * parameters on GET/POST (`service_uuids` / `service_uuid`, `service_data`, `manufacturer_data`,
     * `duration_ms`, `connectable`, `include_name`, `include_tx_power`, `mode`).
     */
    private fun handleBleAdvertise(
        output: OutputStream,
        query: Map<String, String>,
        body: String
    ) {
        val json = if (body.isNotBlank()) {
            try {
                JSONObject(body)
            } catch (_: Exception) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_json"))
                return
            }
        } else {
            null
        }

        val rawDuration = json?.opt("duration_ms")?.toString()?.takeIf { it != "null" }
            ?: query["duration_ms"]?.trim()
        val durationMs = if (rawDuration.isNullOrEmpty()) {
            BleAdvertiseSpec.DEFAULT_DURATION_MS
        } else {
            val parsed = rawDuration.toIntOrNull()
            if (parsed == null) {
                respond(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "bad_duration")
                        .put(
                            "expected",
                            "${BleAdvertiseSpec.MIN_DURATION_MS}-${BleAdvertiseSpec.MAX_DURATION_MS}"
                        )
                )
                return
            }
            BleAdvertiseSpec.clampDuration(parsed)
        }

        val modeRaw = json?.optString("mode", "")?.takeIf { it.isNotBlank() } ?: query["mode"]
        val mode = BleAdvertiseSpec.Mode.parse(modeRaw) ?: run {
            respond(
                output,
                400,
                JSONObject().put("ok", false).put("error", "bad_mode")
                    .put("expected", "low_power | balanced | low_latency")
            )
            return
        }

        val connectable = when {
            json != null && json.has("connectable") -> json.optBoolean("connectable", true)
            query.containsKey("connectable") -> parseQueryBool(query["connectable"]) ?: run {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_connectable"))
                return
            }
            else -> true
        }
        val includeName = when {
            json != null && json.has("include_name") -> json.optBoolean("include_name", false)
            query.containsKey("include_name") -> parseQueryBool(query["include_name"]) ?: false
            else -> false
        }
        val includeTxPower = when {
            json != null && json.has("include_tx_power") -> json.optBoolean("include_tx_power", false)
            query.containsKey("include_tx_power") -> parseQueryBool(query["include_tx_power"]) ?: false
            else -> false
        }

        val rawMac = json?.optString("mac", "")?.takeIf { it.isNotBlank() }
            ?: query["mac"]?.trim()?.takeIf { it.isNotEmpty() }
        val macHex = if (rawMac != null) {
            BlePayloadTemplate.normalizeMacHex(rawMac) ?: run {
                respond(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "bad_mac")
                        .put("expected", "AA:BB:CC:DD:EE:FF")
                )
                return
            }
        } else {
            null
        }

        fun resolveTemplate(raw: String): String? =
            when (val res = BlePayloadTemplate.resolve(raw, macHex)) {
                is BlePayloadTemplate.ResolveResult.Ok -> res.value
                is BlePayloadTemplate.ResolveResult.Error -> {
                    val errObj = JSONObject().put("ok", false).put("error", res.code)
                    if (res.code == "missing_mac") {
                        errObj.put("expected", "mac=AA:BB:CC:DD:EE:FF")
                    }
                    respond(output, 400, errObj)
                    null
                }
            }

        val serviceUuids = mutableListOf<String>()
        val jsonUuids = json?.optJSONArray("service_uuids")
        if (jsonUuids != null) {
            for (i in 0 until jsonUuids.length()) {
                val resolved = resolveTemplate(jsonUuids.optString(i)) ?: return
                val norm = BleAdvertiseSpec.normalizeUuid(resolved) ?: run {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_uuid"))
                    return
                }
                serviceUuids += norm
            }
        }
        val singleUuid = json?.optString("service_uuid", "")?.takeIf { it.isNotBlank() }
            ?: query["service_uuid"]?.trim()
        if (!singleUuid.isNullOrEmpty()) {
            for (part in singleUuid.split(',')) {
                val resolved = resolveTemplate(part.trim()) ?: return
                val norm = BleAdvertiseSpec.normalizeUuid(resolved) ?: run {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_uuid"))
                    return
                }
                serviceUuids += norm
            }
        }

        val serviceData = mutableListOf<BleAdvertiseSpec.ServiceDataEntry>()
        val jsonServiceData = json?.optJSONArray("service_data")
        if (jsonServiceData != null) {
            for (i in 0 until jsonServiceData.length()) {
                val obj = jsonServiceData.optJSONObject(i) ?: run {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_service_data"))
                    return
                }
                val rawSdUuid = resolveTemplate(obj.optString("uuid")) ?: return
                val uuid = BleAdvertiseSpec.normalizeUuid(rawSdUuid) ?: run {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_service_data_uuid"))
                    return
                }
                val rawHex = obj.optString("hex").ifBlank { obj.optString("data") }
                val hex = resolveTemplate(rawHex) ?: return
                if (BleAdvertiseSpec.parseHexBytes(hex) == null) {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_service_data_hex"))
                    return
                }
                serviceData += BleAdvertiseSpec.ServiceDataEntry(uuid, hex)
            }
        }
        val qSdUuid = query["service_data_uuid"]?.trim()
        val qSdHex = query["service_data"]?.trim()
        if (!qSdUuid.isNullOrEmpty() || !qSdHex.isNullOrEmpty()) {
            val resolvedSdUuid = qSdUuid?.let { resolveTemplate(it) ?: return }
            val uuid = BleAdvertiseSpec.normalizeUuid(resolvedSdUuid) ?: run {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_service_data_uuid"))
                return
            }
            val resolvedSdHex = qSdHex?.let { resolveTemplate(it) ?: return }
            if (BleAdvertiseSpec.parseHexBytes(resolvedSdHex) == null) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_service_data_hex"))
                return
            }
            serviceData += BleAdvertiseSpec.ServiceDataEntry(uuid, resolvedSdHex!!)
        }

        val manufacturerData = mutableListOf<BleAdvertiseSpec.ManufacturerDataEntry>()
        val jsonMfgData = json?.optJSONArray("manufacturer_data")
        if (jsonMfgData != null) {
            for (i in 0 until jsonMfgData.length()) {
                val obj = jsonMfgData.optJSONObject(i) ?: run {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_manufacturer_data"))
                    return
                }
                val id = if (obj.has("id")) obj.optInt("id", -1) else -1
                if (id !in 0..0xFFFF) {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_manufacturer_id"))
                    return
                }
                val rawHex = obj.optString("hex").ifBlank { obj.optString("data") }
                val hex = resolveTemplate(rawHex) ?: return
                if (BleAdvertiseSpec.parseHexBytes(hex) == null) {
                    respond(output, 400, JSONObject().put("ok", false).put("error", "bad_manufacturer_hex"))
                    return
                }
                manufacturerData += BleAdvertiseSpec.ManufacturerDataEntry(id, hex)
            }
        }
        val qMfgId = query["manufacturer_id"]?.trim()
        val qMfgHex = query["manufacturer_data"]?.trim()
        if (!qMfgId.isNullOrEmpty() || !qMfgHex.isNullOrEmpty()) {
            val id = qMfgId?.toIntOrNull()
            if (id == null || id !in 0..0xFFFF) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_manufacturer_id"))
                return
            }
            val resolvedMfgHex = qMfgHex?.let { resolveTemplate(it) ?: return }
            if (BleAdvertiseSpec.parseHexBytes(resolvedMfgHex) == null) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_manufacturer_hex"))
                return
            }
            manufacturerData += BleAdvertiseSpec.ManufacturerDataEntry(id, resolvedMfgHex!!)
        }

        if (serviceUuids.isEmpty() && serviceData.isEmpty() && manufacturerData.isEmpty() && !includeName) {
            respond(output, 400, JSONObject().put("ok", false).put("error", "empty_payload"))
            return
        }

        val request = BleAdvertiseSpec.Request(
            serviceUuids = serviceUuids,
            serviceData = serviceData,
            manufacturerData = manufacturerData,
            durationMs = durationMs,
            connectable = connectable,
            includeDeviceName = includeName,
            includeTxPower = includeTxPower,
            mode = mode
        )
        val result = bleAdvertiser.advertise(request)
        if (!result.ok) {
            respond(
                output,
                advertiseErrorStatus(result.message),
                JSONObject()
                    .put("ok", false)
                    .put("error", result.message)
                    .put("code", result.errorCode ?: JSONObject.NULL)
            )
            return
        }

        _status.update {
            it.copy(lastAction = "ble_advertise", lastActionAtMs = System.currentTimeMillis())
        }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("duration_ms", durationMs)
                .put("connectable", connectable)
                .put("mode", mode.name.lowercase(Locale.US))
                .put("service_uuids", JSONArray(serviceUuids))
                .put("message", result.message)
        )
    }

    /** Permission and radio-state failures get distinct codes so HA logs point at the right cause. */
    private fun advertiseErrorStatus(message: String): Int = when {
        message.startsWith("missing_bluetooth") -> 403
        message in UNAVAILABLE_BLUETOOTH -> 503
        else -> 500
    }

    /**
     * `GET /ble/links` lists every held link; `?mac=` narrows the answer to one device so a HA
     * binary sensor can read a single boolean instead of filtering an array.
     */
    private fun handleBleLinks(output: OutputStream, query: Map<String, String>) {
        val mac = query["mac"]?.trim()?.uppercase(Locale.US)
        if (!mac.isNullOrEmpty()) {
            val link = ble.links().firstOrNull { it.mac == mac }
            respond(
                output,
                200,
                JSONObject()
                    .put("ok", true)
                    .put("mac", mac)
                    .put("linked", link != null)
                    .put("link", link?.let { linkPayload(it) } ?: JSONObject.NULL)
            )
            return
        }

        val array = JSONArray()
        ble.links().forEach { array.put(linkPayload(it)) }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("count", array.length())
                .put("links", array)
        )
    }

    private fun handleBlePaired(output: OutputStream) {
        val array = JSONArray()
        ble.paired().forEach { device ->
            array.put(
                JSONObject()
                    .put("mac", device.mac)
                    .put("name", device.name ?: JSONObject.NULL)
                    .put("type", device.type)
                    .put("bond_state", device.bondState)
                    .put("linked", device.linked)
                    .put("connectable", device.type != "classic")
            )
        }
        respond(
            output,
            200,
            JSONObject().put("ok", true).put("count", array.length()).put("devices", array)
        )
    }

    /** `?timeout_ms=` is clamped rather than rejected, matching the advertise route's semantics. */
    private fun handleBleConnect(output: OutputStream, query: Map<String, String>) {
        val mac = query["mac"]?.trim()
        if (mac.isNullOrEmpty()) {
            respond(
                output,
                400,
                JSONObject().put("ok", false).put("error", "missing_mac")
                    .put("expected", "AA:BB:CC:DD:EE:FF")
            )
            return
        }

        val rawTimeout = query["timeout_ms"]?.trim()
        val timeoutMs = if (rawTimeout.isNullOrEmpty()) {
            BleLinkManager.DEFAULT_TIMEOUT_MS
        } else {
            val parsed = rawTimeout.toIntOrNull()
            if (parsed == null) {
                respond(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "bad_timeout")
                        .put(
                            "expected",
                            "${BleLinkManager.MIN_TIMEOUT_MS}-${BleLinkManager.MAX_TIMEOUT_MS}"
                        )
                )
                return
            }
            parsed.coerceIn(BleLinkManager.MIN_TIMEOUT_MS, BleLinkManager.MAX_TIMEOUT_MS)
        }

        val result = ble.connect(mac, timeoutMs)
        if (!result.ok) {
            respond(
                output,
                bleErrorStatus(result),
                JSONObject()
                    .put("ok", false)
                    .put("error", result.error ?: "connect_failed")
                    .put("code", result.status ?: JSONObject.NULL)
            )
            return
        }

        _status.update {
            it.copy(lastAction = "ble_connect", lastActionAtMs = System.currentTimeMillis())
        }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("action", "ble_connect")
                .put("link", result.link?.let { linkPayload(it) } ?: JSONObject.NULL)
        )
    }

    private fun handleBleDisconnect(output: OutputStream, query: Map<String, String>) {
        val mac = query["mac"]?.trim()
        if (mac.isNullOrEmpty()) {
            respond(
                output,
                400,
                JSONObject().put("ok", false).put("error", "missing_mac")
                    .put("expected", "AA:BB:CC:DD:EE:FF")
            )
            return
        }

        val result = ble.disconnect(mac)
        if (!result.ok) {
            respond(
                output,
                bleErrorStatus(result),
                JSONObject()
                    .put("ok", false)
                    .put("error", result.error ?: "disconnect_failed")
                    .put("code", result.status ?: JSONObject.NULL)
            )
            return
        }

        _status.update {
            it.copy(lastAction = "ble_disconnect", lastActionAtMs = System.currentTimeMillis())
        }
        respond(
            output,
            200,
            JSONObject().put("ok", true).put("action", "ble_disconnect").put("mac", mac.uppercase(Locale.US))
        )
    }

    /**
     * Releases / restores the classic-audio profiles. `release` drops A2DP + HFP so a paired audio
     * device the phone holds becomes free for another host; `restore` writes the mask back to 0 and
     * Android reconnects the last A2DP device on its own. BLE is deliberately out of scope.
     */
    private fun handleBluetoothAudio(output: OutputStream, query: Map<String, String>) {
        val state = query["state"]?.trim()?.lowercase(Locale.US)
        val released = when (state) {
            "release", "off", "1", "true" -> true
            "restore", "on", "0", "false" -> false
            else -> {
                respond(
                    output,
                    400,
                    JSONObject().put("ok", false).put("error", "bad_state")
                        .put("expected", "release|restore")
                )
                return
            }
        }

        val result = audioProfiles.setAudioReleased(released)
        if (!result.ok) {
            respond(
                output,
                audioProfileErrorStatus(result),
                JSONObject()
                    .put("ok", false)
                    .put("error", result.error ?: "audio_profile_failed")
                    .put("detail", result.detail ?: JSONObject.NULL)
            )
            return
        }

        _status.update {
            it.copy(
                lastAction = if (released) "audio_release" else "audio_restore",
                lastActionAtMs = System.currentTimeMillis()
            )
        }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("state", if (released) "release" else "restore")
                .put("profile_mask", result.mask ?: JSONObject.NULL)
        )
    }

    private fun handleScreenSleep(output: OutputStream, query: Map<String, String>) {
        val bridge = screen ?: return respond(
            output,
            503,
            JSONObject().put("ok", false).put("error", "screen_unavailable")
        )
        val raw = query["state"]?.trim()?.lowercase(Locale.US)
        val override = when (raw) {
            "sleep", "on", "true", "1" -> true
            "wake", "off", "false", "0" -> false
            "auto", "" , null -> if (query.containsKey("state") && raw != "auto") {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_state")
                    .put("expected", "sleep|wake|auto"))
                return
            } else {
                null
            }
            else -> {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_state")
                    .put("expected", "sleep|wake|auto"))
                return
            }
        }
        val status = bridge.setSleepOverride(override)
        _status.update { it.copy(lastAction = "screen_sleep", lastActionAtMs = System.currentTimeMillis()) }
        respond(output, 200, JSONObject().put("ok", true).put("screen", screenPayload(status)))
    }

    private fun handleScreenNight(output: OutputStream, query: Map<String, String>) {
        val bridge = screen ?: return respond(
            output,
            503,
            JSONObject().put("ok", false).put("error", "screen_unavailable")
        )
        val raw = query["state"]?.trim()?.lowercase(Locale.US)
        val override = when (raw) {
            "on", "true", "1", "night" -> true
            "off", "false", "0", "day" -> false
            "auto", null -> null
            else -> {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_state")
                    .put("expected", "on|off|auto"))
                return
            }
        }
        val status = bridge.setNightOverride(override)
        _status.update { it.copy(lastAction = "screen_night", lastActionAtMs = System.currentTimeMillis()) }
        respond(output, 200, JSONObject().put("ok", true).put("screen", screenPayload(status)))
    }

    private fun handleScreenBrightness(output: OutputStream, query: Map<String, String>) {
        val bridge = screen ?: return respond(
            output,
            503,
            JSONObject().put("ok", false).put("error", "screen_unavailable")
        )
        val raw = query["value"]?.trim()?.lowercase(Locale.US)
        if (raw.isNullOrEmpty()) {
            respond(output, 400, JSONObject().put("ok", false).put("error", "missing_value")
                .put("expected", "1-100|auto"))
            return
        }
        val percent = if (raw == "auto" || raw == "reset") {
            null
        } else {
            val parsed = raw.toIntOrNull()
            if (parsed == null || parsed !in 1..100) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_value")
                    .put("expected", "1-100|auto"))
                return
            }
            parsed
        }
        val status = bridge.setBrightnessPercent(percent)
        _status.update {
            it.copy(lastAction = "screen_brightness", lastActionAtMs = System.currentTimeMillis())
        }
        respond(output, 200, JSONObject().put("ok", true).put("screen", screenPayload(status)))
    }

    private fun handleScreenNotify(
        output: OutputStream,
        query: Map<String, String>,
        body: String
    ) {
        val bridge = screen ?: return respond(
            output,
            503,
            JSONObject().put("ok", false).put("error", "screen_unavailable")
        )
        val json = if (body.isNotBlank()) {
            try {
                JSONObject(body)
            } catch (_: Exception) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_json"))
                return
            }
        } else {
            null
        }
        val title = (json?.optString("title", "")?.takeIf { it.isNotBlank() }
            ?: query["title"]?.trim().orEmpty()).take(80)
        val message = (json?.optString("message", "")?.takeIf { it.isNotBlank() }
            ?: query["message"]?.trim().orEmpty()).take(240)
        if (title.isEmpty() && message.isEmpty()) {
            respond(output, 400, JSONObject().put("ok", false).put("error", "missing_message"))
            return
        }
        val rawDuration = json?.opt("duration_ms")?.toString()?.takeIf { it != "null" }
            ?: query["duration_ms"]?.trim()
        val durationMs = if (rawDuration.isNullOrEmpty()) {
            DEFAULT_NOTIFY_DURATION_MS
        } else {
            val parsed = rawDuration.toIntOrNull()
            if (parsed == null) {
                respond(output, 400, JSONObject().put("ok", false).put("error", "bad_duration"))
                return
            }
            parsed.coerceIn(MIN_NOTIFY_DURATION_MS, MAX_NOTIFY_DURATION_MS)
        }
        val banner = bridge.showNotification(title, message, durationMs)
        _status.update {
            it.copy(lastAction = "screen_notify", lastActionAtMs = System.currentTimeMillis())
        }
        respond(
            output,
            200,
            JSONObject()
                .put("ok", true)
                .put("id", banner.id)
                .put("title", banner.title)
                .put("message", banner.message)
                .put("duration_ms", durationMs)
        )
    }

    private fun linkPayload(link: LinkSnapshot): JSONObject = JSONObject()
        .put("mac", link.mac)
        .put("name", link.name ?: JSONObject.NULL)
        .put("age_seconds", ((System.currentTimeMillis() - link.connectedAtMs) / 1000).coerceAtLeast(0))

    /**
     * `bad_mac` / classic devices are caller mistakes, `not_bonded` is a wrong target, and the
     * radio states repeat the advertise route so HA can key on the status code.
     */
    private fun bleErrorStatus(result: LinkResult): Int = when (result.error) {
        "bad_mac", "classic_not_supported" -> 400
        "missing_bluetooth_connect_permission", "missing_bluetooth_permission" -> 403
        "not_bonded" -> 404
        "too_many_links" -> 409
        "bluetooth_disabled", "bluetooth_adapter_null", "bluetooth_service_unavailable" -> 503
        else -> 500
    }

    /** Missing root is a configuration error (403); anything else is the command failing. */
    private fun audioProfileErrorStatus(result: AudioProfilesResult): Int = when (result.error) {
        "root_unavailable", "root_denied" -> 403
        else -> 500
    }

    private fun statusPayload(): JSONObject {
        val sensor = sensorProvider()
        val light = ambientLightProvider()
        val now = System.currentTimeMillis()
        val sensorJson = JSONObject()
            .put("mac", sensor.macAddress ?: JSONObject.NULL)
            .put("name", sensor.deviceName ?: JSONObject.NULL)
            .put("temperature", sensor.temperatureC ?: JSONObject.NULL)
            .put("humidity", sensor.humidityPercent ?: JSONObject.NULL)
            .put("battery", sensor.batteryPercent ?: JSONObject.NULL)
            .put("rssi", sensor.rssi ?: JSONObject.NULL)
            .put("online", sensor.isOnline(now))
            .put(
                "age_seconds",
                if (sensor.lastPacketTimeMs > 0L) (now - sensor.lastPacketTimeMs) / 1000 else JSONObject.NULL
            )

        val root = JSONObject()
            .put("ok", true)
            .put("sensor", sensorJson)
            .put("light", lightPayload(light, now))
            .put("media", mediaPayload())
            .put("audio", audioPayload())
            .put("phone_battery", phoneBatteryPayload(phoneBatteryProvider()))
            .put("ble", JSONObject().put("links", ble.links().size))
            .put("bluetooth", bluetoothPayload())
            .put("notification_access", media.notificationAccessEnabled())
            .put("uptime_seconds", if (startedAtMs > 0L) (now - startedAtMs) / 1000 else 0)
        screen?.let { root.put("screen", screenPayload(it.screenStatus())) }
        return root
    }

    private fun phoneBatteryPayload(battery: PhoneBatterySnapshot): JSONObject = JSONObject()
        .put("percent", battery.percent ?: JSONObject.NULL)
        .put("temperature", battery.temperatureC ?: JSONObject.NULL)
        .put("charging", battery.charging)
        .put("plugged", battery.plugged)

    private fun screenPayload(s: ScreenStatusSnapshot): JSONObject = JSONObject()
        .put("deep_sleep", s.deepSleep)
        .put("night_mode", s.nightMode)
        .put("brightness_percent", s.brightnessPercent)
        .put("sleep_override", s.sleepOverride ?: JSONObject.NULL)
        .put("night_override", s.nightOverride ?: JSONObject.NULL)

    /**
     * The phone's own ambient-light sensor, kept separate from [sensor] (which is the BLE
     * thermometer) so `lux` is never mistaken for a reading of that device. `available` is false
     * on hardware without a light sensor; `lux` stays null until the first sample arrives.
     */
    private fun lightPayload(light: AmbientLightState, now: Long): JSONObject = JSONObject()
        .put("available", light.available)
        .put("lux", light.lux ?: JSONObject.NULL)
        .put("raw_lux", light.rawLux ?: JSONObject.NULL)
        .put(
            "age_seconds",
            if (light.atMs > 0L) ((now - light.atMs) / 1000).coerceAtLeast(0) else JSONObject.NULL
        )

    /** `audio_released` is the cheap state a HA binary sensor can watch. */
    private fun bluetoothPayload(): JSONObject {
        val mask = audioProfiles.audioProfileMask()
        return JSONObject()
            .put("audio_mask", mask)
            .put("audio_released", mask != 0)
            .put("secure_settings", audioProfiles.secureSettingsGranted())
    }

    private fun audioPayload(snapshot: AudioSnapshot = audio.audioSnapshot()): JSONObject = JSONObject()
        .put("volume", snapshot.volume)
        .put("max", snapshot.max.coerceAtLeast(1))
        .put("percent", snapshot.percent)
        .put("muted", snapshot.muted || snapshot.volume == 0)

    private fun mediaPayload(): JSONObject {
        val snapshot = media.snapshot()
        val sources = JSONArray()
        for (src in snapshot.sources) {
            sources.put(JSONObject().put("id", src.id).put("name", src.name))
        }
        return JSONObject()
            .put("available", snapshot.available)
            .put("playing", snapshot.playing)
            .put("title", snapshot.title)
            .put("artist", snapshot.artist)
            .put("app", snapshot.app ?: JSONObject.NULL)
            .put("duration_ms", snapshot.durationMs)
            .put("position_ms", snapshot.positionMs)
            .put("position_updated_at_ms", snapshot.positionUpdatedAtMs)
            .put("artwork_hash", snapshot.artworkHash ?: JSONObject.NULL)
            .put("sources", sources)
    }

    private fun tokenMatches(candidate: String?): Boolean {
        if (candidate.isNullOrEmpty()) return false
        val expected = tokenProvider()
        if (expected.isEmpty()) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            candidate.toByteArray(Charsets.UTF_8)
        )
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        return raw.split('&').mapNotNull { pair ->
            if (pair.isEmpty()) return@mapNotNull null
            val key = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val value = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
            key to value
        }.toMap()
    }

    /** Bounded line reader: a peer cannot make the listener buffer an unbounded header line. */
    private fun readLine(input: InputStream): String? {
        val bytes = java.io.ByteArrayOutputStream(64)
        while (true) {
            val b = input.read()
            if (b == -1) return if (bytes.size() == 0) null else bytes.toString("UTF-8")
            if (b == '\n'.code) return bytes.toString("UTF-8").trimEnd('\r')
            if (bytes.size() >= MAX_LINE_CHARS) return null
            bytes.write(b)
        }
    }

    private fun readBody(input: InputStream, contentLength: Int): String {
        val buf = ByteArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = input.read(buf, offset, contentLength - offset)
            if (read <= 0) break
            offset += read
        }
        return String(buf, 0, offset, Charsets.UTF_8)
    }

    private fun parseQueryBool(raw: String?): Boolean? = when (raw?.trim()?.lowercase(Locale.US)) {
        "true", "1", "yes", "on" -> true
        "false", "0", "no", "off" -> false
        else -> null
    }

    private fun respond(output: OutputStream, code: Int, body: JSONObject) {
        val payload = body.toString().toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code ${statusText(code)}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${payload.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.flush()
        } catch (_: Exception) {
        }
    }

    private fun respondBytes(
        output: OutputStream,
        code: Int,
        contentType: String,
        payload: ByteArray,
        etag: String? = null
    ) {
        val header = buildString {
            append("HTTP/1.1 $code ${statusText(code)}\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${payload.size}\r\n")
            if (!etag.isNullOrBlank()) {
                append("ETag: \"$etag\"\r\n")
            }
            append("Cache-Control: no-store\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.write(payload)
            output.flush()
        } catch (_: Exception) {
        }
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        const val DEFAULT_PORT = 8765

        private const val BACKLOG = 8
        private const val WORKER_CORE_THREADS = 2
        private const val WORKER_MAX_THREADS = 4
        private const val WORKER_QUEUE_CAPACITY = 16
        private const val MAX_HEADERS = 64
        private const val READ_TIMEOUT_MS = 4_000
        private const val MAX_LINE_CHARS = 2_048
        private const val MAX_BODY_CHARS = 16_384
        private const val MEDIA_PREFIX = "/api/clockhub/media/"
        private const val VOLUME_PATH = "/api/clockhub/volume"
        private const val BLE_ADVERTISE_PATH = "/api/clockhub/ble/advertise"
        private const val BLE_LINKS_PATH = "/api/clockhub/ble/links"
        private const val BLE_PAIRED_PATH = "/api/clockhub/ble/paired"
        private const val BLE_CONNECT_PATH = "/api/clockhub/ble/connect"
        private const val BLE_DISCONNECT_PATH = "/api/clockhub/ble/disconnect"
        private const val BT_AUDIO_PATH = "/api/clockhub/bluetooth/audio"
        private const val SCREEN_SLEEP_PATH = "/api/clockhub/screen/sleep"
        private const val SCREEN_NIGHT_PATH = "/api/clockhub/screen/night"
        private const val SCREEN_BRIGHTNESS_PATH = "/api/clockhub/screen/brightness"
        private const val SCREEN_NOTIFY_PATH = "/api/clockhub/screen/notify"
        private const val MIN_NOTIFY_DURATION_MS = 1_000
        private const val MAX_NOTIFY_DURATION_MS = 30_000
        private const val DEFAULT_NOTIFY_DURATION_MS = 8_000

        /** Radio-side failures the caller can fix (permission, Bluetooth switch, hardware). */
        private val UNAVAILABLE_BLUETOOTH = setOf(
            "bluetooth_disabled",
            "bluetooth_adapter_null",
            "bluetooth_service_unavailable",
            "ble_advertiser_unsupported"
        )

        /** Best-effort LAN IPv4 so the settings screen can show a ready-to-paste URL. */
        fun localIpv4Address(context: Context): String? {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork
            if (cm != null && network != null) {
                val address = cm.getLinkProperties(network)
                    ?.linkAddresses
                    ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }
                    ?.address
                    ?.hostAddress
                if (!address.isNullOrBlank()) return address
            }
            return runCatching {
                NetworkInterface.getNetworkInterfaces().toList().asSequence()
                    .filter { it.isUp && !it.isLoopback }
                    .flatMap { it.inetAddresses.toList().asSequence() }
                    .filterIsInstance<Inet4Address>()
                    .mapNotNull { it.hostAddress }
                    .firstOrNull { !it.startsWith("127.") }
            }.getOrNull()
        }
    }
}
