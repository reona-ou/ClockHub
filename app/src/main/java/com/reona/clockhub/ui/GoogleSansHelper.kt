package com.reona.clockhub.ui

import android.content.Context
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * Loads Google Sans from bundled app assets (`assets/fonts/GoogleSans-*.ttf`) when present,
 * falling back to system `google-sans` / `google-sans-medium` if available on the ROM,
 * and finally to standard sans-serif without crashing on offline or non-GMS devices.
 */
object GoogleSansHelper {

    private const val ASSET_REGULAR = "fonts/GoogleSans-Regular.ttf"
    private const val ASSET_MEDIUM = "fonts/GoogleSans-Medium.ttf"
    private const val ASSET_VARIABLE = "fonts/GoogleSans-Variable.ttf"

    @Volatile
    private var cachedRegular: Typeface? = null

    @Volatile
    private var cachedMedium: Typeface? = null

    fun regular(context: Context): Typeface {
        cachedRegular?.let { return it }
        val loaded = loadFromAsset(context, ASSET_REGULAR)
            ?: loadVariableFromAsset(context, weight = 400)
            ?: createSystemGoogleSans(medium = false)
        cachedRegular = loaded
        return loaded
    }

    fun medium(context: Context): Typeface {
        cachedMedium?.let { return it }
        val loaded = loadFromAsset(context, ASSET_MEDIUM)
            ?: loadVariableFromAsset(context, weight = 500)
            ?: createSystemGoogleSans(medium = true)
        cachedMedium = loaded
        return loaded
    }

    /**
     * Recursively applies Google Sans across a view hierarchy while preserving monospace views
     * and bold/medium emphasis via explicit [mediumViewIds].
     */
    fun applyToHierarchy(
        root: View,
        mediumViewIds: Set<Int> = emptySet(),
        skipViewIds: Set<Int> = emptySet()
    ) {
        val ctx = root.context
        val reg = regular(ctx)
        val med = medium(ctx)
        applyRecursive(root, reg, med, mediumViewIds, skipViewIds)
    }

    private fun applyRecursive(
        view: View,
        regular: Typeface,
        medium: Typeface,
        mediumViewIds: Set<Int>,
        skipViewIds: Set<Int>
    ) {
        if (view.id != View.NO_ID && view.id in skipViewIds) return
        if (view is TextView) {
            val current = view.typeface
            if (current != Typeface.MONOSPACE) {
                val isBold = current?.isBold == true
                val base = if (view.id in mediumViewIds || isBold) medium else regular
                val style = if (isBold) Typeface.BOLD else Typeface.NORMAL
                view.setTypeface(base, style)
                // Strip oversized font padding from the full-script Google Sans OFL variable font
                // so single-line headers/details don't inflate vertically and clip inside Bento cards.
                view.includeFontPadding = false
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applyRecursive(view.getChildAt(i), regular, medium, mediumViewIds, skipViewIds)
            }
        }
    }

    private fun loadFromAsset(context: Context, assetPath: String): Typeface? = try {
        Typeface.createFromAsset(context.assets, assetPath)
    } catch (_: Exception) {
        null
    }

    private fun loadVariableFromAsset(context: Context, weight: Int): Typeface? {
        return try {
            Typeface.Builder(context.assets, ASSET_VARIABLE)
                .setFontVariationSettings("'wght' $weight")
                .build()
        } catch (_: Exception) {
            null
        }
    }

    private fun createSystemGoogleSans(medium: Boolean): Typeface {
        val family = if (medium) "google-sans-medium" else "google-sans"
        val candidate = Typeface.create(family, Typeface.NORMAL)
        if (candidate != Typeface.DEFAULT) {
            return candidate
        }
        return if (medium) {
            Typeface.create("sans-serif-medium", Typeface.NORMAL)
        } else {
            Typeface.SANS_SERIF
        }
    }
}
