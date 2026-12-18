package com.reona.clockhub.ui

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import android.view.View
import androidx.annotation.RequiresApi

/**
 * Sub-pixel dithering for OLED burn-in mitigation.
 *
 * The panel is split into cells of [cellWidth] x [cellHeight] physical pixels. Each
 * cell samples the image at its center and only ONE pixel of the cell emits, so the
 * per-pixel duty cycle is 1/(cellWidth * cellHeight). The active slot rotates slowly
 * ([intervalMs], default 2 min) instead of per frame: rotating at frame rate made every
 * pixel flicker at 15-30 Hz, which is plainly visible and unusable.
 *
 * Levels: 1 = 1x2 stripes (half duty), 2 = 2x2, 3 = 3x3, 4 = 4x4.
 *
 * Cell size and phase are baked into the shader as literals and switched by swapping a
 * pre-built RenderEffect: `setFloatUniform` silently did nothing on the target device
 * (Adreno / MIUI), which left the whole view black or frozen.
 *
 * Requires API 33 (RuntimeShader); callers must no-op on older versions.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
class PixelDitherEffect(private val target: View) {

    private var level = MIN_LEVEL
    private var effects: Array<RenderEffect>? = null
    private var running = false
    private var phaseStep = 0
    private var intervalMs = DEFAULT_INTERVAL_MS

    private val switchRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val activeEffects = ensureEffects()
            phaseStep = (phaseStep + 1) % activeEffects.size
            target.setRenderEffect(activeEffects[phaseStep])
            target.invalidate()
            target.postDelayed(this, intervalMs)
        }
    }

    /** 1..7, from 2x1 stripes (1/2 duty) down to 4x4 (1/16). */
    fun setLevel(value: Int) {
        val clamped = value.coerceIn(MIN_LEVEL, MAX_LEVEL)
        if (clamped == level && effects != null) return
        level = clamped
        phaseStep = 0
        effects = null
        if (running) {
            val activeEffects = ensureEffects()
            target.setRenderEffect(activeEffects[0])
            target.invalidate()
        }
    }

    /** How long each slot stays on screen before the next one takes over. */
    fun setIntervalMs(ms: Long) {
        val clamped = ms.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        if (clamped == intervalMs) return
        intervalMs = clamped
        if (running) {
            target.removeCallbacks(switchRunnable)
            target.postDelayed(switchRunnable, intervalMs)
        }
    }

    fun setEnabled(enabled: Boolean) {
        if (running == enabled) return
        running = enabled
        if (enabled) {
            phaseStep = 0
            val activeEffects = ensureEffects()
            target.setLayerType(View.LAYER_TYPE_HARDWARE, null)
            target.setRenderEffect(activeEffects[0])
            target.invalidate()
            target.postDelayed(switchRunnable, intervalMs)
        } else {
            target.removeCallbacks(switchRunnable)
            target.setRenderEffect(null)
            target.setLayerType(View.LAYER_TYPE_NONE, null)
            target.invalidate()
        }
    }

    private fun ensureEffects(): Array<RenderEffect> =
        effects ?: buildEffects(level).also { effects = it }

    private fun buildEffects(value: Int): Array<RenderEffect> {
        val (w, h) = cellsFor(value)
        val order = phaseOrder(w, h)
        return Array(order.size) { index ->
            val slot = order[index]
            val shader = RuntimeShader(buildShaderSource(w, h, slot % w, slot / w))
            RenderEffect.createRuntimeShaderEffect(shader, "content")
        }
    }

    companion object {
        const val MIN_LEVEL = 1
        const val MAX_LEVEL = 7
        const val MIN_INTERVAL_MS = 10_000L
        const val MAX_INTERVAL_MS = 300_000L
        const val DEFAULT_INTERVAL_MS = 120_000L

        /** Level to cell size: duty cycle falls 1/2, 1/3, 1/4, 1/6, 1/9, 1/12, 1/16. */
        internal fun cellsFor(value: Int): Pair<Int, Int> = when (value) {
            1 -> 2 to 1
            2 -> 3 to 1
            3 -> 2 to 2
            4 -> 3 to 2
            5 -> 3 to 3
            6 -> 4 to 3
            else -> 4 to 4
        }

        /**
         * Slot visiting order, index = y * width + x. Diagonal sweep keeps consecutive
         * slots off the same row; 4x4 uses a Bayer matrix for the most even spread.
         */
        internal fun phaseOrder(w: Int, h: Int): IntArray {
            if (w == 4 && h == 4) {
                return intArrayOf(0, 10, 2, 8, 5, 15, 7, 13, 1, 11, 3, 9, 4, 14, 6, 12)
            }
            return (0 until w * h)
                .sortedWith(compareBy({ (it % w) + (it / w) }, { it % w }))
                .toIntArray()
        }

        /**
         * AGSL: quantize to cells, sample the cell center (nearest-neighbour downscale),
         * then keep only the pixel matching the baked-in phase.
         */
        private fun buildShaderSource(
            w: Int,
            h: Int,
            phaseX: Int,
            phaseY: Int
        ): String = """
            uniform shader content;

            half4 main(float2 coord) {
                float2 cell = float2($w.0, $h.0);
                float2 phase = float2($phaseX.0, $phaseY.0);
                float2 cellOrigin = floor(coord / cell) * cell;
                float2 samplePoint = cellOrigin + cell * 0.5;
                half4 color = content.eval(samplePoint);
                float2 sub = floor(coord) - cellOrigin;
                if (sub.x != phase.x || sub.y != phase.y) {
                    return half4(0.0, 0.0, 0.0, 1.0);
                }
                return color;
            }
        """
    }
}
