package com.reona.clockhub.ble

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.concurrent.TimeUnit

/**
 * Releases the classic-audio profiles so another host can take a paired audio device over.
 *
 * `Settings.Global.bluetooth_disabled_profiles` is the hidden bitmask the Bluetooth stack honours
 * live: bit 1 is HFP, bit 2 is A2DP. Disabling exactly those two drops the speaker's classic links
 * while GATT/LE keeps running, so the BLE thermometer and generic BLE advertising are
 * untouched — unlike switching the whole radio off.
 *
 * Writing the setting needs `WRITE_SECURE_SETTINGS`. The clean path is a one-time
 * `adb shell pm grant com.reona.clockhub android.permission.WRITE_SECURE_SETTINGS` (it is a
 * development-level permission, so `pm grant` is allowed); if that was never done, a root shell is
 * used as a fallback. Restoring writes 0 and Android reconnects the last A2DP device by itself.
 */
object BluetoothAudioProfiles {

    /** HFP (1) and A2DP (2) expressed as the stack's `1 shl profile` bitmask. */
    const val AUDIO_MASK = (1 shl 1) or (1 shl 2)

    const val KEY = "bluetooth_disabled_profiles"

    const val PERMISSION = "android.permission.WRITE_SECURE_SETTINGS"

    /** A write may sit behind Magisk's superuser prompt on the fallback path. */
    private const val TIMEOUT_MS = 12_000L

    data class Result(
        val ok: Boolean,
        val mask: Int? = null,
        val error: String? = null,
        val detail: String? = null
    )

    /** Readable by any app, so reporting the current state never needs a grant. */
    fun currentMask(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, KEY, 0)
    }.getOrDefault(0)

    fun isPermissionGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, PERMISSION) == PackageManager.PERMISSION_GRANTED

    fun setReleased(context: Context, released: Boolean): Result {
        val target = if (released) AUDIO_MASK else 0

        val direct = runCatching { Settings.Global.putInt(context.contentResolver, KEY, target) }
        if (direct.isSuccess) {
            val mask = currentMask(context)
            return if (mask == target) Result(true, mask) else Result(false, mask, "mask_not_applied")
        }

        return setViaRoot(context, target)
    }

    private fun setViaRoot(context: Context, target: Int): Result {
        // Fixed command: the HTTP layer only picks a boolean, nothing else reaches the shell.
        val command = "/system/bin/settings put global $KEY $target"

        val process = try {
            ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        } catch (e: Exception) {
            return Result(
                ok = false,
                mask = currentMask(context),
                error = "secure_settings_not_granted",
                detail = "run once: adb shell pm grant ${context.packageName} $PERMISSION " +
                    "(${e.message ?: e.javaClass.simpleName})"
            )
        }

        val finished = try {
            process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            return Result(false, currentMask(context), "root_interrupted")
        }

        if (!finished) {
            process.destroyForcibly()
            return Result(false, currentMask(context), "root_timeout")
        }

        val detail = runCatching {
            process.inputStream.bufferedReader().use { it.readText() }.trim().take(200)
        }.getOrDefault("").ifBlank { null }

        if (process.exitValue() != 0) {
            return Result(false, currentMask(context), "root_denied", detail)
        }

        val mask = currentMask(context)
        return if (mask == target) {
            Result(true, mask, detail = detail)
        } else {
            Result(false, mask, "mask_not_applied", detail)
        }
    }
}
