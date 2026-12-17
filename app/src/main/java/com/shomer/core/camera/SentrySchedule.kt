package com.shomer.core.camera

import java.util.Calendar

/**
 * When Sentry may run (OverDrive's schedule): a list of windows, each with days and a time range.
 * Empty = always. A window may pass midnight (22:00–06:00). Days: 0 = Sunday … 6 = Saturday.
 * Stored as text, e.g. "0123456@22:00-06:00;5@00:00-24:00". Pure logic, tested.
 */
data class SentrySchedule(val rules: List<Rule> = emptyList()) {
    data class Rule(val days: Set<Int>, val from: Int, val to: Int) {
        fun matches(day: Int, minute: Int): Boolean {
            if (from <= to) return day in days && minute >= from && minute < to
            // Overnight: the evening part belongs to the start day, the morning part to the next day.
            return (day in days && minute >= from) || (((day + 6) % 7) in days && minute < to)
        }
    }

    val always get() = rules.isEmpty()

    fun matches(day: Int, minute: Int) = always || rules.any { it.matches(day, minute) }

    fun matchesNow(c: Calendar = Calendar.getInstance()) =
        matches(c.get(Calendar.DAY_OF_WEEK) - 1, c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE))

    fun format(): String = rules.joinToString(";") { r ->
        r.days.sorted().joinToString("") + "@" + hm(r.from) + "-" + hm(r.to)
    }

    companion object {
        private fun hm(m: Int) = "%02d:%02d".format(m / 60, m % 60)
        private val RE = Regex("([0-6]{1,7})@(\\d{1,2}):(\\d{2})-(\\d{1,2}):(\\d{2})")

        fun parse(text: String?): SentrySchedule = SentrySchedule(
            (text ?: "").split(';').mapNotNull { part ->
                val m = RE.matchEntire(part.trim()) ?: return@mapNotNull null
                val (d, h1, m1, h2, m2) = m.destructured
                val from = h1.toInt() * 60 + m1.toInt(); val to = h2.toInt() * 60 + m2.toInt()
                if (from > 1440 || to > 1440 || from == to || m1.toInt() > 59 || m2.toInt() > 59) null
                else Rule(d.map { it - '0' }.toSet(), from, to)
            }.take(10)
        )
    }
}
