package com.opencchat.app

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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

fun avatarColor(key: String): Int {
    var hash = 0
    for (ch in key) hash = (hash * 31 + ch.code) and 0x7FFFFFFF
    return avatarPalette[hash % avatarPalette.size]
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

/** Replaces the avatar content with a colored circle + initials. */
fun FrameLayout.bindAvatar(title: String, textSp: Float = 18f) {
    removeAllViews()
    background = context.oval(avatarColor(title))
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
}
