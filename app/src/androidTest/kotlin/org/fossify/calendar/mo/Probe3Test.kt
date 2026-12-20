package org.fossify.calendar.mo

import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.helpers.FLAG_ALL_DAY
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Test
import org.junit.runner.RunWith
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters
import java.util.TimeZone

/** Zone, recurrence, travel and per-calendar delete checks from the third audit. */
@RunWith(AndroidJUnit4::class)
class Probe3Test {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val collection = SERVER + "calendars/test/default/"
    private fun log(s: String) = Log.i("PROBE3", s)
    private fun check(name: String, ok: Boolean, detail: String = "") =
        org.junit.Assert.assertTrue("$name $detail", ok)

    private class Server : Remote {
        val map = linkedMapOf<String, Resource>()
        var version = 1
        var puts = 0
        var deletes = 0
        override fun list(): Map<String, Resource> = map.toMap()
        override fun put(url: String, ics: String, etag: String?): Resource {
            if (map[url]?.etag != etag) throw HttpFailure(412)
            puts++
            val value = Resource("\"" + (version++) + "\"", ics)
            map[url] = value
            return value
        }
        fun touch(url: String, ics: String) { map[url] = Resource("\"" + (version++) + "\"", ics) }
        override fun gone(url: String) = url !in map
        override fun delete(url: String, etag: String) {
            if (map[url]?.etag != etag) throw HttpFailure(412)
            deletes++
            map.remove(url)
        }
    }

