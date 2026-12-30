package org.fossify.calendar.mo

import org.fossify.calendar.models.Event
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.UUID

/** A CalDAV resource has a single UID even when one occurrence has been rescheduled. */
internal data class Series(val root: Event, val children: List<Event> = emptyList()) {
    val preview get() = root.importId.startsWith("mo-preview-")

    private fun dated(): Map<String, Event> {
        val result = linkedMapOf<String, Event>()
        for (event in children.sortedBy { it.id }) {
            val day = occurrenceDay(event) ?: root.repetitionExceptions.singleOrNull { it !in result }
                ?: throw IllegalArgumentException("无法确定例外原日期")
            require(result.put(day, event) == null) { "同一天有多个例外" }
        }
        return result
    }

    fun hash(): String {
        val master = Icalendar.fingerprint(root)
        if (children.isEmpty()) return master
        return master + dated().toSortedMap().entries.joinToString("") { (key, child) ->
            "|$key=" + Icalendar.fingerprint(child)
        }
    }

    fun write(uid: String, original: String? = null): String {
        check(!preview)
        if (children.isEmpty() && (original == null || !hasExtras(original))) return Icalendar.write(root, uid, original)
        val parts = original?.let { split(it) }
        val key = parts?.let { prop(it.master, "UID")?.let(Icalendar::valueOf) } ?: uid
        require(key.isNotEmpty())
        val old = parts?.overrides?.associateBy { code(root, prop(it, "RECURRENCE-ID")!!, parts.lines) }.orEmpty()
        val dated = dated()
        val extras = dated.filterValues { it.importId.startsWith("mo-rdate:") }
        val exclude = root.repetitionExceptions.filterNot { it in dated }
        val master = root.copy(repetitionExceptions = exclude)
        val stripped = parts?.calendar(parts.master.filterNot { named(it, "RDATE") })
        val written = Icalendar.write(master, key, stripped)
        val output = written.trimEnd().lines().toMutableList()
        val addDates = extras.keys.map { occurrenceLine(root, it, "RDATE") }
        output.addAll(output.indexOfFirst { it.equals("BEGIN:VEVENT", true) } + 1, addDates)
        for ((date, event) in dated) {
            val prior = old[date]
            if (date in extras && prior == null && sameAsMaster(root, event, date)) continue
            val section = if (prior != null && parts != null && prop(prior, "DTSTART") != null) {
                val oldText = parts.calendar(prior)
                if (Icalendar.fingerprint(Icalendar.read(oldText, root.calendarId)) == Icalendar.fingerprint(event))
                    prior.map(Icalendar::fold)
                else block(Icalendar.write(event, key, oldText))
            } else {
                val lines = block(Icalendar.write(event, key)).toMutableList()
                lines.add(1, occurrenceLine(root, date, "RECURRENCE-ID"))
                lines
            }
            val updated = section.map { line ->
                if (named(line, "RECURRENCE-ID")) occurrenceLine(root, date, "RECURRENCE-ID") else line
            }
            output.addAll(output.indexOfLast { it.equals("END:VCALENDAR", true) }, updated)
        }
        return ZoneComponents.complete(output.joinToString("\r\n", postfix = "\r\n"), root.startTS)
    }

