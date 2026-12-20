package org.fossify.calendar.mo

import org.fossify.calendar.helpers.FLAG_ALL_DAY
import org.fossify.calendar.helpers.Parser
import org.fossify.calendar.helpers.REMINDER_OFF
import org.fossify.calendar.models.Event
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.UUID

internal object Icalendar {
    private val day = DateTimeFormatter.BASIC_ISO_DATE
    private val clock = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss", java.util.Locale.ROOT)
    private val zone get() = ZoneId.systemDefault()
    private fun local(ts: Long) = Instant.ofEpochSecond(ts).atZone(zone)
    private fun utc(ts: Long) = clock.format(Instant.ofEpochSecond(ts).atZone(ZoneOffset.UTC)) + "Z"
    private fun escape(s: String) = s.replace("\\", "\\\\").replace("\r", "").replace("\n", "\\n")
        .replace(",", "\\,").replace(";", "\\;")
    private fun unescape(s: String) = Regex("""\\(.)""").replace(s) {
        it.groupValues[1].let { ch -> if (ch.equals("n", true)) "\n" else ch }
    }
    private fun name(s: String) = s.substringBefore(':').substringBefore(';').uppercase()
    private fun lines(s: String) = s.replace(Regex("\r?\n[ \t]"), "").lineSequence().filter { it.isNotBlank() }.toList()
    // Parameter values such as ALTREP="cid:..." may themselves contain colons.
    internal fun valueOf(line: String): String {
        var quoted = false
        line.forEachIndexed { index, ch ->
            if (ch == '"') quoted = !quoted
            if (ch == ':' && !quoted) return line.substring(index + 1)
        }
        return ""
    }

    internal fun eventZone(e: Event): ZoneId {
        val stored = runCatching { ZoneId.of(e.timeZone) }.getOrNull() ?: return zone
        if (e.getIsAllDay() && stored != zone && inZone(e.startTS, stored).toLocalTime() != LocalTime.MIDNIGHT &&
            local(e.startTS).toLocalTime() == LocalTime.MIDNIGHT) return zone
        return stored
    }
    internal fun inZone(ts: Long, tz: ZoneId) = Instant.ofEpochSecond(ts).atZone(tz)
    private fun resolveZone(line: String, all: List<String>): ZoneId {
        if (valueOf(line).endsWith("Z")) return ZoneId.of("UTC")
        val id = Regex("(?i);TZID=(?:\"([^\"]+)\"|([^;:]+))").find(line)?.let {
            it.groupValues[1].ifEmpty { it.groupValues[2] }
        } ?: return zone
        fun lookup(key: String) = runCatching { ZoneId.of(key) }.getOrNull()
            ?: android.icu.util.TimeZone.getIDForWindowsID(key, "001")?.let { runCatching { ZoneId.of(it) }.getOrNull() }
        lookup(id)?.let { return it }
        val at = all.indexOfFirst { name(it) == "TZID" && valueOf(it) == id }
        if (at >= 0) {
            val def = all.drop(at).takeWhile { !it.equals("END:VTIMEZONE", true) }
            def.firstOrNull { name(it) == "X-LIC-LOCATION" }?.let { lookup(valueOf(it)) }?.let { return it }
            def.mapNotNull { if (name(it) == "TZOFFSETTO") valueOf(it) else null }.distinct().singleOrNull()?.let {
                runCatching { ZoneOffset.of(it) }.getOrNull()?.let { fixed -> return fixed }
            }
        }
        return zone
    }

    internal fun timestamp(s: String, parameters: String, all: List<String> = emptyList()): Long {
        if (s.length == 8) return LocalDate.parse(s, day).atStartOfDay(zone).toEpochSecond()
        val tz = if (s.endsWith("Z")) ZoneOffset.UTC else resolveZone(parameters, all)
        return LocalDateTime.parse(s.removeSuffix("Z"), clock).atZone(tz).toEpochSecond()
    }

    internal fun at(key: String, ts: Long, tz: ZoneId): String =
        if (tz.rules.isFixedOffset) "$key:" + utc(ts) else "$key;TZID=" + tz.id + ":" + clock.format(inZone(ts, tz))

