package com.opencchat.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Compact voice-message waveform, mirroring the PC "voice player" bar strip.
 *
 * The view is intentionally dumb: it only draws [bars] and a [progress] fill.
 * Playback state lives in MainActivity so the same instance can be redrawn
 * while a single MediaPlayer runs.
 */
class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    var bars: FloatArray = FloatArray(0)
        private set

    var progress: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    var accent: Int = 0xFF3390EC.toInt()
        set(value) {
            field = value
            invalidate()
        }

    var track: Int = 0xFF8A8A8A.toInt()
        set(value) {
            field = value
            invalidate()
        }

    /** Convenience setter used by the message adapter. */
    fun setValues(values: List<Float>) {
        bars = if (values.isEmpty()) {
            FloatArray(0)
        } else {
            FloatArray(values.size) { values[it].coerceIn(0.08f, 1f) }
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val density = resources.displayMetrics.density
        val gap = (1.6f * density).coerceAtLeast(1f)
        val count = if (bars.isEmpty()) 1 else bars.size
        val barWidth = ((w - gap * (count - 1)) / count).coerceAtLeast(1f)
        val minHeight = (2.5f * density).coerceAtLeast(1f)
        val radius = barWidth / 2f

        for (i in 0 until count) {
            val value = if (bars.isEmpty()) 0.35f else bars[i]
            val barHeight = (minHeight + (h - minHeight) * value).coerceAtMost(h)
            val left = i * (barWidth + gap)
            val top = (h - barHeight) / 2f
            rect.set(left, top, left + barWidth, top + barHeight)

            val centre = (i + 0.5f) / count
            paint.color = if (centre <= progress) accent else track
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }
}
