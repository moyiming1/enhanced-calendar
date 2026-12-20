package org.fossify.calendar.mo

import java.time.*
import java.time.format.DateTimeFormatter
import java.time.zone.ZoneOffsetTransition
import java.util.Locale

/** Emit observances in local wall time immediately BEFORE the transition (RFC 5545 §3.6.5). */
internal object ZoneComponents {
    private val format = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", Locale.ROOT)
    private val parameter = Regex("(?i);TZID=(?:\"([^\"]+)\"|([^;:]+))")
    private fun offset(o: ZoneOffset) = if (o.totalSeconds == 0) "+0000" else o.id.replace(":", "")

    fun complete(text: String, start: Long): String {
        if (!text.contains(";TZID=", true)) return text
        val lines = text.replace(Regex("\\r?\\n[ \\t]"), "").lines()
        val keys = lines.mapNotNull { line ->
            if (line.substringBefore(';').uppercase() !in setOf("DTSTART","DTEND","RECURRENCE-ID","RDATE","EXDATE")) null
            else parameter.find(line)?.let { it.groupValues[1].ifEmpty { it.groupValues[2] } }
        }.distinct().filterNot { id -> lines.any { it == "TZID:$id" } }
        val blocks = keys.mapNotNull { id -> runCatching { ZoneId.of(id) }.getOrNull()?.let { make(it, start) } }
        if (blocks.isEmpty()) return text
        val at = text.indexOf("BEGIN:VEVENT", ignoreCase = true)
        return text.substring(0, at) + blocks.joinToString("") + text.substring(at)
    }

    private fun make(zone: ZoneId, start: Long): String {
        val rules = zone.rules
        val year = Instant.ofEpochSecond(start).atZone(zone).year - 2
        val begin = LocalDate.of(year, 1, 1).atStartOfDay(zone)
        val result = mutableListOf("BEGIN:VTIMEZONE", "TZID:" + zone.id)
        fun observance(type: String, time: LocalDateTime, from: ZoneOffset, to: ZoneOffset, extra: List<String>) {
            result.addAll(listOf("BEGIN:$type", "DTSTART:" + format.format(time), "TZOFFSETFROM:" + offset(from),
                "TZOFFSETTO:" + offset(to)) + extra + "END:$type")
        }
        fun kind(at: Instant) = if (rules.isDaylightSavings(at)) "DAYLIGHT" else "STANDARD"
        observance(kind(begin.toInstant()), begin.toLocalDateTime(), begin.offset, begin.offset, emptyList())
        val history = rules.transitions
        fun encode(t: ZoneOffsetTransition, extra: List<String>) =
            observance(kind(t.instant), t.dateTimeBefore, t.offsetBefore, t.offsetAfter, extra)
        for (t in history) if (t.instant >= begin.toInstant()) encode(t, emptyList())
        for (rule in rules.transitionRules) {
            val y = maxOf(year, history.lastOrNull()?.dateTimeBefore?.year ?: year)
            val first = if (history.isNotEmpty() && rule.createTransition(y).instant <= history.last().instant) y + 1 else y
            val t = rule.createTransition(first)
            val date = t.dateTimeBefore
            val samples = (first until first + 28).map { rule.createTransition(it).dateTimeBefore }
            val n = (date.dayOfMonth - 1) / 7 + 1
            val dow = date.dayOfWeek.name.take(2)
            val sameMonth = samples.all { it.month == date.month && it.toLocalTime() == date.toLocalTime() }
            val by = when {
                !sameMonth -> null
                samples.all { it.dayOfMonth == date.dayOfMonth } -> "BYMONTHDAY=" + date.dayOfMonth
                samples.all { it.dayOfWeek == date.dayOfWeek && it.plusDays(7).month != it.month } -> "BYDAY=-1$dow"
                samples.all { it.dayOfWeek == date.dayOfWeek && (it.dayOfMonth - 1) / 7 + 1 == n } -> "BYDAY=$n$dow"
                else -> null
            }
            val extra = if (by != null) listOf("RRULE:FREQ=YEARLY;BYMONTH=" + date.monthValue + ";" + by)
                else (first + 1..first + 120).map { "RDATE:" + format.format(rule.createTransition(it).dateTimeBefore) }
            encode(t, extra)
        }
        result.add("END:VTIMEZONE")
        return result.joinToString("\r\n", postfix = "\r\n") { Icalendar.fold(it) }
    }
}