    fun read(ics: String, calendar: Long): Event {
        val all = lines(ics)
        if (all.count { it.equals("BEGIN:VEVENT", true) } > 1) {
            require(all.count { it.equals("BEGIN:VCALENDAR", true) } == 1 &&
                all.any { name(it) == "RECURRENCE-ID" })
            return Series.read(ics, calendar).root
        }
        val body = all.dropWhile { !it.equals("BEGIN:VEVENT", true) }.drop(1)
        require(body.any { it.equals("END:VEVENT", true) })
        val props = body.takeWhile { !it.equals("END:VEVENT", true) }
        val main = mutableListOf<String>()
        val reminders = mutableListOf<Int>()
        var inAlarm = false
        for (line in props) {
            when {
                line.equals("BEGIN:VALARM", true) -> inAlarm = true
                line.equals("END:VALARM", true) -> inAlarm = false
                inAlarm && name(line) == "TRIGGER" && !line.contains("RELATED=END", true) -> {
                    val value = valueOf(line)
                    if (value.startsWith("-P") || Regex("P(?:0+[WD])?(?:T(?:0+H)?(?:0+M)?(?:0+S)?)?").matches(value)) {
                        reminders.add(Parser().parseDurationSeconds(value) / 60)
                    } else if (value.endsWith("Z") && value.length == 16) {
                        val startLine = main.firstOrNull { name(it) == "DTSTART" }
                        if (startLine != null) {
                            val seconds = timestamp(valueOf(startLine), startLine, all) - timestamp(value, line)
                            if (seconds in 0..(525600L * 60) && seconds % 60 == 0L) reminders.add((seconds / 60).toInt())
                        }
                    }
                }
                !inAlarm -> main.add(line)
            }
        }
        fun prop(key: String) = main.firstOrNull { name(it) == key }
        fun value(key: String) = prop(key)?.let(::valueOf).orEmpty()
        require(value("UID").isNotBlank())
        val start = timestamp(value("DTSTART"), prop("DTSTART")!!, all)
        val whole = value("DTSTART").length == 8
        val endExclusive = when {
            prop("DTEND") != null -> timestamp(value("DTEND"), prop("DTEND")!!, all)
            prop("DURATION") != null -> start + Parser().parseDurationSeconds(value("DURATION"))
            whole -> local(start).plusDays(1).toEpochSecond()
            else -> start
        }
        val end = if (whole) (if (endExclusive <= start) local(start) else local(endExclusive).minusDays(1)).withHour(12).toEpochSecond() else endExclusive
        require(end >= start)
        val event = Event(null, start, end, unescape(value("SUMMARY")), unescape(value("LOCATION")),
            unescape(value("DESCRIPTION")), calendarId = calendar, flags = if (whole) FLAG_ALL_DAY else 0,
            importId = "mo-" + UUID.randomUUID(), timeZone = if (whole) zone.id else resolveZone(prop("DTSTART")!!, all).id, lastUpdated = System.currentTimeMillis(),
            reminder1Minutes = reminders.getOrNull(0) ?: REMINDER_OFF,
            reminder2Minutes = reminders.getOrNull(1) ?: REMINDER_OFF,
            reminder3Minutes = reminders.getOrNull(2) ?: REMINDER_OFF,
            availability = if (value("TRANSP") == "TRANSPARENT") 1 else 0,
            accessLevel = when (value("CLASS")) { "PRIVATE" -> 2; "CONFIDENTIAL" -> 1; "PUBLIC" -> 3; else -> 0 },
            status = when (value("STATUS")) { "CANCELLED" -> 2; "TENTATIVE" -> 0; else -> 1 })
        if (prop("RRULE") != null) {
            val raw = value("RRULE").uppercase()
            val fields = raw.split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
            val position = fields["BYSETPOS"]
            val normalized = if (position != null && position in listOf("-1", "1", "2", "3", "4") &&
                fields["FREQ"] == "MONTHLY" && fields["BYDAY"]?.length == 2) {
                fields.filterKeys { it != "BYSETPOS" }.entries.joinToString(";") { (k, v) ->
                    if (k == "BYDAY") "BYDAY=$position$v" else "$k=$v"
                }
            } else raw
            val rule = normalized.split(';').sortedBy {
                when (it.substringBefore('=')) { "FREQ" -> 0; "INTERVAL" -> 1; else -> 2 }
            }
            if (rule.any { it.substringBefore('=') !in setOf("FREQ","COUNT","INTERVAL","UNTIL","BYDAY","BYMONTHDAY","BYMONTH","WKST") } ||
                fields["FREQ"] !in setOf("DAILY","WEEKLY","MONTHLY","YEARLY") ||
                fields["BYMONTHDAY"]?.contains(',') == true ||
                (fields["FREQ"] in listOf("MONTHLY","YEARLY") && fields["BYDAY"]?.contains(',') == true)) {
                event.importId = "mo-preview-" + UUID.randomUUID()
                event.title = "【只读·仅首项】" + event.title
                return event
            }
            val repeat = Parser().parseRepeatInterval(rule.joinToString(";"), start)
            require(repeat.repeatInterval > 0 && repeat.repeatLimit >= -100000)
            event.repeatInterval = repeat.repeatInterval
            event.repeatRule = repeat.repeatRule
            event.repeatLimit = repeat.repeatLimit
            event.repetitionExceptions = main.filter { name(it) == "EXDATE" }.flatMap { line ->
                valueOf(line).split(',').map { day.format(inZone(timestamp(it, line, all), eventZone(event)).toLocalDate()) }
            }
        }
        return event
    }

