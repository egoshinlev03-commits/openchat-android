package com.opencchat.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.Drawable

/**
 * Subtle "cat sitting in a window" chat wallpaper, drawn as a repeating tile.
 * The desktop build uses pattern-23.svg; Android renders the same idea as a
 * lightweight custom Drawable so it works on every API level without bitmaps.
 */
class CatPatternDrawable(
    private val ctx: Context,
    color: Int
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        style = Paint.Style.STROKE
        strokeWidth = ctx.dp(1.1f).toFloat()
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private var customAlpha: Int = paint.alpha

    override fun draw(canvas: Canvas) {
        val tile = ctx.dp(96f).toFloat()
        if (tile <= 0f) return
        val b = bounds
        paint.alpha = customAlpha

        var row = 0
        var y = b.top.toFloat()
        while (y < b.bottom) {
            var col = 0
            var x = b.left.toFloat()
            if (row % 2 == 1) x -= tile / 2f
            while (x < b.right) {
                drawMotif(canvas, x, y, tile)
                x += tile
                col++
            }
            y += tile
            row++
        }
    }

    /** One window + cat, inside a tile (coordinates are tile-local). */
    private fun drawMotif(canvas: Canvas, ox: Float, oy: Float, tile: Float) {
        val left = ox + tile * 0.20f
        val top = oy + tile * 0.12f
        val right = ox + tile * 0.80f
        val bottom = oy + tile * 0.74f

        // window frame
        canvas.drawRoundRect(left, top, right, bottom, tile * 0.045f, tile * 0.045f, paint)
        // mullions
        canvas.drawLine((left + right) / 2f, top, (left + right) / 2f, bottom, paint)
        canvas.drawLine(left, (top + bottom) / 2f, right, (top + bottom) / 2f, paint)
        // sill
        canvas.drawLine(left - tile * 0.04f, bottom, right + tile * 0.04f, bottom, paint)

        // cat: body + head + ears + tail, sitting on the sill
        val cx = (left + right) / 2f
        val sill = bottom - tile * 0.015f
        val headR = tile * 0.085f
        val headY = sill - tile * 0.16f

        canvas.drawCircle(cx, headY, headR, paint)
        // ears
        canvas.drawLine(cx - headR * 0.85f, headY - headR * 0.55f, cx - headR * 0.45f, headY - headR * 1.25f, paint)
        canvas.drawLine(cx - headR * 0.45f, headY - headR * 1.25f, cx - headR * 0.10f, headY - headR * 0.80f, paint)
        canvas.drawLine(cx + headR * 0.85f, headY - headR * 0.55f, cx + headR * 0.45f, headY - headR * 1.25f, paint)
        canvas.drawLine(cx + headR * 0.45f, headY - headR * 1.25f, cx + headR * 0.10f, headY - headR * 0.80f, paint)
        // body
        canvas.drawArc(
            cx - headR * 1.35f, headY + headR * 0.35f,
            cx + headR * 1.35f, sill + headR * 0.55f,
            190f, 160f, false, paint
        )
        // tail
        canvas.drawArc(
            cx + headR * 0.75f, sill - headR * 0.65f,
            cx + headR * 2.25f, sill + headR * 0.25f,
            270f, 155f, false, paint
        )
        // whiskers
        canvas.drawLine(cx - headR * 0.45f, headY + headR * 0.25f, cx - headR * 1.15f, headY + headR * 0.18f, paint)
        canvas.drawLine(cx + headR * 0.45f, headY + headR * 0.25f, cx + headR * 1.15f, headY + headR * 0.18f, paint)
    }

    override fun setAlpha(alpha: Int) {
        customAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        invalidateSelf()
    }
}

/** Low-contrast pattern for the conversation background. */
fun Context.catPattern(accent: Int): CatPatternDrawable =
    CatPatternDrawable(this, accent).apply { alpha = 20 }
