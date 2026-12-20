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
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

@RunWith(AndroidJUnit4::class)
class Probe2Test {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val collection = SERVER + "calendars/test/default/"
    private fun log(s: String) = Log.i("PROBE2", s)
    private fun check(name: String, ok: Boolean, detail: String = "") = org.junit.Assert.assertTrue("$name $detail", ok)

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
        } catch (e: Throwable) {
            throw e
        } finally { db.close() }
    }

    private fun zone(id: String, block: () -> Unit) {
        val saved = TimeZone.getDefault()
        try { TimeZone.setDefault(TimeZone.getTimeZone(id)); block() } finally { TimeZone.setDefault(saved) }
    }
    private fun dates(text: String) = text.lines().filter { it.startsWith("DTSTART") || it.startsWith("DTEND") }.joinToString(" ")
    private fun midnight(y: Int, m: Int, d: Int) = LocalDate.of(y, m, d).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()

    /** q01: an all-day event whose row has no time zone (imported .ics, older builds) and the phone travels. */
    @Test fun q01_allDayBlankZoneThenTravel() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val day = midnight(2026, 12, 25)
            db.EventsDao().insertOrUpdate(Event(null, day, day + 12 * 3600, "blank zone all-day", flags = FLAG_ALL_DAY, calendarId = cal))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            val first = sync()
            val before = dates(server.map.values.single().ics)
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val after = sync()
            val now = dates(server.map.values.single().ics)
            log("q01 first=$first before=[$before] afterTravel=$after now=[$now]")
            check("q01 all-day (blank zone) keeps its date after a time-zone change", before == now && after.pushed == 0, "before=[$before] now=[$now]")
        }
    }

    /** q02: an all-day event copied from the system calendar (Xiaobu path): provider zone is "UTC", timestamps are local midnight. */
    @Test fun q02_allDayFromSystemCalendarUtcZone() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val day = midnight(2026, 12, 25)
            val id = db.EventsDao().insertOrUpdate(Event(null, day, day + 12 * 3600, "voice all-day", flags = FLAG_ALL_DAY,
                timeZone = "UTC", calendarId = cal, importId = "x"))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            val first = sync()
            val text = dates(server.map.values.single().ics)
            val row = db.EventsDao().getEventWithId(id)!!
            val shown = Instant.ofEpochSecond(row.startTS).atZone(ZoneId.systemDefault()).toLocalDate()
            log("q02 first=$first server=[$text] localStart=$shown tz=${row.timeZone}")
            check("q02 all-day with zone UTC uploads as 25 Dec", "DTSTART;VALUE=DATE:20261225" in text && "DTEND;VALUE=DATE:20261226" in text, text)
            check("q02 all-day with zone UTC still shows on 25 Dec on the phone", shown.toString() == "2026-12-25", "shows $shown")
        }
    }

    /** q03: one occurrence moved in the app (child row keyed by date) and another occurrence deleted. */
    @Test fun q03_localOccurrenceMoveAndDelete() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val dao = db.EventsDao()
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            val start = LocalDate.of(2026, 12, 21).atTime(9, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
            val parent = dao.insertOrUpdate(Event(null, start, start + 3600, "weekly", repeatInterval = 604800, repeatRule = 1,
                timeZone = "Asia/Shanghai", calendarId = cal))
            sync()
            val p = dao.getEventWithId(parent)!!
            dao.update(p.copy(repetitionExceptions = listOf("20261228", "20270104")))
            val child = dao.insertOrUpdate(Event(null, start + 604800 + 7200, start + 604800 + 10800, "weekly moved", parentId = parent,
                timeZone = "Asia/Shanghai", calendarId = cal, importId = Series.childKey("20261228")))
            val s = sync()
            val out = server.map.values.single().ics
            log("q03 after move+delete: $s\n" + out)
            check("q03 moved occurrence written as RECURRENCE-ID in the same resource", server.map.size == 1 && "RECURRENCE-ID;TZID=Asia/Shanghai:20261228T090000" in out, "resources=${server.map.size}")
            check("q03 deleted occurrence written as EXDATE only for 4 Jan", out.lines().count { it.startsWith("EXDATE") } == 1 && "20270104" in out.lines().first { it.startsWith("EXDATE") }, out.lines().filter { it.startsWith("EXDATE") }.toString())
            check("q03 idle sync afterwards", sync() == Stats())
            dao.deleteEvents(listOf(child))
            val d = sync()
            val out2 = server.map.values.single().ics
            check("q03 deleting the moved occurrence removes the override and keeps both EXDATEs", d.pushed == 1 && "RECURRENCE-ID" !in out2 && out2.lines().count { it.startsWith("EXDATE") } == 2, "stats=$d exdates=" + out2.lines().filter { it.startsWith("EXDATE") })
            check("q03 master still on server after deleting a child", server.map.size == 1 && server.deletes == 0)
            check("q03 idle again", sync() == Stats())
        }
    }

    /** q04: unknown properties and attendees must survive a phone edit; an all-day series override. */
    @Test fun q04_serverRichEventEdit() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val href = collection + "rich.ics"
            val body = ics("UID:rich\nDTSTAMP:20261201T000000Z\nDTSTART;TZID=Asia/Shanghai:20261222T140000\nDTEND;TZID=Asia/Shanghai:20261222T150000\nSUMMARY:Group meeting\nORGANIZER;CN=PI:mailto:pi@example.org\nATTENDEE;CN=A;PARTSTAT=ACCEPTED:mailto:a@example.org\nX-APPLE-TRAVEL-ADVISORY-BEHAVIOR:AUTOMATIC\nCATEGORIES:lab\nURL:https://example.org/x\nBEGIN:VALARM\nACTION:AUDIO\nTRIGGER:-PT15M\nATTACH;VALUE=URI:Chord\nEND:VALARM")
            server.touch(href, body)
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            sync()
            val dao = db.EventsDao()
            val e = dao.getAllEvents().single()
            check("q04 15-minute reminder read", e.reminder1Minutes == 15, "got ${e.reminder1Minutes}")
            dao.update(e.copy(title = "Group meeting (room 2)"))
            val s = sync()
            val out = server.map.getValue(href).ics
            val kept = listOf("ORGANIZER;CN=PI:mailto:pi@example.org", "ATTENDEE;CN=A;PARTSTAT=ACCEPTED:mailto:a@example.org",
                "X-APPLE-TRAVEL-ADVISORY-BEHAVIOR:AUTOMATIC", "CATEGORIES:lab", "URL:https://example.org/x", "ACTION:AUDIO",
                "ATTACH;VALUE=URI:Chord", "DTSTART;TZID=Asia/Shanghai:20261222T140000")
            val lost = kept.filter { it !in out }
            check("q04 title edit keeps organizer, attendee, X- props, audio alarm, TZID", s.pushed == 1 && lost.isEmpty(), "lost=$lost")
            check("q04 idle", sync() == Stats())

            val allDay = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:ad\r\nDTSTART;VALUE=DATE:20261221\r\nDTEND;VALUE=DATE:20261222\r\nSUMMARY:duty\r\nRRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\nBEGIN:VEVENT\r\nUID:ad\r\nRECURRENCE-ID;VALUE=DATE:20261228\r\nDTSTART;VALUE=DATE:20261229\r\nDTEND;VALUE=DATE:20261230\r\nSUMMARY:duty (swapped)\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
            server.touch(collection + "ad.ics", allDay)
            val pull = sync()
            val rows = dao.getAllEvents().filter { it.title.startsWith("duty") }
            check("q04 all-day series with an override: 2 rows, idle after", pull.pulled == 1 && rows.size == 2 && sync() == Stats(), "pull=$pull rows=${rows.size}")
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            val travel = sync()
            check("q04 all-day series untouched on the server after travel", travel.pushed == 0 && server.map.getValue(collection + "ad.ics").ics == allDay, "travel=$travel")
        }
    }

    /** q05: mass-delete guard thresholds (fake-server mode: blocked means nothing deleted). */
    @Test fun q05_massDeleteThresholds() {
        for ((total, removed) in listOf(10 to 2, 10 to 3, 4 to 3, 2 to 2, 100 to 19, 100 to 20)) db { db, cal, server ->
            repeat(total) { server.touch(collection + "$it.ics", ics("UID:$it\nDTSTART:20261222T010000Z\nDTEND:20261222T020000Z\nSUMMARY:e$it")) }
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            sync()
            val dao = db.EventsDao()
            dao.deleteEvents(dao.getAllEvents().take(removed).mapNotNull { it.id })
            val s = sync()
            org.junit.Assert.assertEquals(if (removed >= 20 || removed >= 3 && removed * 10 >= total * 3) 0 else removed, server.deletes)
            log("q05 total=$total removedOnPhone=$removed -> $s serverLeft=${server.map.size} serverDeletes=${server.deletes}")
        }
    }

    /** q06: a zoo of server events must sync idle, survive a title edit, and stay idle. */
    @Test fun q06_zooRoundTrip() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val cases = linkedMapOf(
                "allday-noend" to "UID:z1\nDTSTART;VALUE=DATE:20261225\nSUMMARY:s1",
                "allday-same" to "UID:z2\nDTSTART;VALUE=DATE:20261225\nDTEND;VALUE=DATE:20261225\nSUMMARY:s2",
                "windows-tz" to "UID:z3\nDTSTART;TZID=China Standard Time:20261221T090000\nDTEND;TZID=China Standard Time:20261221T100000\nSUMMARY:s3",
                "duration" to "UID:z4\nDTSTART:20261221T010000Z\nDURATION:PT1H30M\nSUMMARY:s4",
                "floating" to "UID:z5\nDTSTART:20261221T090000\nDTEND:20261221T100000\nSUMMARY:s5",
                "ny-weekly" to "UID:z6\nDTSTART;TZID=America/New_York:20261005T090000\nDTEND;TZID=America/New_York:20261005T100000\nSUMMARY:s6\nRRULE:FREQ=WEEKLY;UNTIL=20270301T140000Z\nEXDATE;TZID=America/New_York:20261109T090000",
                "yearly-allday" to "UID:z7\nDTSTART;VALUE=DATE:20260301\nDTEND;VALUE=DATE:20260302\nSUMMARY:s7\nRRULE:FREQ=YEARLY",
                "last-friday" to "UID:z8\nDTSTART:20261225T010000Z\nDTEND:20261225T020000Z\nSUMMARY:s8\nRRULE:FREQ=MONTHLY;BYDAY=FR;BYSETPOS=-1",
                "weekdays" to "UID:z9\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s9\nRRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
                "zero-len" to "UID:z10\nDTSTART:20261221T010000Z\nSUMMARY:s10",
                "abs-alarm" to "UID:z11\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s11\nBEGIN:VALARM\nACTION:DISPLAY\nTRIGGER;VALUE=DATE-TIME:20261221T000000Z\nEND:VALARM",
                "zero-alarm" to "UID:z12\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s12\nBEGIN:VALARM\nACTION:DISPLAY\nTRIGGER:PT0M\nEND:VALARM",
                "midnight-span" to "UID:z13\nDTSTART;TZID=Asia/Shanghai:20261231T230000\nDTEND;TZID=Asia/Shanghai:20270101T010000\nSUMMARY:s13",
                "monthly-31" to "UID:z14\nDTSTART:20261231T010000Z\nDTEND:20261231T020000Z\nSUMMARY:s14\nRRULE:FREQ=MONTHLY;BYMONTHDAY=31",
                "count-daily" to "UID:z15\nDTSTART;TZID=Asia/Shanghai:20261221T080000\nDTEND;TZID=Asia/Shanghai:20261221T083000\nSUMMARY:s15\nRRULE:FREQ=DAILY;COUNT=5"
            )
            for ((name, body) in cases) server.touch(collection + name + ".ics", ics(body))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            val first = sync()
            val idle = sync()
            check("q06 zoo first sync pulls all ${cases.size}", first.pulled == cases.size && first.skipped == 0, "$first notes=${first.notes}")
            check("q06 zoo idle", idle == Stats(), "$idle notes=${idle.notes}")
            val dao = db.EventsDao()
            val snapshot = server.map.toMap()
            for (e in dao.getAllEvents().filter { it.parentId == 0L }) dao.update(e.copy(title = e.title + "!"))
            val push = sync()
            check("q06 zoo title edit pushes all", push.pushed == cases.size && push.skipped == 0 && push.conflicts == 0, "$push notes=${push.notes}")
            for ((name, _) in cases) {
                val href = collection + name + ".ics"
                val a = snapshot.getValue(href).ics.lines().filter { it.startsWith("DTSTART") || it.startsWith("DTEND") || it.startsWith("DURATION") || it.startsWith("RRULE") || it.startsWith("EXDATE") || it.startsWith("TRIGGER") }
                val b = server.map.getValue(href).ics.lines().filter { it.startsWith("DTSTART") || it.startsWith("DTEND") || it.startsWith("DURATION") || it.startsWith("RRULE") || it.startsWith("EXDATE") || it.startsWith("TRIGGER") }
                org.junit.Assert.assertEquals(name, a, b)
            }
            val again = sync()
            check("q06 zoo idle after edit", again == Stats(), "$again notes=${again.notes}")
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val travel = sync()
            check("q06 zoo idle after travel", travel == Stats(), "$travel notes=${travel.notes}")
        }
    }

    /** q07: new timed events created on the phone: what exactly goes to the server. */
    @Test fun q07_newLocalEventWireFormat() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val start = LocalDate.of(2026, 12, 22).atTime(10, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
            db.EventsDao().insertOrUpdate(Event(null, start, start + 3600, "local timed", timeZone = "Asia/Shanghai", calendarId = cal, reminder1Minutes = 0))
            Sync(ctx, db, cal, collection, server).run()
            val out = server.map.values.single().ics
            log("q07 wire format:\n$out")
            check("q07 TZID used without a VTIMEZONE block (RFC 5545 requires one)", !("TZID=" in out && "BEGIN:VTIMEZONE" !in out), "TZID present, VTIMEZONE absent")
        }
    }

    /** q09: a series already has one moved occurrence; the phone then changes the time of the whole series. */
    @Test fun q09_seriesTimeChangeWithExistingOverride() = db { db, cal, server ->
        zone("Asia/Shanghai") {
            val href = collection + "s.ics"
            val two = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\nUID:s\r\nDTSTART;TZID=Asia/Shanghai:20261221T090000\r\nDTEND;TZID=Asia/Shanghai:20261221T100000\r\nSUMMARY:weekly\r\nRRULE:FREQ=WEEKLY\r\nEND:VEVENT\r\nBEGIN:VEVENT\r\nUID:s\r\nRECURRENCE-ID;TZID=Asia/Shanghai:20261228T090000\r\nDTSTART;TZID=Asia/Shanghai:20261228T150000\r\nDTEND;TZID=Asia/Shanghai:20261228T160000\r\nSUMMARY:weekly moved\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
            server.touch(href, two)
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            sync()
            val dao = db.EventsDao()
            val root = dao.getAllEvents().single { it.parentId == 0L }
            dao.update(root.copy(startTS = root.startTS + 3600, endTS = root.endTS + 3600))
            val s = sync()
            val out = server.map.getValue(href).ics
            log("q09 after moving the whole series one hour later: $s\n$out")
            check("q09 master moved to 10:00", "DTSTART;TZID=Asia/Shanghai:20261221T100000" in out)
            check("q09 RECURRENCE-ID follows the new series time (10:00)", "RECURRENCE-ID;TZID=Asia/Shanghai:20261228T100000" in out,
                out.lines().filter { it.startsWith("RECURRENCE-ID") }.toString())
            check("q09 idle", sync() == Stats())
        }
    }

    /** q08: both sides edit, then the saved conflict copy must not multiply or sync. */
    @Test fun q08_conflictCopyOnce() = db { db, cal, server ->
        val href = collection + "c.ics"
        fun body(t: String) = ics("UID:c\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:$t")
        server.touch(href, body("orig"))
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        sync()
        val dao = db.EventsDao()
        repeat(3) { round ->
            val e = dao.getAllEventsWithCalendarIds(listOf(cal)).single()
            dao.update(e.copy(title = "phone $round"))
            server.touch(href, body("server $round"))
            sync(); sync()
        }
        val copies = dao.getAllEvents().filter { it.calendarId != cal }
        check("q08 three conflicts give three local copies, one server resource", copies.size == 3 && server.map.size == 1 && server.puts == 0, "copies=${copies.map { it.title }} resources=${server.map.size} puts=${server.puts}")
        check("q08 one conflict calendar", db.CalendarsDao().getCalendars().count { it.title.startsWith("同步冲突") } == 1)
    }

    @Test fun localEditsSurviveAChangeInValidatorStrength() = db { db, id, server ->
        val href = collection + "one.ics"
        server.touch(href, ics("UID:one\nDTSTART:20271002T010000Z\nDTEND:20271002T020000Z\nSUMMARY:before"))
        fun sync() = Sync(ctx, db, id, collection, server).run()
        org.junit.Assert.assertEquals(1, sync().pulled)
        val row = db.EventsDao().getAllEventsWithCalendarIds(listOf(id)).single()
        db.EventsDao().update(row.copy(title = "after"))
        val first = server.map.getValue(href)
        server.map[href] = first.copy(etag = "W/" + first.etag)
        org.junit.Assert.assertEquals(Stats(pushed = 1), sync())
        org.junit.Assert.assertTrue(server.map.getValue(href).ics.contains("SUMMARY:after"))
        val current = server.map.getValue(href)
        server.map[href] = current.copy(etag = "W/" + current.etag)
        org.junit.Assert.assertEquals(Stats(), sync())
        server.map[href] = server.map.getValue(href).copy(ics = current.ics.replace("SUMMARY:after","SUMMARY:remote"))
        org.junit.Assert.assertEquals(1, sync().pulled)
        org.junit.Assert.assertEquals("remote", db.EventsDao().getEventWithId(row.id!!)!!.title)
    }

    @Test fun selectedCalendarsStayIndependent() = db { db, firstId, left ->
        val secondId = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Second", 0))
        val a = CloudBook(firstId, collection, "工作")
        val b = CloudBook(secondId, SERVER + "calendars/test/home/", "家庭")
        val right = Server()
        val dao = db.EventsDao()
        fun entry(title: String) = ics("UID:same-id\nDTSTART:20271002T010000Z\nDTEND:20271002T020000Z\nSUMMARY:$title")
        left.touch(a.url + "x.ics", entry("a"))
        right.touch(b.url + "x.ics", entry("b"))
        fun run(vararg books: CloudBook) = syncBooks(books.toList()) {
            Sync(ctx, db, it.id, it.url, if (it == a) left else right).run()
        }
        fun rows(book: CloudBook) = dao.getAllEventsWithCalendarIds(listOf(book.id))
        org.junit.Assert.assertEquals(2, run(a,b).pulled)
        org.junit.Assert.assertEquals("a", rows(a).single().title)
        org.junit.Assert.assertEquals("b", rows(b).single().title)
        dao.update(rows(a).single().copy(title = "left"))
        dao.update(rows(b).single().copy(title = "right"))
        org.junit.Assert.assertEquals(1, run(b).pushed)
        org.junit.Assert.assertEquals(0, left.puts)
        org.junit.Assert.assertTrue(right.map.values.single().ics.contains("SUMMARY:right"))
        org.junit.Assert.assertEquals(1, run(b,a).pushed)
        org.junit.Assert.assertTrue(left.map.values.single().ics.contains("SUMMARY:left"))
        val initial = rows(b).single()
        dao.insertOrUpdate(initial.copy(id = null, importId = "", title = "new"))
        val partial = syncBooks(listOf(a,b)) {
            if (it == a) throw HttpFailure(403)
            Sync(ctx, db, it.id, it.url, right).run()
        }
        org.junit.Assert.assertEquals(1, partial.skipped)
        org.junit.Assert.assertEquals(1, partial.pushed)
        org.junit.Assert.assertTrue(right.map.keys.all { it.startsWith(b.url) })
        org.junit.Assert.assertEquals(1, left.map.size)
        org.junit.Assert.assertEquals(2, right.map.size)
        dao.deleteEvents(listOf(initial.id!!))
        org.junit.Assert.assertEquals(1, run(a,b).pushed)
        org.junit.Assert.assertEquals(0, left.deletes)
        org.junit.Assert.assertEquals(1, right.deletes)
        left.map.clear()
        org.junit.Assert.assertEquals(1, run(a,b).pulled)
        org.junit.Assert.assertTrue(rows(a).isEmpty())
        org.junit.Assert.assertEquals("new", rows(b).single().title)
        org.junit.Assert.assertEquals(Stats(), run(a,b))
    }

    @Test fun upgradeSingleSelectionAndSwitchDefault() {
        val prefs = ctx.getSharedPreferences("mo_book_test", 0)
        val first = CloudBook(41, collection, "工作")
        val second = CloudBook(42, SERVER + "calendars/test/home/", "家庭")
        try {
            prefs.edit().clear().putLong("id", first.id).putString("url", first.url).putString("name", first.name).commit()
            org.junit.Assert.assertEquals(listOf(first), prefs.cloudBooks())
            val both = listOf(first, second)
            prefs.edit().books(both, second).commit()
            org.junit.Assert.assertEquals(both, prefs.cloudBooks())
            org.junit.Assert.assertEquals(second.id, prefs.getLong("id", -1))
            prefs.edit().books(listOf(first), first).commit()
            org.junit.Assert.assertEquals(listOf(first), prefs.cloudBooks())
        } finally { prefs.edit().clear().commit() }
    }

    @Test fun zoneDefinitionsSurviveEdits() {
        val start = Instant.parse("2027-03-10T15:00:00Z").epochSecond
        val event = Event(null, start, start + 3600, "DST", timeZone = "America/New_York", calendarId = 1L)
        val text = Icalendar.write(event, "dst")
        org.junit.Assert.assertTrue("BEGIN:DAYLIGHT" in text && "BEGIN:STANDARD" in text)
        org.junit.Assert.assertTrue("TZID:America/New_York" in text)
        val changed = Icalendar.write(event.copy(title = "renamed"), "dst", text)
        org.junit.Assert.assertEquals(1, changed.lines().count { it == "BEGIN:VTIMEZONE" })
        org.junit.Assert.assertEquals(start, Icalendar.read(changed, 1L).startTS)
    }
}