    // Group coupled properties. Updating a title must not change timezone rules, alarms or invitees.
    private fun fields(e: Event, canonical: Boolean = false): Map<String, List<String>> {
        val whole = e.getIsAllDay()
        val tz = eventZone(e)
        val result = linkedMapOf<String, List<String>>()
        for ((key, text) in listOf("SUMMARY" to e.title, "LOCATION" to e.location, "DESCRIPTION" to e.description)) {
            result[key] = if (text.isEmpty()) emptyList() else listOf("$key:" + escape(text))
        }
        result["TIME"] = if (whole) listOf("DTSTART;VALUE=DATE:" + day.format(inZone(e.startTS, tz).toLocalDate()),
            "DTEND;VALUE=DATE:" + day.format(inZone(e.endTS, tz).toLocalDate().plusDays(1)))
        else {
            val writeZone = if (canonical) ZoneOffset.UTC else tz
            listOf(at("DTSTART", e.startTS, writeZone)) + if (e.endTS > e.startTS) listOf(at("DTEND", e.endTS, writeZone)) else emptyList()
        }
        result["RRULE"] = Parser().getRepeatCode(e).let { if (it.isEmpty()) emptyList() else listOf("RRULE:$it") }
        result["EXDATE"] = e.repetitionExceptions.map {
            if (whole) "EXDATE;VALUE=DATE:$it" else "EXDATE:" + utc(LocalDate.parse(it, day)
                .atTime(inZone(e.startTS, tz).toLocalTime()).atZone(tz).toEpochSecond())
        }
        result["STATUS"] = listOf("STATUS:" + when (e.status) { 2 -> "CANCELLED"; 0 -> "TENTATIVE"; else -> "CONFIRMED" })
        result["TRANSP"] = listOf("TRANSP:" + if (e.availability == 1) "TRANSPARENT" else "OPAQUE")
        result["CLASS"] = when (e.accessLevel) { 1 -> listOf("CLASS:CONFIDENTIAL"); 2 -> listOf("CLASS:PRIVATE"); 3 -> listOf("CLASS:PUBLIC"); else -> emptyList() }
        result["ALARM"] = e.getReminders().flatMap {
            val sign = if (it.minutes > 0) "-" else ""
            listOf("BEGIN:VALARM", "ACTION:DISPLAY", if (!canonical && it.minutes == 0) "TRIGGER:PT0S" else "TRIGGER:" + sign + "PT" + kotlin.math.abs(it.minutes) + "M",
                "DESCRIPTION:Reminder", "END:VALARM")
        }
        return result
    }

    fun fingerprint(e: Event) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(fields(e, canonical = true).values.flatten().joinToString("\r\n").toByteArray()).joinToString("") { "%02x".format(it) }

    fun write(e: Event, uid: String, original: String? = null): String {
        if (original != null && lines(original).count { it.equals("BEGIN:VEVENT", true) } > 1) {
            val existing = Series.read(original, e.calendarId)
            return Series(e, existing.children).write(uid, original)
        }
        val now = utc(Instant.now().epochSecond)
        val fields = fields(e)
        val output = mutableListOf<String>()
        if (original == null) {
            output.addAll(listOf("BEGIN:VCALENDAR", "VERSION:2.0", "PRODID:-//日程日历//CN", "BEGIN:VEVENT",
                "UID:" + escape(uid), "DTSTAMP:$now"))
            output.addAll(fields.values.flatten())
            output.addAll(listOf("END:VEVENT", "END:VCALENDAR"))
        } else {
            val old = fields(read(original, e.calendarId))
            val changed = fields.filter { (key, value) -> value != old[key] }
            var inside = false
            var alarm = false
            val retainedAlarms = mutableListOf<String>()
            for (line in lines(original)) {
                when {
                    line.equals("BEGIN:VEVENT", true) -> { inside = true; output.add(line) }
                    !inside -> output.add(line)
                    line.equals("END:VEVENT", true) -> {
                        output.add("DTSTAMP:$now")
                        output.add("LAST-MODIFIED:$now")
                        output.addAll(changed.values.flatten())
                        output.addAll(retainedAlarms)
                        output.add(line)
                        inside = false
                    }
                    alarm || line.equals("BEGIN:VALARM", true) -> {
                        alarm = !line.equals("END:VALARM", true)
                        if ("ALARM" !in changed) retainedAlarms.add(line)
                    }
                    name(line) in setOf("DTSTAMP","LAST-MODIFIED") -> Unit
                    name(line) in setOf("DTSTART","DTEND","DURATION") && "TIME" in changed -> Unit
                    name(line) !in changed -> output.add(line)
                }
            }
        }
        val text = output.joinToString("\r\n", postfix = "\r\n") { fold(it) }
        return if (original == null || lines(original).filter { name(it) in setOf("DTSTART","DTEND") } !=
            output.filter { name(it) in setOf("DTSTART","DTEND") }) ZoneComponents.complete(text, e.startTS) else text
    }

    internal fun fold(line: String) = buildString {
        var bytes = 0
        var pos = 0
        while (pos < line.length) {
            val code = line.codePointAt(pos)
            val size = when { code < 128 -> 1; code < 2048 -> 2; code < 65536 -> 3; else -> 4 }
            if (bytes + size > 75) { append("\r\n "); bytes = 1 }
            appendCodePoint(code)
            bytes += size
            pos += Character.charCount(code)
        }
    }
}
