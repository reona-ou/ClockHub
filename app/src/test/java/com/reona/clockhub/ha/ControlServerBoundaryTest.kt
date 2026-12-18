package com.reona.clockhub.ha

import com.reona.clockhub.ble.BleAdvertiseSpec
import com.reona.clockhub.model.AmbientLightState
import com.reona.clockhub.model.SensorState
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * White-box boundary & concurrency tests for [ControlServer]:
 * verifies non-blocking concurrent handling, 413 payload limit, and malformed query handling.
 */
class ControlServerBoundaryTest {

    private lateinit var server: ControlServer
    private var port = 0
    private val connectEntered = CountDownLatch(1)
    private val releaseConnect = CountDownLatch(1)

    @Before
    fun setUp() {
        port = ServerSocket(0).use { it.localPort }
        val media = object : ControlServer.MediaBridge {
            override fun playPause() = Unit
            override fun next() = Unit
            override fun previous() = Unit
            override fun snapshot() = ControlServer.MediaSnapshot(false, false, "", "", null)
            override fun notificationAccessEnabled() = false
        }
        val audio = object : ControlServer.AudioBridge {
            override fun audioSnapshot() = ControlServer.AudioSnapshot(5, 15, false)
            override fun setVolumePercent(percent: Int) = audioSnapshot()
            override fun stepVolume(delta: Int) = audioSnapshot()
        }
        val adv = object : ControlServer.BleAdvertiseBridge {
            override fun advertise(request: BleAdvertiseSpec.Request) =
                BleAdvertiseSpec.Result(true, "advertising_started")
        }
        val ble = object : ControlServer.BleBridge {
            override fun connect(mac: String, timeoutMs: Int): ControlServer.LinkResult {
                connectEntered.countDown()
                releaseConnect.await(3, TimeUnit.SECONDS)
                return ControlServer.LinkResult(true, link = ControlServer.LinkSnapshot(mac, "Test", 1L))
            }
            override fun disconnect(mac: String) = ControlServer.LinkResult(true)
            override fun links() = emptyList<ControlServer.LinkSnapshot>()
            override fun paired() = emptyList<ControlServer.PairedSnapshot>()
        }
        val profiles = object : ControlServer.AudioProfileBridge {
            override fun setAudioReleased(released: Boolean) = ControlServer.AudioProfilesResult(true, 0)
            override fun audioProfileMask() = 0
            override fun secureSettingsGranted() = false
        }

        server = ControlServer(
            sensorProvider = { SensorState() },
            ambientLightProvider = { AmbientLightState(available = false) },
            media = media,
            audio = audio,
            bleAdvertiser = adv,
            ble = ble,
            audioProfiles = profiles,
            tokenProvider = { TEST_TOKEN }
        )
        server.apply(enabled = true, port = port)
    }

    @After
    fun tearDown() {
        releaseConnect.countDown()
        server.stop()
    }

    @Test
    fun oversizedContentLengthReturns413() {
        val response = rawRequest(
            "POST /api/clockhub/screen/notify HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "X-ClockHub-Token: $TEST_TOKEN\r\n" +
                "Content-Length: 99999\r\n\r\n"
        )
        assertEquals(413, response.first)
        assertEquals("payload_too_large", response.second.optString("error"))
    }

    @Test
    fun malformedQueryPercentEncodingReturns400() {
        val response = rawRequest(
            "GET /api/clockhub/volume?value=%ZZ HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "X-ClockHub-Token: $TEST_TOKEN\r\n\r\n"
        )
        assertEquals(400, response.first)
        assertEquals("bad_query", response.second.optString("error"))
    }

    @Test
    fun slowBleConnectDoesNotBlockConcurrentPing() {
        val connectStatus = AtomicInteger(0)
        val slowThread = Thread {
            val res = rawRequest(
                "POST /api/clockhub/ble/connect?mac=AA:BB:CC:DD:EE:FF HTTP/1.1\r\n" +
                    "Host: localhost\r\n" +
                    "X-ClockHub-Token: $TEST_TOKEN\r\n\r\n"
            )
            connectStatus.set(res.first)
        }
        slowThread.start()

        assertTrue("slow connect entered handler", connectEntered.await(2, TimeUnit.SECONDS))

        // While /ble/connect is still blocked, /ping must succeed immediately on another worker.
        val ping = rawRequest(
            "GET /api/clockhub/ping HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "X-ClockHub-Token: $TEST_TOKEN\r\n\r\n"
        )
        assertEquals(200, ping.first)
        assertTrue(ping.second.optBoolean("ok"))

        releaseConnect.countDown()
        slowThread.join(2_000L)
        assertEquals(200, connectStatus.get())
    }

    private fun rawRequest(raw: String): Pair<Int, JSONObject> {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().write(raw.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val statusLine = reader.readLine() ?: error("empty response")
            val code = statusLine.split(' ')[1].toInt()
            var line = reader.readLine()
            while (line != null && line.isNotEmpty()) {
                line = reader.readLine()
            }
            val body = reader.readText()
            return code to JSONObject(body)
        }
    }

    companion object {
        private const val TEST_TOKEN = "test-secret-token"
    }
}
