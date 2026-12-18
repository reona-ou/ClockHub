package com.reona.clockhub.util

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * Checks GitHub Releases (`reona-ou/ClockHub`) for newer APKs, downloads them into `cacheDir/updates/`,
 * and launches the system package installer via `FileProvider` without extra dependencies.
 */
class AppUpdateManager(context: Context) {

    private val appContext = context.applicationContext

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val releaseNotes: String,
        val htmlUrl: String,
        val apkUrl: String?,
        val apkSizeBytes: Long
    )

    sealed class CheckResult {
        data class UpdateAvailable(val currentVersion: String, val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun currentVersionName(): String = runCatching {
        val pm = appContext.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(appContext.packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(appContext.packageName, 0)
        }
        info.versionName?.takeIf { it.isNotBlank() } ?: "1.0.0"
    }.getOrDefault("1.0.0")

    fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            appContext.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun buildInstallPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:${appContext.packageName}")
        }

    fun buildInstallIntent(apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    suspend fun checkForUpdate(): CheckResult = withContext(Dispatchers.IO) {
        val current = currentVersionName()
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ClockHub/$current")
            }
            val code = connection.responseCode
            if (code == 404) {
                return@withContext CheckResult.Error("仓库暂无已发布的 Release")
            }
            if (code !in 200..299) {
                return@withContext CheckResult.Error("检查失败（HTTP $code）")
            }
            val body = BufferedReader(InputStreamReader(connection.inputStream)).use { it.readText() }
            val release = parseReleaseJson(body)
                ?: return@withContext CheckResult.Error("Release 数据解析失败")

            if (compareVersions(release.versionName, current) > 0) {
                CheckResult.UpdateAvailable(current, release)
            } else {
                CheckResult.UpToDate(current)
            }
        } catch (e: Exception) {
            CheckResult.Error("网络错误：${e.message ?: e.javaClass.simpleName}")
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun downloadApk(
        url: String,
        tagName: String,
        onProgress: (Int) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val dir = File(appContext.cacheDir, "updates").apply { mkdirs() }
            dir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".apk", ignoreCase = true)) {
                    file.delete()
                }
            }
            val safeTag = tagName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val target = File(dir, "ClockHub-$safeTag.apk")

            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = TIMEOUT_MS
                readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "ClockHub/${currentVersionName()}")
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("下载失败（HTTP $code）"))
            }

            val totalBytes = connection.contentLengthLong
            var downloaded = 0L
            var lastReportedPct = -1

            connection.inputStream.use { input ->
                FileOutputStream(target).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        if (read == 0) continue
                        output.write(buf, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                            if (pct != lastReportedPct) {
                                lastReportedPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                    output.flush()
                }
            }
            if (totalBytes > 0L && downloaded != totalBytes) {
                target.delete()
                return@withContext Result.failure(
                    java.io.IOException("下载不完整（$downloaded/$totalBytes 字节）")
                )
            }
            onProgress(100)
            Result.success(target)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        const val REPO_SLUG = "reona-ou/ClockHub"
        const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPO_SLUG/releases/latest"
        private const val TIMEOUT_MS = 10_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000

        internal fun parseReleaseJson(jsonString: String): ReleaseInfo? {
            val root = runCatching { JSONObject(jsonString) }.getOrNull() ?: return null
            if (root.optBoolean("draft", false)) return null
            val tagName = root.optString("tag_name").trim()
            if (tagName.isEmpty()) return null
            val versionName = tagName.removePrefix("v").removePrefix("V").trim()
            if (versionName.isEmpty()) return null

            val body = root.optString("body").trim()
            val htmlUrl = root.optString("html_url").trim()
                .ifBlank { "https://github.com/$REPO_SLUG/releases" }
            val (apkUrl, apkSize) = selectBestApkAsset(root.optJSONArray("assets"))

            return ReleaseInfo(
                tagName = tagName,
                versionName = versionName,
                releaseNotes = body,
                htmlUrl = htmlUrl,
                apkUrl = apkUrl,
                apkSizeBytes = apkSize
            )
        }

        internal fun selectBestApkAsset(assets: JSONArray?): Pair<String?, Long> {
            if (assets == null || assets.length() == 0) return null to 0L
            var fallback: Pair<String, Long>? = null
            for (i in 0 until assets.length()) {
                val obj = assets.optJSONObject(i) ?: continue
                val name = obj.optString("name").lowercase(Locale.US)
                if (!name.endsWith(".apk")) continue
                val url = obj.optString("browser_download_url").trim()
                if (url.isEmpty()) continue
                val size = obj.optLong("size", 0L)
                if ("release" in name && "unsigned" !in name) {
                    return url to size
                }
                if (fallback == null && "unsigned" !in name) {
                    fallback = url to size
                }
                if (fallback == null) {
                    fallback = url to size
                }
            }
            return fallback ?: (null to 0L)
        }

        /** Compares dot-separated numeric version parts (e.g. `1.2.0` > `1.0.9`). */
        internal fun compareVersions(a: String, b: String): Int {
            val partsA = normalizeVersionParts(a)
            val partsB = normalizeVersionParts(b)
            val maxLen = maxOf(partsA.size, partsB.size)
            for (i in 0 until maxLen) {
                val va = partsA.getOrElse(i) { 0 }
                val vb = partsB.getOrElse(i) { 0 }
                if (va != vb) return va.compareTo(vb)
            }
            return 0
        }

        private fun normalizeVersionParts(raw: String): List<Int> {
            val core = raw.trim()
                .removePrefix("v")
                .removePrefix("V")
                .substringBefore('-')
                .substringBefore('+')
            if (core.isEmpty()) return listOf(0)
            return core.split('.').map { it.toIntOrNull() ?: 0 }
        }
    }
}
