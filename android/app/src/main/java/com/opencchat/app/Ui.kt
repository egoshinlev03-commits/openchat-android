package com.opencchat.app

import android.content.Context
import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---------------------------------------------------------------------------
//  Dimensions / drawables
// ---------------------------------------------------------------------------

fun Context.dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

fun Context.rounded(color: Int, radiusDp: Float, strokeColor: Int? = null, strokeDp: Float = 0f): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeColor != null && strokeDp > 0f) setStroke(dp(strokeDp), strokeColor)
    }
}

fun Context.oval(color: Int): GradientDrawable {
    return GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }
}

/** Message bubble with a "tail" corner like Telegram. */
fun Context.bubble(color: Int, outgoing: Boolean): GradientDrawable {
    val r = dp(12f).toFloat()
    val small = dp(4f).toFloat()
    return GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadii = if (outgoing) {
            // top-left, top-right, bottom-right (tail), bottom-left
            floatArrayOf(r, r, r, r, small, small, r, r)
        } else {
            // top-left, top-right, bottom-right, bottom-left (tail)
            floatArrayOf(r, r, r, r, r, r, small, small)
        }
    }
}

// ---------------------------------------------------------------------------
//  Avatars (same palette and initials as the PC version)
// ---------------------------------------------------------------------------

private val avatarPalette = intArrayOf(
    Color.parseColor("#E17076"),
    Color.parseColor("#7BC862"),
    Color.parseColor("#E5CA77"),
    Color.parseColor("#65AADD"),
    Color.parseColor("#A695E7"),
    Color.parseColor("#EE7AAE"),
    Color.parseColor("#6EC9CB"),
    Color.parseColor("#FAA774")
)

private fun hashOf(key: String): Int {
    var hash = 0
    for (ch in key) hash = (hash * 31 + ch.code) and 0x7FFFFFFF
    return hash
}

fun avatarColor(key: String): Int = avatarPalette[hashOf(key) % avatarPalette.size]

/**
 * Deterministic coloured gradient avatar by @username (same idea as the PC build:
 * the same handle always gets the same pair of hues).
 */
fun avatarGradient(key: String): GradientDrawable {
    val h = (hashOf(key) % 360).toFloat()
    val first = Color.HSVToColor(floatArrayOf(h, 0.58f, 0.88f))
    val second = Color.HSVToColor(floatArrayOf((h + 34f) % 360f, 0.70f, 0.66f))
    return GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(first, second)).apply {
        shape = GradientDrawable.OVAL
    }
}

/** Stable sender colour inside group bubbles (by @username). */
fun senderColor(username: String): Int {
    val palette = intArrayOf(
        Color.parseColor("#4FC3F7"), Color.parseColor("#81C784"),
        Color.parseColor("#FFB74D"), Color.parseColor("#BA68C8"),
        Color.parseColor("#F06292"), Color.parseColor("#4DD0E1"),
        Color.parseColor("#AED581"), Color.parseColor("#FF8A65")
    )
    return palette[hashOf(username.lowercase()) % palette.size]
}

/**
 * Small round gradient avatar with initials, used inline before the sender
 * name in group bubbles (the mini-avatar from the redesigned UI).
 */
fun Context.avatarDrawable(title: String, sizeDp: Float): Drawable {
    val size = dp(sizeDp).coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val h = (hashOf(title) % 360).toFloat()
    val first = Color.HSVToColor(floatArrayOf(h, 0.58f, 0.88f))
    val second = Color.HSVToColor(floatArrayOf((h + 34f) % 360f, 0.70f, 0.66f))
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    paint.shader = LinearGradient(
        0f, 0f, size.toFloat(), size.toFloat(),
        first, second, Shader.TileMode.CLAMP
    )
    canvas.drawCircle(size / 2f, size / 2f, size / 2f, paint)
    paint.shader = null
    paint.color = Color.WHITE
    paint.textAlign = Paint.Align.CENTER
    paint.typeface = Typeface.DEFAULT_BOLD
    paint.textSize = size * 0.52f
    val fm = paint.fontMetrics
    val baseline = size / 2f - (fm.ascent + fm.descent) / 2f
    canvas.drawText(initials(title), size / 2f, baseline, paint)
    return BitmapDrawable(resources, bitmap)
}

fun initials(title: String): String {
    val trimmed = title.trim()
    if (trimmed.isEmpty()) return "?"
    val parts = trimmed.split(' ', '\t', '\n', '\r').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return "?"
    if (parts.size >= 2) {
        return (parts[0].take(1) + parts[1].take(1)).uppercase(Locale.getDefault())
    }
    return parts[0].take(1).uppercase(Locale.getDefault())
}