    private fun ics(body: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n" +
        body.trim().lines().joinToString("\r\n") { it.trim() } + "\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"

    private fun db(block: (EventsDatabase, Long, Server) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
        try {
            val cal = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Test", 0))
            block(db, cal, Server())
        } finally { db.close() }
    }

    private fun zone(id: String, block: () -> Unit) {
        val saved = TimeZone.getDefault()
        try { TimeZone.setDefault(TimeZone.getTimeZone(id)); block() } finally { TimeZone.setDefault(saved) }
    }

    // ---- an independent reader for the VTIMEZONE block the app writes ----
    private class Obs(val start: LocalDateTime, val from: ZoneOffset, val to: ZoneOffset, val rule: String?, val extra: List<LocalDateTime>)
    private val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    private fun off(s: String) = ZoneOffset.of(if (s.length == 5) s.substring(0, 3) + ":" + s.substring(3) else s)

    private fun observances(text: String, id: String): List<Obs>? {
        val lines = text.replace(Regex("\r?\n[ \t]"), "").lines()
        val at = lines.indexOf("TZID:$id")
        if (at < 0) return null
        val block = lines.drop(at).takeWhile { it != "END:VTIMEZONE" }
        val result = mutableListOf<Obs>()
        var cur: MutableList<String>? = null
        for (l in block) {
            if (l == "BEGIN:STANDARD" || l == "BEGIN:DAYLIGHT") cur = mutableListOf()
            else if (l == "END:STANDARD" || l == "END:DAYLIGHT") {
                val c = cur!!
                fun v(k: String) = c.first { it.startsWith("$k:") }.substringAfter(':')
                result.add(Obs(LocalDateTime.parse(v("DTSTART"), stamp), off(v("TZOFFSETFROM")), off(v("TZOFFSETTO")),
                    c.firstOrNull { it.startsWith("RRULE:") }?.substringAfter(':'),
                    c.filter { it.startsWith("RDATE:") }.map { LocalDateTime.parse(it.substringAfter(':'), stamp) }))
                cur = null
            } else cur?.add(l)
        }
        return result
    }

    private fun onsets(o: Obs, untilYear: Int): List<Instant> {
        val local = mutableListOf(o.start)
        local.addAll(o.extra)
        if (o.rule != null) {
            val f = o.rule.split(';').associate { it.substringBefore('=') to it.substringAfter('=') }
            val month = f["BYMONTH"]!!.toInt()
            for (y in o.start.year + 1..untilYear) {
                val first = LocalDate.of(y, month, 1)
                val date = if (f["BYMONTHDAY"] != null) first.withDayOfMonth(f["BYMONTHDAY"]!!.toInt()) else {
                    val by = f["BYDAY"]!!
                    val dow = DayOfWeek.values().first { it.name.startsWith(by.takeLast(2)) }
                    val n = by.dropLast(2).toInt()
                    if (n < 0) first.with(TemporalAdjusters.lastInMonth(dow)) else first.with(TemporalAdjusters.dayOfWeekInMonth(n, dow))
                }
                local.add(date.atTime(o.start.toLocalTime()))
            }
        }
        return local.map { it.toInstant(o.from) }
    }

    /** r01: the generated VTIMEZONE must give the same UTC offsets as the IANA zone for the years around the event. */
    @Test fun r01_zoneDefinitionsMatchIana() {
        val zones = listOf("Asia/Shanghai", "Europe/Berlin", "Europe/London", "Europe/Dublin", "America/New_York",
            "America/Sao_Paulo", "America/Santiago", "America/Havana", "America/Nuuk", "Australia/Sydney",
            "Australia/Lord_Howe", "Pacific/Apia", "Asia/Jerusalem", "Asia/Gaza", "Asia/Tehran", "Asia/Kathmandu",
            "Asia/Kolkata", "Africa/Casablanca", "Africa/Cairo", "Antarctica/Troll", "Pacific/Chatham", "Asia/Beirut")
        for (eventYear in listOf(2027, 2012)) for (id in zones) {
            val zoneId = ZoneId.of(id)
            val start = LocalDateTime.of(eventYear, 7, 14, 9, 0).atZone(zoneId).toEpochSecond()
            val text = runCatching { Icalendar.write(Event(null, start, start + 3600, "z", timeZone = id, calendarId = 1L), "r01") }
                .getOrElse { check("r01 $id $eventYear writes", false, it.toString()); continue }
            if (zoneId.rules.isFixedOffset) { check("r01 $id fixed offset written in UTC", "DTSTART:" in text && "Z" in text); continue }
            val obs = observances(text, id)
            if (obs == null) { check("r01 $id $eventYear has VTIMEZONE", false, text.lines().filter { it.startsWith("DTSTART") }.toString()); continue }
            val all = obs.flatMap { o -> onsets(o, eventYear + 9).map { it to o } }.sortedBy { it.first }
            var bad = 0
            var firstBad = ""
            var t = Instant.ofEpochSecond(start).minus(Duration.ofDays(300))
            val end = Instant.ofEpochSecond(start).plus(Duration.ofDays(365L * 7))
            while (t < end) {
                val got = all.lastOrNull { it.first <= t }?.second?.to ?: all.first().second.from
                val want = zoneId.rules.getOffset(t)
                if (got != want) { bad++; if (firstBad.isEmpty()) firstBad = "$t got $got want $want" }
                t = t.plus(Duration.ofHours(7))
            }
            check("r01 $id event $eventYear (${obs.size} observances, ${text.length} chars)", bad == 0, "$bad wrong samples, first $firstBad")
        }
    }

    /** r02: an event kept in another zone: upload, idle, title edit, time edit, zone edit. */
    @Test fun r02_foreignZoneLifecycle() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val ny = ZoneId.of("America/New_York")
            val start = LocalDateTime.of(2027, 3, 10, 9, 0).atZone(ny).toEpochSecond()
            val dao = db.EventsDao()
            val id = dao.insertOrUpdate(Event(null, start, start + 3600, "NY", timeZone = ny.id, calendarId = cal))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            fun body() = server.map.values.single().ics
            fun blocks() = body().lines().count { it.trim() == "BEGIN:VTIMEZONE" }
            sync()
            check("r02 upload keeps New York wall time", "DTSTART;TZID=America/New_York:20270310T090000" in body(), body().lines().filter { it.startsWith("DT") }.toString())
            check("r02 one VTIMEZONE", blocks() == 1, "blocks=" + blocks())
            val idle = sync()
            check("r02 idle after upload", idle.pushed == 0 && idle.pulled == 0, idle.toString())
            dao.update(dao.getEventWithId(id)!!.copy(title = "NY renamed"))
            sync()
            check("r02 title edit keeps one VTIMEZONE and time", blocks() == 1 && "DTSTART;TZID=America/New_York:20270310T090000" in body())
            dao.update(dao.getEventWithId(id)!!.copy(startTS = start + 7200, endTS = start + 10800))
            sync()
            check("r02 time edit keeps one VTIMEZONE", blocks() == 1 && "DTSTART;TZID=America/New_York:20270310T110000" in body(), "blocks=" + blocks())
            // The editor keeps the wall-clock time when the zone is changed, so the instant moves.
            val berlin = LocalDateTime.of(2027, 3, 10, 11, 0).atZone(ZoneId.of("Europe/Berlin")).toEpochSecond()
            dao.update(dao.getEventWithId(id)!!.copy(timeZone = "Europe/Berlin", startTS = berlin, endTS = berlin + 3600))
            sync()
            val defs = body().lines().filter { it.startsWith("TZID:") }
            check("r02 zone change defines Berlin", "TZID:Europe/Berlin" in defs && "DTSTART;TZID=Europe/Berlin:20270310T110000" in body(), "$defs " + body().lines().filter { it.startsWith("DT") })
            val again = sync()
            check("r02 idle at the end", again.pushed == 0 && again.pulled == 0, again.toString())
            val round = Icalendar.read(body(), cal)
            check("r02 reads back same instant and zone", round.startTS == berlin && round.timeZone == "Europe/Berlin", round.startTS.toString() + " " + round.timeZone)
        }
    }

    /** r03: a series kept in New York with one moved occurrence after the DST change, then the series time changes. */
    @Test fun r03_foreignZoneSeriesAcrossDst() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val ny = ZoneId.of("America/New_York")
            fun at(m: Int, d: Int, h: Int) = LocalDateTime.of(2027, m, d, h, 0).atZone(ny).toEpochSecond()
            val dao = db.EventsDao()
            // Mondays 09:00 New York from 1 March 2027; DST starts 14 March.
            val root = dao.insertOrUpdate(Event(null, at(3, 1, 9), at(3, 1, 10), "NY weekly", timeZone = ny.id, calendarId = cal,
                repeatInterval = 604800, repeatRule = 1, repetitionExceptions = listOf("20270322")))
            dao.insertOrUpdate(Event(null, at(3, 22, 15), at(3, 22, 16), "NY weekly moved", timeZone = ny.id, calendarId = cal,
                parentId = root, importId = Series.childKey("20270322")))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            fun body() = server.map.values.single().ics
            sync()
            check("r03 override references 09:00 New York after DST", "RECURRENCE-ID;TZID=America/New_York:20270322T090000" in body(),
                body().lines().filter { it.startsWith("RECURRENCE") || it.startsWith("EXDATE") }.toString())
            check("r03 no EXDATE for the moved day", body().lines().none { it.startsWith("EXDATE") })
            check("r03 one resource, one VTIMEZONE", server.map.size == 1 && body().lines().count { it == "BEGIN:VTIMEZONE" } == 1)
            val e = dao.getEventWithId(root)!!
            dao.update(e.copy(startTS = at(3, 1, 11), endTS = at(3, 1, 12)))
            sync()
            check("r03 override follows the new series time", "RECURRENCE-ID;TZID=America/New_York:20270322T110000" in body(),
                body().lines().filter { it.startsWith("RECURRENCE") }.toString())
            val idle = sync()
            check("r03 idle", idle.pushed == 0 && idle.pulled == 0, idle.toString())
            val back = Series.read(body(), cal)
            check("r03 reads back one child at 15:00 New York", back.children.size == 1 && back.children[0].startTS == at(3, 22, 15),
                back.children.map { it.startTS }.toString())
        }
    }

    /** r04: an event uploaded by mo7 (TZID, no VTIMEZONE): a title edit and a time edit. */
    @Test fun r04_oldUploadWithoutZoneDefinition() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            server.touch(collection + "old.ics", ics("UID:old\nDTSTAMP:20261201T000000Z\nSUMMARY:old\nDTSTART;TZID=Asia/Shanghai:20270105T100000\nDTEND;TZID=Asia/Shanghai:20270105T110000"))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            sync()
            val dao = db.EventsDao()
            val row = dao.getAllEventsWithCalendarIds(listOf(cal)).single()
            dao.update(row.copy(title = "old renamed"))
            sync()
            val afterTitle = server.map.values.single().ics
            log("INFO r04 after title edit VTIMEZONE=" + ("BEGIN:VTIMEZONE" in afterTitle))
            dao.update(dao.getEventWithId(row.id!!)!!.copy(startTS = row.startTS + 3600, endTS = row.endTS + 3600))
            sync()
            val afterTime = server.map.values.single().ics
            check("r04 time edit adds the zone definition", "BEGIN:VTIMEZONE" in afterTime && "DTSTART;TZID=Asia/Shanghai:20270105T110000" in afterTime)
            val idle = sync()
            check("r04 idle", idle.pushed == 0 && idle.pulled == 0, idle.toString())
        }
    }

    /** r05: two calendars; a mass deletion in one must not hold back or release the other. */
    @Test fun r05_massDeleteIsPerCalendar() = db { db, first, left ->
        val second = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Second", 0))
        val right = Server()
        val other = SERVER + "calendars/test/home/"
        for (i in 1..5) {
            left.touch(collection + "a$i.ics", ics("UID:a$i\nDTSTART:2027010${i}T010000Z\nDTEND:2027010${i}T020000Z\nSUMMARY:a$i"))
            right.touch(other + "b$i.ics", ics("UID:b$i\nDTSTART:2027010${i}T010000Z\nDTEND:2027010${i}T020000Z\nSUMMARY:b$i"))
        }
        fun run() = Sync(ctx, db, first, collection, left).run() to Sync(ctx, db, second, other, right).run()
        run()
        val dao = db.EventsDao()
        dao.deleteEvents(dao.getAllEventsWithCalendarIds(listOf(first)).mapNotNull { it.id })
        dao.deleteEvents(dao.getAllEventsWithCalendarIds(listOf(second)).take(1).mapNotNull { it.id })
        val (a, b) = run()
        check("r05 five deletions in the first calendar are held", left.deletes == 0 && left.map.size == 5, "deletes=" + left.deletes + " " + a)
        check("r05 single deletion in the second calendar is sent", right.deletes == 1 && right.map.size == 4, "deletes=" + right.deletes + " " + b)
    }

    /** r06: all-day series, one occurrence moved to another day, then phone travels west and east. */
    @Test fun r06_allDaySeriesOverrideAndTravel() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            fun day(m: Int, d: Int) = LocalDate.of(2027, m, d).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
            val dao = db.EventsDao()
            val root = dao.insertOrUpdate(Event(null, day(1, 4), day(1, 4) + 43200, "weekly all-day", flags = FLAG_ALL_DAY,
                timeZone = "Asia/Shanghai", calendarId = cal, repeatInterval = 604800, repeatRule = 1, repetitionExceptions = listOf("20270111")))
            dao.insertOrUpdate(Event(null, day(1, 12), day(1, 12) + 43200, "moved all-day", flags = FLAG_ALL_DAY,
                timeZone = "Asia/Shanghai", calendarId = cal, parentId = root, importId = Series.childKey("20270111")))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            sync()
            val before = server.map.values.single().ics.lines().filter { it.startsWith("DT") && !it.startsWith("DTSTAMP") || it.startsWith("RECURRENCE") }
            check("r06 written as dates", "DTSTART;VALUE=DATE:20270104" in before && "RECURRENCE-ID;VALUE=DATE:20270111" in before && "DTSTART;VALUE=DATE:20270112" in before, before.toString())
            for (z in listOf("America/Los_Angeles", "Pacific/Auckland", "Asia/Shanghai")) {
                TimeZone.setDefault(TimeZone.getTimeZone(z))
                val s = sync()
                val now = server.map.values.single().ics.lines().filter { it.startsWith("DT") && !it.startsWith("DTSTAMP") || it.startsWith("RECURRENCE") }
                check("r06 unchanged after moving to $z", now == before && s.pushed == 0, "$now $s")
                val rows = dao.getAllEventsWithCalendarIds(listOf(cal))
                val shown = rows.map { Instant.ofEpochSecond(it.startTS).atZone(ZoneId.systemDefault()).toLocalDate().toString() }.sorted()
                check("r06 phone still shows 4 and 12 Jan in $z", shown == listOf("2027-01-04", "2027-01-12"), shown.toString())
            }
        }
    }
}
