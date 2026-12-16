package com.reona.clockhub.ble

import java.util.Locale

/**
 * Expands MAC-based placeholders inside generic BLE advertising templates (Service UUIDs,
 * Service Data hex, Manufacturer Data hex).
 *
 * Supported placeholders:
 * - `{mac}` / `{mac_upper}`: 12-char hex without separators
 * - `{mac_rev}` / `{mac_rev_upper}`: 6 bytes in reverse order
 * - `{mac[start:end]}` / `{mac_rev[start:end]}` (and `_upper` variants): 0-based hex-nibble slice
 *   over the 12-char string (`start` defaults to `0`, `end` defaults to `12`).
 */
object BlePayloadTemplate {

    sealed class ResolveResult {
        data class Ok(val value: String) : ResolveResult()
        data class Error(val code: String) : ResolveResult()
    }

    private val PLACEHOLDER_REGEX = Regex("""\{([^{}]*)\}""")
    private val TOKEN_REGEX = Regex("""^(mac(?:_rev)?(?:_upper)?)(?:\[(\d*):(\d*)])?$""")

    /** Normalizes a 6-octet MAC string into 12 lowercase hex characters, or null if malformed. */
    fun normalizeMacHex(mac: String?): String? {
        val hex = mac.orEmpty()
            .replace(":", "")
            .replace("-", "")
            .replace(" ", "")
            .trim()
            .lowercase(Locale.US)
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return hex
    }

    /** Returns true when [input] contains any template brace character. */
    fun containsPlaceholder(input: String): Boolean =
        input.indexOf('{') >= 0 || input.indexOf('}') >= 0

    /**
     * Resolves all `{mac...}` placeholders in [template] using [macHex] (12 lowercase hex chars).
     * When [template] contains no braces, returns it unchanged even if [macHex] is null.
     */
    fun resolve(template: String, macHex: String?): ResolveResult {
        if (!containsPlaceholder(template)) {
            return ResolveResult.Ok(template)
        }

        val matches = PLACEHOLDER_REGEX.findAll(template).toList()
        if (matches.isEmpty()) {
            return ResolveResult.Error("bad_template")
        }

        // Reject any stray '{' or '}' outside matched `{...}` placeholders.
        var cursor = 0
        for (match in matches) {
            val between = template.substring(cursor, match.range.first)
            if (between.indexOf('{') >= 0 || between.indexOf('}') >= 0) {
                return ResolveResult.Error("bad_template")
            }
            cursor = match.range.last + 1
        }
        val tail = template.substring(cursor)
        if (tail.indexOf('{') >= 0 || tail.indexOf('}') >= 0) {
            return ResolveResult.Error("bad_template")
        }

        val out = StringBuilder(template.length)
        var pos = 0
        for (match in matches) {
            out.append(template, pos, match.range.first)
            val body = match.groupValues[1].trim()
            val tokenMatch = TOKEN_REGEX.matchEntire(body)
                ?: return ResolveResult.Error("bad_template")

            val baseName = tokenMatch.groupValues[1]
            val startRaw = tokenMatch.groupValues[2]
            val endRaw = tokenMatch.groupValues[3]
            val hasSlice = body.contains('[')

            val start = if (hasSlice) {
                if (startRaw.isEmpty()) 0 else startRaw.toIntOrNull() ?: return ResolveResult.Error("bad_template")
            } else {
                0
            }
            val end = if (hasSlice) {
                if (endRaw.isEmpty()) 12 else endRaw.toIntOrNull() ?: return ResolveResult.Error("bad_template")
            } else {
                12
            }
            if (start < 0 || end > 12 || start >= end) {
                return ResolveResult.Error("bad_template")
            }

            if (macHex == null) {
                return ResolveResult.Error("missing_mac")
            }

            val baseValue = when (baseName) {
                "mac" -> macHex
                "mac_upper" -> macHex.uppercase(Locale.US)
                "mac_rev" -> reverseHexBytes(macHex)
                "mac_rev_upper" -> reverseHexBytes(macHex).uppercase(Locale.US)
                else -> return ResolveResult.Error("bad_template")
            }
            out.append(baseValue, start, end)
            pos = match.range.last + 1
        }
        out.append(template, pos, template.length)
        return ResolveResult.Ok(out.toString())
    }

    private fun reverseHexBytes(hex12: String): String = buildString(12) {
        for (i in 10 downTo 0 step 2) {
            append(hex12, i, i + 2)
        }
    }
}