/** Replaces the avatar content with a coloured gradient circle + initials. */
fun FrameLayout.bindAvatar(title: String, textSp: Float = 18f) {
    removeAllViews()
    background = avatarGradient(title)
    val tv = TextView(context).apply {
        text = initials(title)
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        textSize = textSp
        gravity = Gravity.CENTER
        isSingleLine = true
    }
    addView(
        tv,
        ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    )
}

/**
 * Avatar with an optional status ring (mood of the current user / online dot for peers).
 * The ring is drawn by the outer FrameLayout; the gradient circle is inset by the ring width.
 */
fun FrameLayout.bindAvatar(title: String, textSp: Float, ringColor: Int?) {
    if (ringColor == null) {
        bindAvatar(title, textSp)
        return
    }
    removeAllViews()

    val ring = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(context.dp(2.5f), ringColor)
    }
    background = ring

    val inner = FrameLayout(context)
    inner.background = avatarGradient(title)
    addView(
        inner,
        FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ).apply { setMargins(context.dp(3f), context.dp(3f), context.dp(3f), context.dp(3f)) }
    )

    val tv = TextView(context).apply {
        text = initials(title)
        setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD
        textSize = textSp
        gravity = Gravity.CENTER
        isSingleLine = true
    }
    inner.addView(
        tv,
        ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    )
}

// ---------------------------------------------------------------------------
//  Formatting helpers
// ---------------------------------------------------------------------------

private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
private val dateFormat = SimpleDateFormat("dd.MM.yyyy", Locale.getDefault())

fun formatTime(millis: Long): String = timeFormat.format(Date(millis))

fun isSameDay(a: Long, b: Long): Boolean = dateFormat.format(Date(a)) == dateFormat.format(Date(b))

fun formatSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes Б"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.getDefault(), "%.1f КБ", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.getDefault(), "%.1f МБ", mb)
    return String.format(Locale.getDefault(), "%.2f ГБ", mb / 1024.0)
}

fun formatDuration(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val min = total / 60
    val sec = total % 60
    return String.format(Locale.getDefault(), "%d:%02d", min, sec)
}

fun messageSnippet(m: Message): String {
    return when (m.kind) {
        "file" -> "📎 " + (m.fileName ?: "Файл")
        "voice" -> "🎤 Голосовое сообщение"
        else -> m.text.replace('\n', ' ').take(80)
    }
}

// ---------------------------------------------------------------------------
//  Animations (mirrors PC Animations.cs)
// ---------------------------------------------------------------------------

object Animations {

    /** Scale the view slightly while pressed (button hover/press effect). */
    fun attachPress(view: View) {
        view.setOnTouchListener { v: View, event: MotionEvent ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                }
            }
            false
        }
    }

    /** New message slides in from its side and fades in. */
    fun messageIn(view: View, outgoing: Boolean) {
        view.translationX = if (outgoing) view.context.dp(36f).toFloat() else -view.context.dp(36f).toFloat()
        view.alpha = 0f
        view.animate().translationX(0f).alpha(1f).setDuration(220).start()
    }

    /** Screen transition: slide + fade. */
    fun screenIn(view: View, fromRight: Boolean) {
        val shift = view.resources.displayMetrics.widthPixels * 0.12f
        view.translationX = if (fromRight) shift else -shift
        view.alpha = 0f
        view.animate().translationX(0f).alpha(1f).setDuration(200).start()
    }

    /**
     * Reaction feedback: a small burst of the chosen emoji floats up from the
     * anchor and fades out (used after picking a reaction on a message).
     */
    fun emojiBurst(activity: Activity, anchor: View?, emoji: String) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content) ?: return
        val source = anchor ?: root
        val sourceLoc = IntArray(2)
        val rootLoc = IntArray(2)
        source.getLocationOnScreen(sourceLoc)
        root.getLocationOnScreen(rootLoc)
        val cx = (sourceLoc[0] - rootLoc[0]) + source.width / 2f
        val cy = (sourceLoc[1] - rootLoc[1]) + source.height / 2f

        val random = java.util.Random()
        val density = activity.resources.displayMetrics.density
        for (i in 0 until 8) {
            val particle = TextView(activity).apply {
                text = emoji
                textSize = 20f + random.nextInt(9)
                alpha = 1f
                x = cx - 12f * density
                y = cy - 12f * density
            }
            root.addView(
                particle,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            val dx = (random.nextFloat() - 0.5f) * 150f * density
            val dy = -(70f + random.nextFloat() * 150f) * density
            particle.animate()
                .translationX(dx)
                .translationY(dy)
                .scaleX(0.45f)
                .scaleY(0.45f)
                .alpha(0f)
                .setDuration(620L + random.nextInt(280))
                .withEndAction { root.removeView(particle) }
                .start()
        }
    }
}
