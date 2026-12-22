package com.reona.clockhub.ha

import com.reona.clockhub.ble.BleAdvertiseSpec
import com.reona.clockhub.model.AmbientLightState
import com.reona.clockhub.model.PhoneBatterySnapshot
import com.reona.clockhub.model.ScreenBanner
import com.reona.clockhub.model.ScreenStatusSnapshot
import com.reona.clockhub.model.SensorState
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import kotlin.math.roundToInt

/**
 * Exercises the real socket, routing, token gate, and JSON payloads of [ControlServer]
 * with a fake media bridge, so the inbound HA path is verified without a device.
 */
class ControlServerTest {

    private lateinit var server: ControlServer
    private var port = 0
    private var playPauseCalls = 0
    private var playCalls = 0
    private var pauseCalls = 0
    private var stopCalls = 0
    private var nextCalls = 0
    private var previousCalls = 0
    private var lastSeekMs = -1L
    private var lastSelectedSource: Pair<String, Boolean>? = null
    private var fakeArtwork: ControlServer.MediaArtwork? = ControlServer.MediaArtwork(
        bytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()),
        contentType = "image/jpeg",
        hash = "deadbeef01234567"
    )
    private var volumeIndex = 4
    private val volumeMax = 15
    private var advertiseCalls = 0
    private var lastAdvertiseRequest: BleAdvertiseSpec.Request? = null
    private var advertiseFailure: String? = null
    private var connectCalls = 0
    private var connectFailure: String? = null
    private val linkedMacs = linkedSetOf<String>()
    private var audioMask = 0
    private var audioCalls = 0
    private var audioFailure: String? = null
    private var screenStatusState = ScreenStatusSnapshot(brightnessPercent = 35)
    private var lastBanner: ScreenBanner? = null

    private val sensorState = SensorState(
        macAddress = "AA:BB:CC:DD:EE:FF",
        deviceName = "TH_SENSOR",
        rssi = -61,
        temperatureC = 23.45,
        humidityPercent = 56.7,
        batteryPercent = 87,
        lastPacketTimeMs = System.currentTimeMillis()
    )

    private val lightState = AmbientLightState(
        available = true,
        lux = 42.6f,
        rawLux = 40f,
        atMs = System.currentTimeMillis()
    )

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        val media = object : ControlServer.MediaBridge {
            override fun playPause() {
                playPauseCalls++
            }

            override fun play() {
                playCalls++
            }

            override fun pause() {
                pauseCalls++
            }

            override fun stop() {
                stopCalls++
            }

            override fun next() {
                nextCalls++
            }

            override fun previous() {
                previousCalls++
            }

            override fun seekTo(positionMs: Long) {
                lastSeekMs = positionMs
            }

            override fun selectSource(source: String, autoPlay: Boolean): Boolean {
                if (source == "unknown.app") return false
                lastSelectedSource = source to autoPlay
                return true
            }

            override fun artwork(): ControlServer.MediaArtwork? = fakeArtwork

            override fun snapshot() = ControlServer.MediaSnapshot(
                available = true,
                playing = true,
                title = "Don't say \"lazy\"",
                artist = "平沢唯",
                app = "com.spotify.music",
                durationMs = 240_000L,
                positionMs = 45_000L,
                positionUpdatedAtMs = 1_700_000_000_000L,
                artworkHash = fakeArtwork?.hash,
                sources = listOf(
                    ControlServer.MediaSource("com.netease.cloudmusic", "网易云音乐"),
                    ControlServer.MediaSource("com.tencent.qqmusic", "QQ音乐")
                )
            )

            override fun notificationAccessEnabled() = true
        }
        val audio = object : ControlServer.AudioBridge {
            override fun audioSnapshot() = ControlServer.AudioSnapshot(
                volume = volumeIndex,
                max = volumeMax,
                muted = volumeIndex == 0
            )

            override fun setVolumePercent(percent: Int): ControlServer.AudioSnapshot {
                volumeIndex = (percent.coerceIn(0, 100) * volumeMax / 100f)
                    .roundToInt()
                    .coerceIn(0, volumeMax)
                return audioSnapshot()
            }

            override fun stepVolume(delta: Int): ControlServer.AudioSnapshot {
                volumeIndex = (volumeIndex + delta).coerceIn(0, volumeMax)
                return audioSnapshot()
            }
        }
        val bleAdvertiser = object : ControlServer.BleAdvertiseBridge {
            override fun advertise(request: BleAdvertiseSpec.Request): BleAdvertiseSpec.Result {
                advertiseCalls++
                lastAdvertiseRequest = request
                return advertiseFailure
                    ?.let { BleAdvertiseSpec.Result(false, it, 3) }
                    ?: BleAdvertiseSpec.Result(true, "advertising_started")
            }
        }
        val ble = object : ControlServer.BleBridge {
            override fun connect(mac: String, timeoutMs: Int): ControlServer.LinkResult {
                connectCalls++
                connectFailure?.let { return ControlServer.LinkResult(false, it, status = 133) }
                val normalized = mac.uppercase()
                linkedMacs += normalized
                return ControlServer.LinkResult(
                    ok = true,
                    link = ControlServer.LinkSnapshot(normalized, "Desk Speaker", 1_000L)
                )
            }

            override fun disconnect(mac: String): ControlServer.LinkResult {
                linkedMacs.remove(mac.uppercase())
                return ControlServer.LinkResult(true)
            }

            override fun links(): List<ControlServer.LinkSnapshot> =
                linkedMacs.map { ControlServer.LinkSnapshot(it, "Desk Speaker", 1_000L) }

            override fun paired(): List<ControlServer.PairedSnapshot> = listOf(
                ControlServer.PairedSnapshot(
                    mac = "AA:BB:CC:DD:EE:FF",
                    name = "Desk Speaker",
                    type = "le",
                    bondState = "bonded",
                    linked = "AA:BB:CC:DD:EE:FF" in linkedMacs
                ),
                ControlServer.PairedSnapshot(
                    mac = "11:22:33:44:55:66",
                    name = "Old Headset",
                    type = "classic",
                    bondState = "bonded",
                    linked = false
                )
            )
        }
        val audioProfiles = object : ControlServer.AudioProfileBridge {
            override fun setAudioReleased(released: Boolean): ControlServer.AudioProfilesResult {
                audioCalls++
                audioFailure?.let {
                    return ControlServer.AudioProfilesResult(false, audioMask, it)
                }
                audioMask = if (released) 6 else 0
                return ControlServer.AudioProfilesResult(true, audioMask)
            }

            override fun audioProfileMask(): Int = audioMask

            override fun secureSettingsGranted(): Boolean = audioFailure == null
        }
        val screenBridge = object : ControlServer.ScreenBridge {
            override fun screenStatus(): ScreenStatusSnapshot = screenStatusState

            override fun setSleepOverride(sleep: Boolean?): ScreenStatusSnapshot {
                screenStatusState = screenStatusState.copy(
                    deepSleep = sleep ?: false,
                    sleepOverride = sleep
                )
                return screenStatusState
            }

            override fun setNightOverride(night: Boolean?): ScreenStatusSnapshot {
                screenStatusState = screenStatusState.copy(
                    nightMode = night ?: false,
                    nightOverride = night
                )
                return screenStatusState
            }

            override fun setBrightnessPercent(percent: Int?): ScreenStatusSnapshot {
                screenStatusState = screenStatusState.copy(brightnessPercent = percent ?: 35)
                return screenStatusState
            }

            override fun showNotification(
                title: String,
                message: String,
                durationMs: Int
            ): ScreenBanner = ScreenBanner(
                id = 123L,
                title = title,
                message = message,
                expiresAtMs = 999_999L
            ).also { lastBanner = it }
        }
        server = ControlServer(
            sensorProvider = { sensorState },
            ambientLightProvider = { lightState },
            media = media,
            audio = audio,
            bleAdvertiser = bleAdvertiser,
            ble = ble,
            audioProfiles = audioProfiles,
            tokenProvider = { "pair-token" },
            phoneBatteryProvider = {
                PhoneBatterySnapshot(
                    percent = 80,
                    temperatureC = 25.4,
                    charging = true,
                    plugged = 2
                )
            },
            screen = screenBridge
        )
        server.apply(true, port)
    }

    @After
    fun tearDown() {
        server.stop()
    }

    @Test
    fun requestWithoutTokenIsRejected() {
        val (code, body) = call("/api/clockhub/status", token = null)
        assertEquals(401, code)
        assertTrue(body.contains("unauthorized"))
    }

    @Test
    fun wrongTokenIsRejected() {
        val (code, _) = call("/api/clockhub/status", token = "not-the-token")
        assertEquals(401, code)
    }

    @Test
    fun queryTokenIsAccepted() {
        val (code, body) = call("/api/clockhub/ping?token=pair-token", token = null)
        assertEquals(200, code)
        assertTrue(JSONObject(body).getBoolean("ok"))
    }

    @Test
    fun statusReportsSensorAndMediaSnapshot() {
        val (code, body) = call("/api/clockhub/status")
        assertEquals(200, code)

        val json = JSONObject(body)
        val sensor = json.getJSONObject("sensor")
        assertEquals(23.45, sensor.getDouble("temperature"), 0.001)
        assertEquals(56.7, sensor.getDouble("humidity"), 0.001)
        assertEquals(87, sensor.getInt("battery"))
        assertEquals(-61, sensor.getInt("rssi"))
        assertTrue(sensor.getBoolean("online"))

        val media = json.getJSONObject("media")
        assertTrue(media.getBoolean("playing"))
        assertEquals("Don't say \"lazy\"", media.getString("title"))
        assertEquals("com.spotify.music", media.getString("app"))
        assertTrue(json.getBoolean("notification_access"))
    }

    @Test
    fun statusReportsAmbientLightSeparatelyFromBleSensor() {
        val (code, body) = call("/api/clockhub/status")
        assertEquals(200, code)

        val light = JSONObject(body).getJSONObject("light")
        assertTrue(light.getBoolean("available"))
        assertEquals(42.6, light.getDouble("lux"), 0.01)
        assertEquals(40.0, light.getDouble("raw_lux"), 0.01)
        assertTrue(light.getLong("age_seconds") >= 0L)
    }

    @Test
    fun mediaRoutesDispatchToBridge() {
        val playPause = call("/api/clockhub/media/playpause", method = "POST")
        assertEquals(200, playPause.first)
        assertEquals("play_pause", JSONObject(playPause.second).getString("action"))

        val next = call("/api/clockhub/media/next", method = "POST")
        assertEquals(200, next.first)
        assertEquals("next", JSONObject(next.second).getString("action"))

        val previous = call("/api/clockhub/media/previous", method = "POST")
        assertEquals(200, previous.first)
        assertEquals("previous", JSONObject(previous.second).getString("action"))

        assertEquals(1, playPauseCalls)
        assertEquals(1, nextCalls)
        assertEquals(1, previousCalls)
        assertEquals("previous", server.status.value.lastAction)
    }

    @Test
    fun unknownMediaActionReturns404() {
        val (code, body) = call("/api/clockhub/media/explode", method = "POST")
        assertEquals(404, code)
        assertFalse(JSONObject(body).getBoolean("ok"))
        assertEquals(0, playPauseCalls)
    }

    @Test
    fun unknownPathReturns404() {
        val (code, _) = call("/api/clockhub/nope")
        assertEquals(404, code)
    }

    @Test
    fun statusReportsAudioSnapshot() {
        val (code, body) = call("/api/clockhub/status")
        assertEquals(200, code)

        val json = JSONObject(body)
        val audio = json.getJSONObject("audio")
        assertEquals(4, audio.getInt("volume"))
        assertEquals(15, audio.getInt("max"))
        assertEquals(27, audio.getInt("percent"))
        assertFalse(audio.getBoolean("muted"))

        val phoneBattery = json.getJSONObject("phone_battery")
        assertEquals(80, phoneBattery.getInt("percent"))
        assertEquals(25.4, phoneBattery.getDouble("temperature"), 0.01)
        assertTrue(phoneBattery.getBoolean("charging"))
        assertEquals(2, phoneBattery.getInt("plugged"))

        val screen = json.getJSONObject("screen")
        assertEquals(35, screen.getInt("brightness_percent"))
        assertFalse(screen.getBoolean("deep_sleep"))
    }

    @Test
    fun volumeCanBeSetByPercent() {
        val (code, body) = call("/api/clockhub/volume?value=100", method = "POST")
        assertEquals(200, code)

        val json = JSONObject(body)
        assertTrue(json.getBoolean("ok"))
        assertEquals("volume", json.getString("action"))
        assertEquals(15, json.getJSONObject("audio").getInt("volume"))
        assertEquals(100, json.getJSONObject("audio").getInt("percent"))
        assertEquals("volume", server.status.value.lastAction)
    }

    @Test
    fun volumeAcceptsRelativeStepsAndClamps() {
        val down = call("/api/clockhub/volume?step=down", method = "POST")
        assertEquals(200, down.first)
        assertEquals(3, JSONObject(down.second).getJSONObject("audio").getInt("volume"))

        // 裸 "+5" 经 URL 解码会变成 " 5"，解析前需要 trim。
        val up = call("/api/clockhub/volume?step=%2B5", method = "POST")
        assertEquals(200, up.first)
        assertEquals(8, JSONObject(up.second).getJSONObject("audio").getInt("volume"))

        val ceiling = call("/api/clockhub/volume?step=99", method = "POST")
        assertEquals(200, ceiling.first)
        assertEquals(15, JSONObject(ceiling.second).getJSONObject("audio").getInt("volume"))
    }

    @Test
    fun volumeRejectsOutOfRangeAndMissingParams() {
        val tooLoud = call("/api/clockhub/volume?value=101", method = "POST")
        assertEquals(400, tooLoud.first)
        assertFalse(JSONObject(tooLoud.second).getBoolean("ok"))

        val nothing = call("/api/clockhub/volume", method = "POST")
        assertEquals(400, nothing.first)
        assertTrue(nothing.second.contains("missing_value"))

        val zeroStep = call("/api/clockhub/volume?step=0", method = "POST")
        assertEquals(400, zeroStep.first)
        assertEquals(4, volumeIndex)
    }

    @Test
    fun volumeRequiresToken() {
        val (code, _) = call("/api/clockhub/volume?value=50", method = "POST", token = null)
        assertEquals(401, code)
        assertEquals(4, volumeIndex)
    }

    @Test
    fun bleAdvertiseAcceptsJsonPayload() {
        val payload = """
            {
              "service_uuids": ["FE95"],
              "service_data": [{"uuid": "FE95", "hex": "010203"}],
              "manufacturer_data": [{"id": 911, "hex": "aabbcc"}],
              "duration_ms": 5000,
              "connectable": false,
              "mode": "low_latency"
            }
        """.trimIndent()
        val (code, body) = call("/api/clockhub/ble/advertise", method = "POST", body = payload)
        assertEquals(200, code)

        val json = JSONObject(body)
        assertTrue(json.getBoolean("ok"))
        assertEquals(5_000, json.getInt("duration_ms"))
        assertFalse(json.getBoolean("connectable"))
        assertEquals("low_latency", json.getString("mode"))

        val req = lastAdvertiseRequest!!
        assertEquals(listOf("0000fe95-0000-1000-8000-00805f9b34fb"), req.serviceUuids)
        assertEquals(1, req.serviceData.size)
        assertEquals(911, req.manufacturerData.single().id)
        assertEquals("aabbcc", req.manufacturerData.single().hex)
        assertEquals(BleAdvertiseSpec.Mode.LOW_LATENCY, req.mode)
        assertEquals("ble_advertise", server.status.value.lastAction)
    }

    @Test
    fun bleAdvertiseAcceptsQueryParamsAndRejectsEmptyPayload() {
        val empty = call("/api/clockhub/ble/advertise", method = "POST")
        assertEquals(400, empty.first)
        assertTrue(empty.second.contains("empty_payload"))

        val (code, _) = call(
            "/api/clockhub/ble/advertise?manufacturer_id=76&manufacturer_data=0215aabb&duration_ms=2500",
            method = "POST"
        )
        assertEquals(200, code)
        val req = lastAdvertiseRequest!!
        assertEquals(76, req.manufacturerData.single().id)
        assertEquals("0215aabb", req.manufacturerData.single().hex)
        assertEquals(2_500, req.durationMs)
    }

    @Test
    fun bleAdvertiseExpandsMacTemplatesAndClampsDuration() {
        val payload = """
            {
              "mac": "11:22:33:44:55:66",
              "service_uuids": ["00{mac[0:6]}-{mac[6:10]}-{mac[10:12]}01-00ff-030501020100"],
              "manufacturer_data": [{"id": 76, "hex": "0215{mac_rev}01"}],
              "duration_ms": 30000
            }
        """.trimIndent()
        val (code, body) = call("/api/clockhub/ble/advertise", method = "POST", body = payload)
        assertEquals(200, code)

        val json = JSONObject(body)
        assertEquals(
            "00112233-4455-6601-00ff-030501020100",
            json.getJSONArray("service_uuids").getString(0)
        )
        assertEquals(BleAdvertiseSpec.MAX_DURATION_MS, json.getInt("duration_ms"))
        assertEquals(BleAdvertiseSpec.MAX_DURATION_MS, lastAdvertiseRequest?.durationMs)
        assertEquals(
            listOf("00112233-4455-6601-00ff-030501020100"),
            lastAdvertiseRequest?.serviceUuids
        )
        assertEquals("021566554433221101", lastAdvertiseRequest?.manufacturerData?.single()?.hex)
        assertEquals("ble_advertise", server.status.value.lastAction)
    }

    @Test
    fun bleAdvertiseRejectsMissingOrInvalidMacAndBadTemplate() {
        val missingMac = call(
            "/api/clockhub/ble/advertise",
            method = "POST",
            body = """{"service_uuids": ["00{mac[0:6]}-0000-1000-8000-00805f9b34fb"]}"""
        )
        assertEquals(400, missingMac.first)
        assertTrue(missingMac.second.contains("missing_mac"))

        val badMac = call(
            "/api/clockhub/ble/advertise",
            method = "POST",
            body = """{"mac": "AA:BB:ZZ", "service_uuids": ["FE95"]}"""
        )
        assertEquals(400, badMac.first)
        assertTrue(badMac.second.contains("bad_mac"))

        val badTemplate = call(
            "/api/clockhub/ble/advertise",
            method = "POST",
            body = """{"mac": "11:22:33:44:55:66", "manufacturer_data": [{"id": 76, "hex": "{unknown}"}]}"""
        )
        assertEquals(400, badTemplate.first)
        assertTrue(badTemplate.second.contains("bad_template"))

        assertEquals(0, advertiseCalls)
    }

    @Test
    fun bleAdvertiseSurfacesBridgeFailures() {
        advertiseFailure = "missing_bluetooth_advertise_permission"
        val forbidden = call(
            "/api/clockhub/ble/advertise?service_uuid=FE95",
            method = "POST"
        )
        assertEquals(403, forbidden.first)
        val json = JSONObject(forbidden.second)
        assertFalse(json.getBoolean("ok"))
        assertEquals("missing_bluetooth_advertise_permission", json.getString("error"))

        advertiseFailure = "bluetooth_disabled"
        assertEquals(
            503,
            call("/api/clockhub/ble/advertise?service_uuid=FE95", method = "POST").first
        )
        assertEquals(2, advertiseCalls)
    }

    @Test
    fun bleAdvertiseRequiresToken() {
        val (code, _) = call(
            "/api/clockhub/ble/advertise?service_uuid=FE95",
            method = "POST",
            token = null
        )
        assertEquals(401, code)
        assertEquals(0, advertiseCalls)
    }

    @Test
    fun bleConnectAndDisconnectFlow() {
        val connect = call("/api/clockhub/ble/connect?mac=aa:bb:cc:dd:ee:ff", method = "POST")
        assertEquals(200, connect.first)

        val json = JSONObject(connect.second)
        assertTrue(json.getBoolean("ok"))
        assertEquals("ble_connect", json.getString("action"))
        assertEquals("AA:BB:CC:DD:EE:FF", json.getJSONObject("link").getString("mac"))
        assertEquals("ble_connect", server.status.value.lastAction)

        val status = JSONObject(call("/api/clockhub/status").second)
        assertEquals(1, status.getJSONObject("ble").getInt("links"))

        val links = call("/api/clockhub/ble/links")
        assertEquals(200, links.first)
        assertEquals(1, JSONObject(links.second).getInt("count"))

        val single = call("/api/clockhub/ble/links?mac=AA:BB:CC:DD:EE:FF")
        assertTrue(JSONObject(single.second).getBoolean("linked"))

        val disconnect = call("/api/clockhub/ble/disconnect?mac=AA:BB:CC:DD:EE:FF", method = "POST")
        assertEquals(200, disconnect.first)
        assertEquals("ble_disconnect", server.status.value.lastAction)
        assertTrue(linkedMacs.isEmpty())
        assertFalse(JSONObject(call("/api/clockhub/ble/links?mac=AA:BB:CC:DD:EE:FF").second).getBoolean("linked"))
    }

    @Test
    fun bleDisconnectIsIdempotent() {
        val (code, body) = call("/api/clockhub/ble/disconnect?mac=AA:BB:CC:DD:EE:FF", method = "POST")
        assertEquals(200, code)
        assertTrue(JSONObject(body).getBoolean("ok"))
        assertTrue(linkedMacs.isEmpty())
    }

    @Test
    fun bleConnectRejectsMissingMacAndBadTimeout() {
        val missing = call("/api/clockhub/ble/connect", method = "POST")
        assertEquals(400, missing.first)
        assertTrue(missing.second.contains("missing_mac"))

        val badTimeout = call(
            "/api/clockhub/ble/connect?mac=AA:BB:CC:DD:EE:FF&timeout_ms=soon",
            method = "POST"
        )
        assertEquals(400, badTimeout.first)
        assertTrue(badTimeout.second.contains("bad_timeout"))
        assertEquals(0, connectCalls)
    }

    @Test
    fun bleConnectMapsRadioAndTargetFailures() {
        connectFailure = "missing_bluetooth_connect_permission"
        assertEquals(403, call("/api/clockhub/ble/connect?mac=AA:BB:CC:DD:EE:FF", method = "POST").first)

        connectFailure = "classic_not_supported"
        assertEquals(400, call("/api/clockhub/ble/connect?mac=11:22:33:44:55:66", method = "POST").first)

        connectFailure = "bluetooth_disabled"
        assertEquals(503, call("/api/clockhub/ble/connect?mac=AA:BB:CC:DD:EE:FF", method = "POST").first)
    }

    @Test
    fun bleConnectRequiresToken() {
        val (code, _) = call(
            "/api/clockhub/ble/connect?mac=AA:BB:CC:DD:EE:FF",
            method = "POST",
            token = null
        )
        assertEquals(401, code)
        assertEquals(0, connectCalls)
    }

    @Test
    fun pairedDevicesExposeClassicAsNotConnectable() {
        val (code, body) = call("/api/clockhub/ble/paired")
        assertEquals(200, code)

        val devices = JSONObject(body).getJSONArray("devices")
        assertEquals(2, devices.length())
        val byMac = (0 until devices.length()).associate {
            devices.getJSONObject(it).getString("mac") to devices.getJSONObject(it)
        }
        assertTrue(byMac.getValue("AA:BB:CC:DD:EE:FF").getBoolean("connectable"))
        assertFalse(byMac.getValue("11:22:33:44:55:66").getBoolean("connectable"))
    }

    @Test
    fun audioProfilesReleaseAndRestore() {
        val release = call("/api/clockhub/bluetooth/audio?state=release", method = "POST")
        assertEquals(200, release.first)

        val released = JSONObject(release.second)
        assertTrue(released.getBoolean("ok"))
        assertEquals("release", released.getString("state"))
        assertEquals(6, released.getInt("profile_mask"))
        assertEquals("audio_release", server.status.value.lastAction)

        val statusAfterRelease = JSONObject(call("/api/clockhub/status").second)
        assertTrue(statusAfterRelease.getJSONObject("bluetooth").getBoolean("audio_released"))

        val restore = call("/api/clockhub/bluetooth/audio?state=restore", method = "POST")
        assertEquals(200, restore.first)
        assertEquals(0, JSONObject(restore.second).getInt("profile_mask"))
        assertEquals("audio_restore", server.status.value.lastAction)

        val statusAfterRestore = JSONObject(call("/api/clockhub/status").second)
        assertFalse(statusAfterRestore.getJSONObject("bluetooth").getBoolean("audio_released"))
    }

    @Test
    fun audioProfilesRejectUnknownState() {
        val (code, body) = call("/api/clockhub/bluetooth/audio?state=maybe", method = "POST")
        assertEquals(400, code)
        assertTrue(body.contains("bad_state"))
        assertEquals(0, audioCalls)
    }

    @Test
    fun audioProfilesSurfaceRootDenial() {
        audioFailure = "root_denied"
        val (code, body) = call("/api/clockhub/bluetooth/audio?state=release", method = "POST")
        assertEquals(403, code)
        assertTrue(body.contains("root_denied"))
        assertEquals(0, audioMask)
    }

    @Test
    fun audioProfilesRequireToken() {
        val (code, _) = call(
            "/api/clockhub/bluetooth/audio?state=release",
            method = "POST",
            token = null
        )
        assertEquals(401, code)
        assertEquals(0, audioCalls)
    }

    @Test
    fun screenSleepNightBrightnessAndNotifyFlow() {
        val sleep = call("/api/clockhub/screen/sleep?state=sleep", method = "POST")
        assertEquals(200, sleep.first)
        assertTrue(JSONObject(sleep.second).getJSONObject("screen").getBoolean("deep_sleep"))
        assertEquals("screen_sleep", server.status.value.lastAction)

        val night = call("/api/clockhub/screen/night?state=on", method = "POST")
        assertEquals(200, night.first)
        assertTrue(JSONObject(night.second).getJSONObject("screen").getBoolean("night_mode"))

        val bright = call("/api/clockhub/screen/brightness?value=65", method = "POST")
        assertEquals(200, bright.first)
        assertEquals(65, JSONObject(bright.second).getJSONObject("screen").getInt("brightness_percent"))

        val badBright = call("/api/clockhub/screen/brightness?value=120", method = "POST")
        assertEquals(400, badBright.first)
        assertTrue(badBright.second.contains("bad_value"))

        val notify = call(
            "/api/clockhub/screen/notify",
            method = "POST",
            body = """{"title":"HA","message":"洗衣完成","duration_ms":5000}"""
        )
        assertEquals(200, notify.first)
        assertEquals("洗衣完成", lastBanner?.message)
        assertEquals("screen_notify", server.status.value.lastAction)

        val emptyNotify = call("/api/clockhub/screen/notify", method = "POST", body = """{}""")
        assertEquals(400, emptyNotify.first)
        assertTrue(emptyNotify.second.contains("missing_message"))
    }

    @Test
    fun mediaExtendedControlsArtworkSeekAndSourceWork() {
        val (statusCode, statusBody) = call("/api/clockhub/status")
        assertEquals(200, statusCode)
        val mediaJson = JSONObject(statusBody).getJSONObject("media")
        assertEquals(240_000L, mediaJson.getLong("duration_ms"))
        assertEquals(45_000L, mediaJson.getLong("position_ms"))
        assertEquals("deadbeef01234567", mediaJson.getString("artwork_hash"))
        assertEquals(2, mediaJson.getJSONArray("sources").length())

        assertEquals(200, call("/api/clockhub/media/play", method = "POST").first)
        assertEquals(1, playCalls)
        assertEquals(200, call("/api/clockhub/media/pause", method = "POST").first)
        assertEquals(1, pauseCalls)
        assertEquals(200, call("/api/clockhub/media/stop", method = "POST").first)
        assertEquals(1, stopCalls)

        assertEquals(200, call("/api/clockhub/media/seek?position_ms=91500", method = "POST").first)
        assertEquals(91_500L, lastSeekMs)
        assertEquals(400, call("/api/clockhub/media/seek?position_ms=-5", method = "POST").first)

        val srcOk = call(
            "/api/clockhub/media/source",
            method = "POST",
            body = """{"source":"com.netease.cloudmusic","auto_play":true}"""
        )
        assertEquals(200, srcOk.first)
        assertEquals("com.netease.cloudmusic" to true, lastSelectedSource)
        assertEquals(
            404,
            call("/api/clockhub/media/source", method = "POST", body = """{"source":"unknown.app"}""").first
        )
        assertEquals(400, call("/api/clockhub/media/source", method = "POST", body = """{}""").first)

        val artConn = (URL("http://127.0.0.1:$port/api/clockhub/media/artwork").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("X-ClockHub-Token", "pair-token")
        }
        assertEquals(200, artConn.responseCode)
        assertEquals("image/jpeg", artConn.contentType)
        assertEquals("\"deadbeef01234567\"", artConn.getHeaderField("ETag"))
        assertEquals(4, artConn.inputStream.readBytes().size)
        artConn.disconnect()

        fakeArtwork = null
        assertEquals(404, call("/api/clockhub/media/artwork", method = "GET").first)
    }

    private fun call(
        path: String,
        method: String = "GET",
        token: String? = "pair-token",
        body: String? = null
    ): Pair<Int, String> {
        val connection = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
        }
        if (token != null) {
            connection.setRequestProperty("X-ClockHub-Token", token)
        }
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val responseBody = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        connection.disconnect()
        return code to responseBody
    }
}
