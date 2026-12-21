package com.reona.clockhub.ui

/**
 * Selects which installed music apps appear as idle shortcuts in the media card.
 *
 * Prioritizes YouTube Music, Apple Music, QQ Music, and NetEase Cloud Music in order,
 * and falls back to generic CATEGORY_APP_MUSIC apps when none of the preferred apps are installed.
 */
object MusicShortcutPolicy {

    const val PKG_YOUTUBE_MUSIC = "com.google.android.apps.youtube.music"
    const val PKG_APPLE_MUSIC = "com.apple.android.music"
    const val PKG_QQ_MUSIC = "com.tencent.qqmusic"
    const val PKG_NETEASE_CLOUD_MUSIC = "com.netease.cloudmusic"

    val PREFERRED_PACKAGES: List<String> = listOf(
        PKG_YOUTUBE_MUSIC,
        PKG_APPLE_MUSIC,
        PKG_QQ_MUSIC,
        PKG_NETEASE_CLOUD_MUSIC
    )

    const val MAX_SHORTCUTS = 4

    /**
     * Returns up to [MAX_SHORTCUTS] unique package names to render as shortcuts.
     * Preferred apps always come first in [PREFERRED_PACKAGES] order; if none are installed,
     * falls back to the first installed [fallbackCategoryPackages] entry.
     */
    fun selectPackages(
        installedPreferred: Collection<String>,
        fallbackCategoryPackages: Collection<String>,
        selfPackage: String
    ): List<String> {
        val preferredInstalledSet = installedPreferred.toSet()
        val selected = LinkedHashSet<String>()
        for (pkg in PREFERRED_PACKAGES) {
            if (pkg != selfPackage && pkg in preferredInstalledSet) {
                selected.add(pkg)
                if (selected.size >= MAX_SHORTCUTS) return selected.toList()
            }
        }
        if (selected.isNotEmpty()) {
            return selected.toList()
        }
        for (pkg in fallbackCategoryPackages) {
            if (pkg.isNotBlank() && pkg != selfPackage) {
                selected.add(pkg)
                if (selected.size >= 1) break
            }
        }
        return selected.toList()
    }
}
