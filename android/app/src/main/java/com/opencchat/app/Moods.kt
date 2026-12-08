package com.opencchat.app

import android.graphics.Color

/**
 * Live status-moods (new Android feature). A colored ring around the round avatar.
 * The relay keeps presence generic, so moods are a local profile decoration.
 */
enum class Mood(
    val key: String,
    val label: String,
    val emoji: String,
    val colorHex: String
) {
    AVAILABLE("available", "Доступен", "✅", "#4CAF50"),
    CODING("coding", "Пишу код", "💻", "#3390EC"),
    GAMING("gaming", "Играю", "🎮", "#9C27B0"),
    MUSIC("music", "Слушаю музыку", "🎵", "#FF9800"),
    BUSY("busy", "Занят", "⛔", "#F44336"),
    AWAY("away", "Отошёл", "🌙", "#FFC107");

    val color: Int
        get() = Color.parseColor(colorHex)

    companion object {
        fun fromKey(key: String?): Mood =
            values().firstOrNull { it.key == key } ?: AVAILABLE

        val all: List<Mood> get() = values().toList()
    }
}
