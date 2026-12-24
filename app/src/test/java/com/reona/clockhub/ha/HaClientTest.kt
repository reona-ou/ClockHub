package com.reona.clockhub.ha

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Verifies the exact wire format HA expects: Bearer auth, `POST /api/states/<entity>`, and
 * friendly error mapping for rejected tokens. The mock is a plain ServerSocket so it needs no
 * extra test dependency.
 */
class HaClientTest {

    private var serverSocket: ServerSocket? = null
    private var port = 0

    @Volatile
    private var lastAuthorization: String? = null

    @Volatile
    private var lastPath: String? = null

    @Volatile
    private var lastBody: String? = null

    @Volatile
    private var responseCode = 200

    @Volatile
    private var responseBody = """{"message":"API running."}"""

    @Before
    fun setUp() {
        val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        thread(isDaemon = true, name = "mock-ha") { serve(socket) }
    }

    @After
    fun tearDown() {
        serverSocket?.close()
    }

    @Test
    fun pushStateSendsBearerTokenAndAttributes() {
        val client = HaClient.create("http://127.0.0.1:$port", "secret-token")
        assertTrue(client != null)

        val result = client!!.pushState(
            "sensor.clockhub_indoor_temperature",
            "23.45",
            JSONObject().put("unit_of_measurement", "°C")
        )

        assertTrue(result.ok)
        assertEquals("Bearer secret-token", lastAuthorization)
        assertEquals("/api/states/sensor.clockhub_indoor_temperature", lastPath)

        val payload = JSONObject(lastBody.orEmpty())
        assertEquals("23.45", payload.getString("state"))
        assertEquals("°C", payload.getJSONObject("attributes").getString("unit_of_measurement"))
    }

    @Test
    fun renderTemplatePostsToTemplateEndpoint() {
        responseBody = """{"cpu":"12.5","temp":"44.0","ram":"61.2"}"""
        val client = HaClient.create("http://127.0.0.1:$port", "secret-token")!!

        val result = client.renderTemplate("""{"cpu":{{ states('sensor.cpu') | tojson }}}""")

        assertTrue(result.ok)
        assertEquals("Bearer secret-token", lastAuthorization)
        assertEquals("/api/template", lastPath)
        val payload = JSONObject(lastBody.orEmpty())
        assertEquals("""{"cpu":{{ states('sensor.cpu') | tojson }}}""", payload.getString("template"))
        assertEquals(responseBody, result.message)
    }

    @Test
    fun rejectedTokenMapsToFriendlyMessage() {
        responseCode = 401
        responseBody = """{"message":"Unauthorized"}"""

        val client = HaClient.create("http://127.0.0.1:$port", "bad-token")!!
        val result = client.ping()

        assertFalse(result.ok)
        assertEquals(401, result.httpCode)
        assertTrue(result.message.contains("令牌无效"))
    }

    @Test
    fun unreachableHostFailsWithoutThrowing() {
        val client = HaClient.create("http://127.0.0.1:1", "token")!!
        val result = client.pushState("sensor.x", "1", JSONObject())

        assertFalse(result.ok)
        assertEquals(0, result.httpCode)
    }

    @Test
    fun baseUrlNormalizationAcceptsBareHost() {
        assertEquals("http://192.168.1.10:8123", HaClient.normalizeBaseUrl("192.168.1.10:8123/"))
        assertEquals("http://192.168.1.10:8123", HaClient.normalizeBaseUrl("  http://192.168.1.10:8123/  "))
        assertEquals("https://ha.example.com", HaClient.normalizeBaseUrl("https://ha.example.com"))
        assertNull(HaClient.normalizeBaseUrl("   "))
    }

    @Test
    fun clientRequiresBothUrlAndToken() {
        assertNull(HaClient.create(null, "token"))
        assertNull(HaClient.create("http://ha.local:8123", "   "))
    }

    private fun serve(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                return
            }
            try {
                client.use { exchange ->
                    val input = exchange.getInputStream()
                    val headerText = String(
                        readUntilHeadersEnd(input) ?: return@use,
                        Charsets.ISO_8859_1
                    )
                    val lines = headerText.split("\r\n")
                    val requestLine = lines.firstOrNull().orEmpty()
                    var contentLength = 0
                    val headers = HashMap<String, String>()
                    for (line in lines.drop(1)) {
                        val separator = line.indexOf(':')
                        if (separator <= 0) continue
                        val name = line.substring(0, separator).trim().lowercase()
                        val value = line.substring(separator + 1).trim()
                        headers[name] = value
                        if (name == "content-length") contentLength = value.toIntOrNull() ?: 0
                    }
                    val bodyBytes = readExactly(input, contentLength)

                    lastPath = requestLine.split(' ').getOrNull(1)
                    lastAuthorization = headers["authorization"]
                    lastBody = String(bodyBytes, Charsets.UTF_8)

                    val payload = responseBody.toByteArray(Charsets.UTF_8)
                    val header = buildString {
                        append("HTTP/1.1 ").append(responseCode).append(" Mock\r\n")
                        append("Content-Type: application/json\r\n")
                        append("Content-Length: ").append(payload.size).append("\r\n")
                        append("Connection: close\r\n\r\n")
                    }
                    val output = exchange.getOutputStream()
                    output.write(header.toByteArray(Charsets.US_ASCII))
                    output.write(payload)
                    output.flush()
                }
            } catch (_: Exception) {
                // A dropped connection between requests is not a test failure.
            }
        }
    }

    /** Reads raw bytes up to and including the blank line that ends the request headers. */
    private fun readUntilHeadersEnd(input: java.io.InputStream): ByteArray? {
        val buffer = java.io.ByteArrayOutputStream()
        var matched = 0
        while (true) {
            val next = input.read()
            if (next < 0) return null
            buffer.write(next)
            matched = when {
                next == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                next == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                else -> 0
            }
            if (matched == 4) return buffer.toByteArray()
            if (buffer.size() > MAX_HEADER_BYTES) return null
        }
    }

    private fun readExactly(input: java.io.InputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val data = ByteArray(length)
        var read = 0
        while (read < length) {
            val count = input.read(data, read, length - read)
            if (count < 0) break
            read += count
        }
        return if (read == length) data else data.copyOf(read)
    }

    companion object {
        private const val MAX_HEADER_BYTES = 8_192
    }
}
