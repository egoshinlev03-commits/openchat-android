package com.opencchat.app

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Turns a UTC "last seen" instant into human-readable Russian text.
 * Ported 1:1 from OpenChat/LastSeenFormatter.cs (pure, stateless).
 */
object LastSeen {

    private val monthsGenitive = arrayOf(
        "января", "февраля", "марта", "апреля", "мая", "июня",
        "июля", "августа", "сентября", "октября", "ноября", "декабря"
    )

    private fun plural(n: Int, one: String, few: String, many: String): String {
        val abs = Math.abs(n) % 100
        val last = abs % 10
        if (abs in 11..19) return many
        if (last == 1) return one
        if (last in 2..4) return few
        return many
    }

    /**
     * @param isOnline true only while the server has a live connection
     * @param lastSeenUtc Unix milliseconds (UTC), or null if never seen
     */
    fun format(isOnline: Boolean, lastSeenUtc: Long?): String {
        if (isOnline) return "в сети"
        if (lastSeenUtc == null || lastSeenUtc <= 0L) return "был(а) давно"

        val now = System.currentTimeMillis()
        var diff = now - lastSeenUtc
        if (diff < 0L) diff = 0L

        val seconds = diff / 1000L
        if (seconds < 60L) return "был(а) только что"

        val minutes = (seconds / 60L).toInt()
        if (minutes < 60) {
            val m = if (minutes < 1) 1 else minutes
            return "был(а) $m ${plural(m, "минуту", "минуты", "минут")} назад"
        }

        val hours = (minutes / 60).toInt()
        if (hours <= 3) {
            val h = if (hours < 1) 1 else hours
            return "был(а) $h ${plural(h, "час", "часа", "часов")} назад"
        }

        val local = Date(lastSeenUtc)
        val today = Calendar.getInstance()
        val seen = Calendar.getInstance().apply { time = local }

        if (sameDay(today, seen)) {
            return "был(а) сегодня в " + clock(local)
        }

        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (sameDay(yesterday, seen)) {
            return "был(а) вчера в " + clock(local)
        }

        val days = daysBetween(seen, today)
        if (days in 2..6) {
            return "был(а) $days ${plural(days, "день", "дня", "дней")} назад"
        }

        if (days in 7..30) {
            return "был(а) " + seen.get(Calendar.DAY_OF_MONTH) + " " +
                monthsGenitive[seen.get(Calendar.MONTH)]
        }

        return "был(а) давно"
    }

    private fun sameDay(a: Calendar, b: Calendar): Boolean =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
            a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)

    /** Whole calendar days from earlier to later (timezone-safe enough for UI). */
    private fun daysBetween(earlier: Calendar, later: Calendar): Int {
        val a = Calendar.getInstance().apply {
            time = earlier.time
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val b = Calendar.getInstance().apply {
            time = later.time
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        val ms = b.timeInMillis - a.timeInMillis
        return Math.round(ms / 86400000.0).toInt()
    }

    private fun clock(date: Date): String =
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(date)

    /** Small helper used by tests / persisted ISO timestamps. */
    fun isoToMillis(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (p in patterns) {
            try {
                val f = SimpleDateFormat(p, Locale.US)
                f.timeZone = TimeZone.getTimeZone("UTC")
                val d = f.parse(value) ?: continue
                return d.time
            } catch (_: Exception) {
            }
        }
        return null
    }
}
