package com.opencchat.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/**
 * Color palette matching the PC (WPF) version 1:1.
 * Single blue accent #3390EC across every theme, as on the desktop client.
 */
data class Palette(
    val key: String,
    val title: String,
    val winBg: Int,
    val sidebarBg: Int,
    val chatBg: Int,
    val headerBg: Int,
    val inputBg: Int,
    val fieldBg: Int,
    val inBubble: Int,
    val outBubble: Int,
    val selectedBg: Int,
    val hoverBg: Int,
    val accent: Int,
    val textMain: Int,
    val textDim: Int,
    val divider: Int,
    val badgeBg: Int
) {
    val isDark: Boolean
        get() = Color.luminance(winBg) < 0.5f
}

object Theme {

    const val SYSTEM = "system"

    /** Shared semantic colors (same in every theme). */
    const val ACCENT_HEX = "#3390EC"
    const val ONLINE = 0xFF4CAF50.toInt()          // «в сети» dot / ring
    const val LINK = 0xFF3390EC.toInt()
    const val LINK_VISITED = 0xFF9C7BD8.toInt()    // lavender after a visit
    const val DANGER = 0xFFE53935.toInt()

    private fun c(hex: String): Int = Color.parseColor(hex)

    val dark = Palette(
        key = "dark",
        title = "Тёмная (Telegram)",
        winBg = c("#17212B"), sidebarBg = c("#17212B"), chatBg = c("#0E1621"),
        headerBg = c("#17212B"), inputBg = c("#17212B"), fieldBg = c("#242F3D"),
        inBubble = c("#182533"), outBubble = c("#2B5278"), selectedBg = c("#2B5278"),
        hoverBg = c("#202B36"), accent = c("#3390EC"), textMain = c("#F5F5F5"),
        textDim = c("#8E9AA6"), divider = c("#0F1A24"), badgeBg = c("#3390EC")
    )

    val light = Palette(
        key = "light",
        title = "Светлая",
        winBg = c("#FFFFFF"), sidebarBg = c("#F4F4F5"), chatBg = c("#E9E9EB"),
        headerBg = c("#FFFFFF"), inputBg = c("#FFFFFF"), fieldBg = c("#EFEFF1"),
        inBubble = c("#FFFFFF"), outBubble = c("#E3F2D9"), selectedBg = c("#DCEBFB"),
        hoverBg = c("#ECECEE"), accent = c("#3390EC"), textMain = c("#000000"),
        textDim = c("#707579"), divider = c("#E0E0E0"), badgeBg = c("#3390EC")
    )

    val midnight = Palette(
        key = "midnight",
        title = "Полночь",
        winBg = c("#0B0F19"), sidebarBg = c("#0B0F19"), chatBg = c("#060912"),
        headerBg = c("#0B0F19"), inputBg = c("#0B0F19"), fieldBg = c("#151B2B"),
        inBubble = c("#111827"), outBubble = c("#1E3A8A"), selectedBg = c("#1E3A8A"),
        hoverBg = c("#151B2B"), accent = c("#3390EC"), textMain = c("#E5E7EB"),
        textDim = c("#6B7280"), divider = c("#0A0E17"), badgeBg = c("#3390EC")
    )

    val graphite = Palette(
        key = "graphite",
        title = "Графит",
        winBg = c("#1E1E1E"), sidebarBg = c("#252526"), chatBg = c("#1E1E1E"),
        headerBg = c("#252526"), inputBg = c("#252526"), fieldBg = c("#3C3C3C"),
        inBubble = c("#2D2D30"), outBubble = c("#37373D"), selectedBg = c("#094771"),
        hoverBg = c("#2A2D2E"), accent = c("#3390EC"), textMain = c("#D4D4D4"),
        textDim = c("#858585"), divider = c("#333333"), badgeBg = c("#3390EC")
    )

    /** Order shown in the settings picker (same as PC: system first). */
    val keys = listOf(SYSTEM, "dark", "light", "midnight", "graphite")

    fun isSystemDark(context: Context): Boolean {
        val mode = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    fun resolve(context: Context, key: String?): Palette {
        return when (key) {
            "light" -> light
            "midnight" -> midnight
            "graphite" -> graphite
            SYSTEM -> if (isSystemDark(context)) dark else light
            else -> dark
        }
    }

    fun title(context: Context, key: String): String =
        if (key == SYSTEM) "Как в системе" else resolve(context, key).title
}
