package com.reona.clockhub.ha

import com.reona.clockhub.model.NasStatusState
import org.json.JSONObject
import java.util.Locale

/**
 * Pure-Kotlin builder and parser for fetching NAS metrics from Home Assistant in a single
 * `POST /api/template` request.
 */
object NasStatusParser {

    private val ENTITY_ID_REGEX = Regex("^[a-z0-9_]+\\.[a-z0-9_]+$")

    private val INVALID_STATES = setOf("", "unknown", "unavailable", "none", "null")

    data class EntityConfig(
        val cpuUseEntity: String? = null,
        val cpuTempEntity: String? = null,
        val ramUseEntity: String? = null
    )

    /** Normalizes and validates an HA entity ID (`domain.object_id`) to prevent template injection. */
    fun sanitizeEntityId(raw: String?): String? {
        val clean = raw?.trim()?.lowercase(Locale.US) ?: return null
        return clean.takeIf { ENTITY_ID_REGEX.matches(it) }
    }

    /**
     * Builds a Jinja2 template that renders a JSON object with `cpu`, `temp`, and `ram` keys.
     * Returns `null` when none of the configured entity IDs are valid.
     */
    fun buildTemplate(config: EntityConfig): String? {
        val cpu = sanitizeEntityId(config.cpuUseEntity)
        val temp = sanitizeEntityId(config.cpuTempEntity)
        val ram = sanitizeEntityId(config.ramUseEntity)
        if (cpu == null && temp == null && ram == null) return null

        val fields = buildList {
            if (cpu != null) add("\"cpu\":{{ states('$cpu') | tojson }}")
            if (temp != null) add("\"temp\":{{ states('$temp') | tojson }}")
            if (ram != null) add("\"ram\":{{ states('$ram') | tojson }}")
        }
        return "{${fields.joinToString(",")}}"
    }

    /**
     * Parses the JSON string returned by `POST /api/template`. Returns `null` if [raw] is not a
     * valid JSON object; individual unavailable/out-of-range fields are gracefully mapped to `null`.
     */
    fun parseResponse(
        raw: String,
        enabled: Boolean = true,
        nowMs: Long = System.currentTimeMillis()
    ): NasStatusState? {
        val obj = runCatching { JSONObject(raw.trim()) }.getOrNull() ?: return null
        val cpu = parseNumber(obj, "cpu", 0.0, 100.0)
        val temp = parseNumber(obj, "temp", -20.0, 130.0)
        val ram = parseNumber(obj, "ram", 0.0, 100.0)
        val hasMetric = cpu != null || temp != null || ram != null
        return NasStatusState(
            enabled = enabled,
            cpuPercent = cpu,
            cpuTempC = temp,
            ramPercent = ram,
            updatedAtMs = if (hasMetric) nowMs else 0L,
            lastError = if (hasMetric) null else "实体暂无有效数值（unknown / unavailable）"
        )
    }

    private fun parseNumber(obj: JSONObject, key: String, min: Double, max: Double): Double? {
        if (!obj.has(key) || obj.isNull(key)) return null
        val value = obj.opt(key) ?: return null
        val parsed = when (value) {
            is Number -> value.toDouble()
            is String -> {
                val trimmed = value.trim()
                if (trimmed.lowercase(Locale.US) in INVALID_STATES) null else trimmed.toDoubleOrNull()
            }
            else -> null
        } ?: return null
        if (!parsed.isFinite() || parsed < min || parsed > max) return null
        return parsed
    }
}