    companion object {
        private val day = DateTimeFormatter.BASIC_ISO_DATE
        private fun named(line: String, key: String) = line.substringBefore(':').substringBefore(';').equals(key, true)
        private fun prop(lines: List<String>, key: String) = lines.firstOrNull { named(it, key) }
        private fun hasExtras(s: String) = s.contains("RECURRENCE-ID", true) || s.contains("\nRDATE", true)
        private fun block(text: String) = text.lines().dropWhile { !it.equals("BEGIN:VEVENT", true) }
            .takeWhile { !it.equals("END:VEVENT", true) } + "END:VEVENT"
        fun occurrenceDay(e: Event) = if (e.importId.startsWith("mo-case:") || e.importId.startsWith("mo-rdate:"))
            e.importId.substringAfter(':').substringBefore(':') else null
        fun childKey(date: String, extra: Boolean = false) =
            (if (extra) "mo-rdate:" else "mo-case:") + date + ":" + UUID.randomUUID()

        private fun occurrenceStart(root: Event, date: String): Long {
            val zone = Icalendar.eventZone(root)
            return LocalDate.parse(date, day).atTime(Icalendar.inZone(root.startTS, zone).toLocalTime())
                .atZone(zone).toEpochSecond()
        }

        private fun sameAsMaster(root: Event, e: Event, date: String): Boolean {
            val start = occurrenceStart(root, date)
            return Icalendar.fingerprint(root.copy(startTS = start, endTS = start + root.endTS - root.startTS,
                repeatInterval = 0, repeatLimit = 0, repeatRule = 0, repetitionExceptions = emptyList())) == Icalendar.fingerprint(e)
        }

        private fun occurrenceLine(root: Event, date: String, key: String) =
            if (root.getIsAllDay()) "$key;VALUE=DATE:$date"
            else Icalendar.at(key, occurrenceStart(root, date), Icalendar.eventZone(root))

        private fun code(root: Event, line: String, lines: List<String>): String {
            val value = Icalendar.dateValue(Icalendar.valueOf(line))
            return if (value.length == 8) day.format(LocalDate.parse(value, day)) else day.format(Icalendar.inZone(
                Icalendar.timestamp(value, line, lines), Icalendar.eventZone(root)).toLocalDate())
        }

        private class Parts(val lines: List<String>, val header: List<String>, val master: List<String>,
                            val overrides: List<List<String>>) {
            fun calendar(section: List<String>) = (header + section + "END:VCALENDAR").joinToString("\r\n", postfix = "\r\n")
        }

        private fun split(text: String): Parts {
            val lines = text.replace(Regex("\r?\n[ \t]"), "").lines().filter { it.isNotBlank() }
            val header = arrayListOf<String>()
            val components = arrayListOf<List<String>>()
            var body: MutableList<String>? = null
            for (line in lines) {
                if (line.equals("BEGIN:VEVENT", true)) {
                    require(body == null)
                    body = mutableListOf()
                }
                if (body == null) {
                    if (!line.equals("END:VCALENDAR", true)) header.add(line)
                } else {
                    body.add(line)
                    if (line.equals("END:VEVENT", true)) {
                        components.add(body)
                        body = null
                    }
                }
            }
            require(body == null)
            val master = components.single { prop(it, "RECURRENCE-ID") == null }
            val key = prop(master, "UID")?.let(Icalendar::valueOf)
            require(components.all { prop(it, "UID")?.let(Icalendar::valueOf) == key })
            return Parts(lines, header, master, components.filter { it !== master })
        }

        fun read(text: String, calendar: Long): Series {
            if (!hasExtras(text)) return Series(Icalendar.read(text, calendar))
            val parts = split(text)
            val master = Icalendar.read(parts.calendar(parts.master), calendar)
            fun preview() = Series(master.copy(importId = "mo-preview-" + UUID.randomUUID(),
                title = "【只读·仅首项】" + master.title, repeatInterval = 0, repeatRule = 0, repeatLimit = 0))
            if (master.importId.startsWith("mo-preview-")) return Series(master)
            val children = linkedMapOf<String, Event>()
            val extra = hashSetOf<String>()
            val except = master.repetitionExceptions.toMutableSet()
            for (line in parts.master.filter { named(it, "RDATE") }) {
                for (value in Icalendar.valueOf(line).split(',')) {
                    if ('/' in value) return preview()
                    val start = Icalendar.timestamp(value, line, parts.lines)
                    val date = day.format(Icalendar.inZone(start, Icalendar.eventZone(master)).toLocalDate())
                    if (date in except || start == master.startTS) continue
                    if (!extra.add(date) || start != occurrenceStart(master, date)) return preview()
                    children[date] = master.copy(id = null, importId = childKey(date, true),
                        startTS = start, endTS = start + master.endTS - master.startTS, repeatInterval = 0,
                        repeatLimit = 0, repeatRule = 0, repetitionExceptions = emptyList())
                }
            }
            val seen = hashSetOf<String>()
            for (section in parts.overrides) {
                val recurrence = prop(section, "RECURRENCE-ID")!!
                val date = code(master, recurrence, parts.lines)
                if (!seen.add(date) || recurrence.contains("RANGE=", true)) return preview()
                if (date !in extra) except.add(date)
                if (prop(section, "STATUS")?.let(Icalendar::valueOf).equals("CANCELLED", true)) {
                    children.remove(date)
                    continue
                }
                val event = Icalendar.read(parts.calendar(section), calendar)
                event.importId = childKey(date, date in extra)
                if (prop(section, "SUMMARY") == null) event.title = master.title
                if (prop(section, "DTEND") == null && prop(section, "DURATION") == null)
                    event.endTS = event.startTS + master.endTS - master.startTS
                children[date] = event
            }
            master.repetitionExceptions = except.toList()
            return Series(master, children.values.toList())
        }
    }
}
