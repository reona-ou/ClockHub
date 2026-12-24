package com.reona.clockhub.ha

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal Home Assistant REST client built on HttpURLConnection + org.json, so the app keeps its
 * zero-extra-dependency policy. Only the two calls ClockHub needs are exposed: API ping and
 * state upsert (`POST /api/states/<entity_id>`), which materialises entities without any YAML.
 */
class HaClient private constructor(
    private val baseUrl: String,
    private val token: String
) {

    data class Result(
        val ok: Boolean,
        val httpCode: Int = 0,
        val message: String = ""
    )

    /** `GET /api/` — returns `{"message": "API running."}` when the URL and token are valid. */
    fun ping(): Result = request("GET", "/api/", null)

    /** Creates or updates an entity state; HA keeps free-form attributes verbatim. */
    fun pushState(entityId: String, state: String, attributes: JSONObject): Result {
        val payload = JSONObject()
            .put("state", state)
            .put("attributes", attributes)
        return request("POST", "/api/states/$entityId", payload.toString())
    }

    /** `POST /api/template` — renders a Jinja2 template on HA and returns the raw text body. */
    fun renderTemplate(template: String): Result {
        val payload = JSONObject().put("template", template)
        return request("POST", "/api/template", payload.toString())
    }

    private fun request(method: String, path: String, body: String?): Result {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                connection.outputStream.use { stream ->
                    stream.write(body.toByteArray(Charsets.UTF_8))
                }
            }

            val code = connection.responseCode
            val raw = readBody(connection, code)
            if (code in 200..299) {
                Result(true, code, raw)
            } else {
                Result(false, code, describeError(code, raw))
            }
        } catch (e: Exception) {
            Result(false, 0, e.message ?: e.javaClass.simpleName)
        } finally {
            connection?.disconnect()
        }
    }

    private fun readBody(connection: HttpURLConnection, code: Int): String = try {
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        stream?.let { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { it.readText() }
        }.orEmpty()
    } catch (_: Exception) {
        ""
    }

    private fun describeError(code: Int, raw: String): String {
        val apiMessage = runCatching { JSONObject(raw).optString("message") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
        return when {
            code == 401 || code == 403 -> "令牌无效或权限不足（HTTP $code）"
            code == 404 -> "接口不存在，请检查地址是否指向 HA 根路径（HTTP 404）"
            apiMessage != null -> "$apiMessage（HTTP $code）"
            else -> "HTTP $code"
        }
    }

    companion object {
        private const val TIMEOUT_MS = 6_000

        /**
         * Normalizes user input into a root URL without a trailing slash, defaulting to `http://`
         * because a bare `192.168.1.10:8123` would otherwise be parsed as scheme `192.168.1.10`.
         */
        fun normalizeBaseUrl(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: return null
            return when {
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                else -> "http://$trimmed"
            }
        }

        fun create(rawBaseUrl: String?, rawToken: String?): HaClient? {
            val url = normalizeBaseUrl(rawBaseUrl) ?: return null
            val token = rawToken?.trim()?.takeIf { it.isNotBlank() } ?: return null
            return HaClient(url, token)
        }
    }
}
