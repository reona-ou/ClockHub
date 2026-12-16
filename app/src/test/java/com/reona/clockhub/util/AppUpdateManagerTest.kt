package com.reona.clockhub.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies GitHub Release JSON parsing, APK asset selection, and version comparison. */
class AppUpdateManagerTest {

    @Test
    fun compareVersionsOrdersNumericSegmentsCorrectly() {
        assertTrue(AppUpdateManager.compareVersions("v1.0.1", "1.0.0") > 0)
        assertTrue(AppUpdateManager.compareVersions("1.10.0", "1.2.0") > 0)
        assertEquals(0, AppUpdateManager.compareVersions("v1.0.0", "1.0.0"))
        assertTrue(AppUpdateManager.compareVersions("1.0.0", "v1.0.1") < 0)
        assertEquals(0, AppUpdateManager.compareVersions("1.2.0-rc1", "1.2"))
    }

    @Test
    fun parseReleaseJsonSelectsSignedReleaseApkAsset() {
        val json = """
            {
              "tag_name": "v1.1.0",
              "draft": false,
              "body": "Bug fixes and remote screen control",
              "html_url": "https://github.com/reona-ou/ClockHub/releases/tag/v1.1.0",
              "assets": [
                {
                  "name": "clockhub-ha-integration-v1.1.0.zip",
                  "size": 12345,
                  "browser_download_url": "https://example.com/ha.zip"
                },
                {
                  "name": "ClockHub-v1.1.0-unsigned.apk",
                  "size": 1500000,
                  "browser_download_url": "https://example.com/unsigned.apk"
                },
                {
                  "name": "ClockHub-v1.1.0-release.apk",
                  "size": 1800000,
                  "browser_download_url": "https://example.com/release.apk"
                }
              ]
            }
        """.trimIndent()

        val release = AppUpdateManager.parseReleaseJson(json)
        assertNotNull(release)
        assertEquals("v1.1.0", release!!.tagName)
        assertEquals("1.1.0", release.versionName)
        assertEquals("https://example.com/release.apk", release.apkUrl)
        assertEquals(1_800_000L, release.apkSizeBytes)
    }

    @Test
    fun parseReleaseJsonIgnoresDraftAndHandlesMissingAssets() {
        assertNull(AppUpdateManager.parseReleaseJson("""{"tag_name":"v1.1.0","draft":true}"""))

        val noApk = AppUpdateManager.parseReleaseJson(
            """{"tag_name":"v1.0.1","draft":false,"assets":[{"name":"notes.txt","browser_download_url":"https://example.com/n.txt"}]}"""
        )
        assertNotNull(noApk)
        assertNull(noApk!!.apkUrl)
    }
}
