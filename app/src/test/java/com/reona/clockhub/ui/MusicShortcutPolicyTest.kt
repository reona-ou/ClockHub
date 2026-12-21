package com.reona.clockhub.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MusicShortcutPolicyTest {

    @Test
    fun selectPackages_prioritizesFourMainMusicAppsInOrder() {
        val result = MusicShortcutPolicy.selectPackages(
            installedPreferred = listOf(
                MusicShortcutPolicy.PKG_NETEASE_CLOUD_MUSIC,
                MusicShortcutPolicy.PKG_APPLE_MUSIC,
                MusicShortcutPolicy.PKG_YOUTUBE_MUSIC,
                MusicShortcutPolicy.PKG_QQ_MUSIC
            ),
            fallbackCategoryPackages = listOf("com.spotify.music"),
            selfPackage = "com.reona.clockhub"
        )
        assertEquals(
            listOf(
                MusicShortcutPolicy.PKG_YOUTUBE_MUSIC,
                MusicShortcutPolicy.PKG_APPLE_MUSIC,
                MusicShortcutPolicy.PKG_QQ_MUSIC,
                MusicShortcutPolicy.PKG_NETEASE_CLOUD_MUSIC
            ),
            result
        )
    }

    @Test
    fun selectPackages_keepsOnlyInstalledSubsetOfPreferred() {
        val result = MusicShortcutPolicy.selectPackages(
            installedPreferred = listOf(
                MusicShortcutPolicy.PKG_QQ_MUSIC,
                MusicShortcutPolicy.PKG_NETEASE_CLOUD_MUSIC
            ),
            fallbackCategoryPackages = listOf("com.spotify.music"),
            selfPackage = "com.reona.clockhub"
        )
        assertEquals(
            listOf(
                MusicShortcutPolicy.PKG_QQ_MUSIC,
                MusicShortcutPolicy.PKG_NETEASE_CLOUD_MUSIC
            ),
            result
        )
    }

    @Test
    fun selectPackages_fallsBackToGenericMusicAppWhenNoPreferredInstalled() {
        val result = MusicShortcutPolicy.selectPackages(
            installedPreferred = emptyList(),
            fallbackCategoryPackages = listOf("com.reona.clockhub", "com.spotify.music", "com.other.music"),
            selfPackage = "com.reona.clockhub"
        )
        assertEquals(listOf("com.spotify.music"), result)
    }
}
