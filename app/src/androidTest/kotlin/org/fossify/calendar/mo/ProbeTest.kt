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
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.TimeZone

/** Executable regression cases derived from the supplied audit probes. */
@RunWith(AndroidJUnit4::class)
class ProbeTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val collection = SERVER + "calendars/test/default/"
    private fun log(s: String) = Log.i("PROBE", s)

    private class Server : Remote {
        val map = mutableMapOf<String, Resource>()
        var version = 1
        override fun list(): Map<String, Resource> = map.toMap()
        override fun put(url: String, ics: String, etag: String?): Resource {
            if (map[url]?.etag != etag) throw HttpFailure(412)
            val value = Resource("\"" + (version++) + "\"", ics)
            map[url] = value
            return value
        }
        fun touch(url: String, ics: String) { map[url] = Resource("\"" + (version++) + "\"", ics) }
        override fun gone(url: String) = url !in map
        override fun delete(url: String, etag: String) {
            if (map[url]?.etag != etag) throw HttpFailure(412)
            map.remove(url)
        }
    }

    private fun ics(body: String) = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n" + body.trim().lines().joinToString("\r\n") { it.trim() } +
        "\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"

    private fun db(block: (EventsDatabase, Long, Server) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
        try {
            val cal = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Test", 0))
            block(db, cal, Server())
        } finally { db.close() }
    }

    @Test fun p01_conflictPreservesBoth() = db { db, cal, server ->
        val href = collection + "a.ics"
        server.touch(href, ics("UID:a\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:orig"))
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        sync()
        val e = db.EventsDao().getAllEvents().single()
        db.EventsDao().update(e.copy(title = "phone edit"))
        server.touch(href, ics("UID:a\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:server edit"))
        assertEquals(1, sync().conflicts)
        repeat(2) { assertEquals(Stats(), sync()) }
        assertEquals("server edit", db.EventsDao().getAllEventsWithCalendarIds(listOf(cal)).single().title)
        assertTrue(db.EventsDao().getAllEvents().any { it.calendarId != cal && it.title == "phone edit（冲突副本）" })
        assertEquals(1, server.map.size)
    }

    @Test fun p02_localDeleteVsServerEdit() = db { db, cal, server ->
        val href = collection + "a.ics"
        server.touch(href, ics("UID:a\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:orig"))
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        sync()
        db.EventsDao().deleteEvents(listOf(db.EventsDao().getAllEvents().single().id!!))
        server.touch(href, ics("UID:a\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:server edit"))
        assertEquals(1, sync().pulled)
        repeat(2) { assertEquals(Stats(), sync()) }
        assertEquals("server edit", db.EventsDao().getAllEvents().single().title)
    }

    @Test fun p03_serverDeleteVsLocalEdit() = db { db, cal, server ->
        val href = collection + "a.ics"
        server.touch(href, ics("UID:a\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:orig"))
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        sync()
        val e = db.EventsDao().getAllEvents().single()
        db.EventsDao().update(e.copy(title = "phone edit"))
        server.map.clear()
        assertEquals(1, sync().conflicts)
        repeat(2) { assertEquals(Stats(), sync()) }
        assertTrue(db.EventsDao().getAllEventsWithCalendarIds(listOf(cal)).isEmpty())
        assertEquals("phone edit（冲突副本）", db.EventsDao().getAllEvents().single().title)
        assertTrue(server.map.isEmpty())
    }

    @Test fun p04_recurrenceOverride() = db { db, cal, server ->
        val master = "UID:r\nDTSTART;TZID=Asia/Shanghai:20261221T090000\nDTEND;TZID=Asia/Shanghai:20261221T100000\nSUMMARY:weekly\nRRULE:FREQ=WEEKLY"
        val two = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nBEGIN:VEVENT\r\n" + master.replace("\n", "\r\n") + "\r\nEND:VEVENT\r\nBEGIN:VEVENT\r\nUID:r\r\nRECURRENCE-ID;TZID=Asia/Shanghai:20261228T090000\r\nDTSTART;TZID=Asia/Shanghai:20261228T110000\r\nDTEND;TZID=Asia/Shanghai:20261228T120000\r\nSUMMARY:weekly moved\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
        server.touch(collection + "r.ics", two)
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        assertEquals(1, sync().pulled)
        val dao = db.EventsDao()
        assertEquals(2, dao.getAllEvents().size)
        server.touch(collection + "r.ics", ics(master))
        assertEquals(1, sync().pulled)
        assertEquals(1, dao.getAllEvents().size)
        server.touch(collection + "r.ics", two)
        assertEquals(1, sync().pulled)
        assertEquals(Stats(), sync())
        val root = dao.getAllEvents().single { it.parentId == 0L }
        val child = dao.getAllEvents().single { it.parentId == root.id }
        assertEquals("weekly moved", child.title)
        assertEquals(listOf("20261228"), root.repetitionExceptions)
        dao.update(root.copy(title = "phone rename"))
        assertEquals(1, sync().pushed)
        assertTrue(server.map.values.single().ics.contains("SUMMARY:phone rename"))
        assertTrue(server.map.values.single().ics.contains("SUMMARY:weekly moved"))
        dao.update(child.copy(title = "child edit"))
        assertEquals(1, sync().pushed)
        assertTrue(server.map.values.single().ics.contains("SUMMARY:child edit"))
        assertEquals(Stats(), sync())
    }

    @Test fun p05_zeroMinuteReminderRoundTrip() {
        val e = Event(null, 1798000000, 1798003600, "r", reminder1Minutes = 0, reminder2Minutes = 30, calendarId = 1)
        val out = Icalendar.write(e, "u1")
        val back = Icalendar.read(out, 1)
        assertTrue("TRIGGER:PT0S" in out)
        for (zero in listOf("PT0S","PT0M","-PT0M","P0D")) {
            val parsed = Icalendar.read(out.replace("PT0S",zero),1)
            assertEquals(0,parsed.reminder1Minutes)
            assertEquals(30,parsed.reminder2Minutes)
        }
        assertEquals(Icalendar.fingerprint(e), Icalendar.fingerprint(back))
    }

    @Test fun p06_stableDates() = db { db, cal, server ->
        val saved = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val href = collection + "d.ics"
            server.touch(href, ics("UID:d\nDTSTART;VALUE=DATE:20261225\nDTEND;VALUE=DATE:20261226\nSUMMARY:xmas"))
            server.touch(collection + "t.ics", ics("UID:t\nDTSTART;TZID=Asia/Shanghai:20261221T090000\nDTEND;TZID=Asia/Shanghai:20261221T100000\nSUMMARY:weekly\nRRULE:FREQ=WEEKLY\nEXDATE;TZID=Asia/Shanghai:20261228T090000"))
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            val first = sync()
            val idle = sync()
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            val after = sync()
            assertEquals(2, first.pulled)
            assertEquals(Stats(), idle)
            assertEquals(Stats(), after)
            assertTrue("DTSTART;VALUE=DATE:20261225" in server.map.getValue(href).ics)
            assertTrue("DTEND;VALUE=DATE:20261226" in server.map.getValue(href).ics)
        } finally { TimeZone.setDefault(saved) }
    }

    @Test fun p07_parserRejections() {
        val cases = linkedMapOf(
            "allDay DTEND==DTSTART" to "UID:x\nDTSTART;VALUE=DATE:20261225\nDTEND;VALUE=DATE:20261225\nSUMMARY:s",
            "allDay no DTEND" to "UID:x\nDTSTART;VALUE=DATE:20261225\nSUMMARY:s",
            "windows TZID" to "UID:x\nDTSTART;TZID=China Standard Time:20261221T090000\nDTEND;TZID=China Standard Time:20261221T100000\nSUMMARY:s",
            "last friday BYSETPOS" to "UID:x\nDTSTART:20261225T010000Z\nDTEND:20261225T020000Z\nSUMMARY:s\nRRULE:FREQ=MONTHLY;BYDAY=FR;BYSETPOS=-1",
            "monthly 2TU" to "UID:x\nDTSTART:20261208T010000Z\nDTEND:20261208T020000Z\nSUMMARY:s\nRRULE:FREQ=MONTHLY;BYDAY=2TU",
            "monthly -1FR" to "UID:x\nDTSTART:20261225T010000Z\nDTEND:20261225T020000Z\nSUMMARY:s\nRRULE:FREQ=MONTHLY;BYDAY=-1FR",
            "yearly" to "UID:x\nDTSTART;VALUE=DATE:20260301\nDTEND;VALUE=DATE:20260302\nSUMMARY:s\nRRULE:FREQ=YEARLY",
            "weekdays" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nRRULE:FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR",
            "biweekly until" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nRRULE:FREQ=WEEKLY;INTERVAL=2;BYDAY=MO;UNTIL=20270301T000000Z",
            "daily count" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nRRULE:FREQ=DAILY;COUNT=5",
            "monthday 31" to "UID:x\nDTSTART:20261231T010000Z\nDTEND:20261231T020000Z\nSUMMARY:s\nRRULE:FREQ=MONTHLY;BYMONTHDAY=31",
            "RDATE" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nRDATE:20261223T010000Z",
            "ALTREP colon" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nDESCRIPTION;ALTREP=\"cid:part1@example\":Real text",
            "absolute alarm" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nBEGIN:VALARM\nACTION:DISPLAY\nTRIGGER;VALUE=DATE-TIME:20261221T000000Z\nEND:VALARM",
            "allday alarm 9am day before" to "UID:x\nDTSTART;VALUE=DATE:20261225\nDTEND;VALUE=DATE:20261226\nSUMMARY:s\nBEGIN:VALARM\nACTION:DISPLAY\nTRIGGER:-PT15H\nEND:VALARM",
            "alarm 1 day" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:s\nBEGIN:VALARM\nACTION:DISPLAY\nTRIGGER:-P1D\nEND:VALARM",
            "floating time" to "UID:x\nDTSTART:20261221T090000\nDTEND:20261221T100000\nSUMMARY:s",
            "duration" to "UID:x\nDTSTART:20261221T010000Z\nDURATION:PT1H30M\nSUMMARY:s",
            "multi-day allday" to "UID:x\nDTSTART;VALUE=DATE:20261225\nDTEND;VALUE=DATE:20261228\nSUMMARY:s",
            "lowercase escapes" to "UID:x\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:a\\, b\\; c\\\\ d\\N e"
        )
        for ((name, body) in cases) {
            val series = Series.read(ics(body), 1)
            val e = series.root
            assertFalse(name, series.preview)
            assertTrue(name,e.endTS >= e.startTS)
            when (name) {
                "ALTREP colon" -> assertEquals("Real text",e.description)
                "windows TZID" -> assertEquals("Asia/Shanghai",e.timeZone)
                "RDATE" -> assertEquals(1,series.children.size)
                "last friday BYSETPOS" -> assertTrue("BYDAY=-1FR" in Icalendar.write(e,"x"))
                "absolute alarm" -> assertEquals(60,e.reminder1Minutes)
                "duration" -> assertEquals(5400L, e.endTS - e.startTS)
            }
        }
    }

    @Test fun p08_dstRecurringEditKeepsZone() {
        val src = ics("UID:n\nDTSTART;TZID=America/New_York:20261005T090000\nDTEND;TZID=America/New_York:20261005T100000\nSUMMARY:standup\nRRULE:FREQ=WEEKLY")
        val e = Icalendar.read(src, 1)
        val moved = e.copy(startTS = e.startTS + 3600, endTS = e.endTS + 3600)
        val out = Icalendar.write(moved, "", src)
        assertTrue(out, "DTSTART;TZID=America/New_York:20261005T100000" in out)
        assertEquals("America/New_York",e.timeZone)
    }

    @Test fun p09_childOccurrenceUpload() = db { db, cal, server ->
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        val dao = db.EventsDao()
        val parent = dao.insertOrUpdate(Event(null, 1798000000, 1798003600, "series", repeatInterval = 604800, repeatRule = 1, calendarId = cal))
        sync()
        val p = dao.getEventWithId(parent)!!
        dao.update(p.copy(repetitionExceptions = listOf("20270103")))
        dao.insertOrUpdate(Event(null, 1798000000 + 604800 + 7200, 1798003600 + 604800 + 7200, "series moved", parentId = parent, calendarId = cal))
        val s = sync()
        assertEquals(1,s.pushed)
        val out = server.map.values.single().ics
        assertTrue("RECURRENCE-ID" in out)
        val decoded = Series.read(out,cal)
        assertEquals("series moved",decoded.children.single().title)
        assertEquals(Stats(),sync())
    }

    @Test fun p10_tasksAndLocalAllDay() = db { db, cal, server ->
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        val dao = db.EventsDao()
        dao.insertOrUpdate(Event(null, 1798000000, 1798000000, "todo", type = 1, calendarId = cal))
        val day = java.time.LocalDate.of(2026, 12, 25).atStartOfDay(java.time.ZoneId.systemDefault()).toEpochSecond()
        dao.insertOrUpdate(Event(null, day, day, "allday local", flags = FLAG_ALL_DAY, calendarId = cal))
        val s = sync()
        assertEquals(1,s.pushed)
        assertTrue("DTEND;VALUE=DATE:20261226" in server.map.values.single().ics)
    }

    @Test fun p11_manyEventsTiming() = db { db, cal, server ->
        for (i in 0 until 2000) server.touch(collection + "e$i.ics", ics("UID:e$i\nDTSTART:20261221T010000Z\nDTEND:20261221T020000Z\nSUMMARY:event $i\nDESCRIPTION:" + "x".repeat(200)))
        fun sync() = Sync(ctx, db, cal, collection, server).run()
        val t0 = System.currentTimeMillis(); val a = sync(); val t1 = System.currentTimeMillis(); val b = sync(); val t2 = System.currentTimeMillis()
        assertEquals(2000,a.pulled)
        assertEquals(Stats(),b)
        log("p11 2000 events first=$a ${t1 - t0}ms idle=$b ${t2 - t1}ms")
    }

    @Test fun itemFailuresDoNotBlockOtherChanges() = db { db, cal, server ->
        val dao = db.EventsDao()
        val first = collection + "a.ics"
        server.touch(first,ics("UID:a\nDTSTART:20261221T010000Z\nSUMMARY:before"))
        Sync(ctx,db,cal,collection,server).run()
        dao.update(dao.getAllEvents().single().copy(title = "bad"))
        val rejecting = object : Remote by server {
            override fun put(url: String, ics: String, etag: String?): Resource {
                if (url == first || "SUMMARY:denied" in ics) throw HttpFailure(403)
                return server.put(url,ics,etag)
            }
        }
        server.touch(collection+"b.ics",ics("UID:b\nDTSTART:20261222T010000Z\nSUMMARY:remote"))
        for (name in listOf("denied","good")) dao.insertOrUpdate(Event(null,1600000000,1600003000,name,calendarId=cal))
        val sync = Sync(ctx,db,cal,collection,rejecting)
        val stats = sync.run()
        assertEquals(1,stats.pulled)
        assertEquals(1,stats.pushed)
        assertEquals(2,stats.skipped)
        assertEquals(2,sync.pending())
        assertTrue(stats.notes.any { "denied" in it && "403" in it })
        assertTrue(dao.getAllEvents().any { it.title=="remote" })
    }

    @Test fun formatIssuesDoNotStopTransfersOrBecomeCalendarFailures() = db { db, cal, server ->
        val dao = db.EventsDao()
        val bad = collection + "bad.ics"
        server.touch(bad, ics("UID:bad\nSUMMARY:private-title"))
        server.touch(collection + "ok.ics", ics("UID:ok\nDTSTART:2026-12-21T01:00Z\nSUMMARY:download"))
        dao.insertOrUpdate(Event(null, 1600000000, 1600003000, "upload", calendarId = cal))
        fun run() = Sync(ctx, db, cal, collection, server).run()
        val result = run()
        assertEquals(1, result.pushed)
        assertEquals(1, result.pulled)
        assertEquals(SyncIssue("private-title", "缺少开始时间"), result.pendingItems.single())
        assertFalse(result.retry)
        assertEquals(setOf("download", "upload"), dao.getAllEvents().map { it.title }.toSet())
        val book = CloudBook(cal, collection, "work")
        val owner = CloudAccount(SERVER, "test", "unused", listOf(book), false)
        val quiet = syncAccounts(listOf(owner)) { syncBooks(it.books) { run() } }
        assertEquals(1, quiet.formatSkipped)
        val record = SyncRecord.cloud(1, 1, Trigger.MANUAL, quiet, false)
        assertEquals(SyncOutcome.PENDING, record.outcome)
        assertFalse("private-title" in record.detail)
        assertEquals(SyncOutcome.PENDING, SyncRecord.cloud(1, 1, Trigger.EDIT, result, false).outcome)
        quiet.issue("another account", "登录失败")
        assertEquals(SyncOutcome.FAILED, SyncRecord.cloud(1, 1, Trigger.MANUAL, quiet, false).outcome)
        server.touch(bad, ics("UID:bad\nSUMMARY:fixed\nDTSTART:20261221T0100Z"))
        assertEquals(Stats(pulled = 1), run())
        assertEquals(Stats(), run())
        assertEquals(1, dao.getAllEvents().count { it.title == "fixed" })
        assertEquals(3, server.map.size)
    }

    @Test fun incompleteAndInvalidUpdatesPreserveTheLastGoodCopy() = db { db, cal, server ->
        val first = collection + "a.ics"
        val original = ics("UID:a\nDTSTART:20261221T010000Z\nSUMMARY:previous")
        server.touch(first, original)
        fun run() = Sync(ctx, db, cal, collection, server).run()
        run()
        val before = db.bindings().all(cal).single()
        val dao = db.EventsDao()
        for (broken in listOf(Resource(before.etag, ""), Resource("", original),
            Resource("changed", original.replace("20261221", "20260230")),
            Resource("changed2", original.replace("UID:a", "UID:")))) {
            server.map[first] = broken
            assertEquals(1, run().formatSkipped)
            assertEquals(before, db.bindings().all(cal).single())
            assertEquals("previous", dao.getAllEvents().single().title)
            assertEquals(broken, server.map[first])
        }
        server.touch(first, original.replace("previous", "recovered"))
        assertEquals(1, run().pulled)
        assertEquals(before.eventId, dao.getAllEvents().single().id)
        assertEquals("recovered", dao.getAllEvents().single().title)
    }

    @Test fun invalidLocalExceptionCannotAbortTheBatchComparison() = db { db, cal, server ->
        val dao = db.EventsDao()
        val href = collection + "series.ics"
        server.touch(href, ics("UID:a\nDTSTART:20261221T010000Z\nSUMMARY:series\nRRULE:FREQ=DAILY;COUNT=5"))
        fun run() = Sync(ctx, db, cal, collection, server).run()
        run()
        val root = dao.getAllEvents().single()
        dao.update(root.copy(repetitionExceptions = listOf("bad-date")))
        server.touch(collection + "new.ics", ics("UID:b\nDTSTART:20261222T010000Z\nSUMMARY:new"))
        dao.insertOrUpdate(Event(null, 1600000000, 1600003000, "upload", calendarId = cal))
        val result = run()
        assertEquals(1, result.pushed)
        assertEquals(1, result.pulled)
        assertEquals(root.id, result.pendingItems.single().localId)
        assertFalse("bad-date" in server.map.getValue(href).ics)
        dao.update(root.copy(repetitionExceptions = listOf("20261222")))
        assertEquals(Stats(pushed = 1), run())
        assertEquals(Stats(), run())
        assertEquals(3, server.map.size)
    }

    @Test fun rejectedCreateCanBeCorrectedInPlaceWithoutDuplicateUpload() = db { db, cal, server ->
        val dao = db.EventsDao()
        val local = dao.insertOrUpdate(Event(null, 1600000000, 1600003000, "bad", calendarId = cal))
        dao.insertOrUpdate(Event(null, 1600000000, 1600003000, "good", calendarId = cal))
        val transport = object : Remote by server {
            override fun put(url: String, ics: String, etag: String?): Resource {
                if ("SUMMARY:bad" in ics) throw HttpFailure(422)
                return server.put(url, ics, etag)
            }
        }
        fun run() = Sync(ctx, db, cal, collection, transport).run()
        val rejected = run()
        assertEquals(1, rejected.pushed)
        assertEquals(local, rejected.pendingItems.single().localId)
        val href = db.bindings().all(cal).single { it.eventId == local }.href
        dao.update(dao.getEventWithId(local)!!.copy(title = "fixed"))
        assertEquals(Stats(pushed = 1), run())
        assertTrue("SUMMARY:fixed" in server.map.getValue(href).ics)
        assertEquals(Stats(), run())
        assertEquals(2, server.map.size)
    }

    @Test fun dateCompatibilityPreservesUtcAndAllDayMeaning() {
        val expected = Icalendar.timestamp("20261221T010000Z", "")
        for (date in listOf("2026-12-21T01:00:00Z", "20261221T0100Z", " 2026-12-21t01:00z ")) {
            val event = Icalendar.read(ics("UID:a\nDTSTART:$date\nSUMMARY:test"), 1)
            assertEquals(expected, event.startTS)
            assertEquals("UTC", event.timeZone)
        }
        val allDay = Icalendar.read(ics("UID:b\nDTSTART;VALUE=DATE:2026-12-21\nDTEND;VALUE=DATE:2026-12-22"), 1)
        assertTrue(allDay.getIsAllDay())
        assertEquals(Icalendar.timestamp("20261221", ""), allDay.startTS)
        for (date in listOf("2026-02-30", "20260230T010000Z", "20261221T240000Z", "12/11/2026"))
            assertTrue(runCatching { Icalendar.timestamp(date, "") }.isFailure)
    }

    @Test fun recurringDatesNormalizeWithoutDroppingExceptionsOrChangingTheServerCopy() = db { db, cal, server ->
        val href = collection + "daily.ics"
        val body = ics("UID:a\nDTSTART:2026-12-21T01:00Z\nSUMMARY:daily\nRRULE:FREQ=DAILY;UNTIL=2026-12-28T01:00Z\nEXDATE:2026-12-22T01:00Z")
        server.touch(href, body)
        fun run() = Sync(ctx, db, cal, collection, server).run()
        assertEquals(Stats(pulled = 1), run())
        val series = db.EventsDao().getAllEvents().single()
        assertEquals(listOf("20261222"), series.repetitionExceptions)
        assertEquals(Icalendar.timestamp("20261228T010000Z", ""), series.repeatLimit)
        assertEquals(Stats(), run())
        assertEquals(body, server.map.getValue(href).ics)
    }

    @Test fun destructiveBatchRequiresApproval() = db { db, cal, server ->
        repeat(25) { server.touch(collection+"$it.ics",ics("UID:$it\nDTSTART:20261222T010000Z\nSUMMARY:$it")) }
        fun sync() = Sync(ctx,db,cal,collection,server).run()
        sync()
        val dao = db.EventsDao()
        val phone = db.CalendarsDao().insertOrUpdate(CalendarEntity(null,"phone",0,caldavCalendarId=7))
        val local = db.CalendarsDao().insertOrUpdate(CalendarEntity(null,"local",0))
        dao.insertOrUpdate(Event(null,10,20,"phone",calendarId=phone))
        val keep = dao.insertOrUpdate(Event(null,10,20,"local",calendarId=local))
        assertEquals(listOf(keep),dao.localOnlyIds(listOf(local,cal,phone)))
        dao.deleteEvents(dao.getAllEventsWithCalendarIds(listOf(cal)).mapNotNull { it.id })
        assertEquals(25,sync().skipped)
        assertEquals(25,server.map.size)
    }

    @Test fun versionChangesDuringPut() = db { db, cal, server ->
        val href = collection+"race.ics"
        val before = ics("UID:race\nDTSTART:20261222T010000Z\nSUMMARY:before")
        server.touch(href,before)
        val race = object : Remote by server {
            override fun put(url: String, ics: String, etag: String?): Resource {
                server.touch(url,before.replace("before","remote"))
                throw HttpFailure(412)
            }
        }
        fun sync() = Sync(ctx,db,cal,collection,race).run()
        sync()
        val dao = db.EventsDao()
        dao.update(dao.getAllEvents().single().copy(title="local"))
        assertEquals(1,sync().conflicts)
        assertEquals(Stats(),sync())
        assertEquals("remote",dao.getAllEventsWithCalendarIds(listOf(cal)).single().title)
        assertEquals(2,dao.getAllEvents().size)
    }
    @Test fun midnightUsesLocalCalendarNot24Hours() {
        val zone = java.time.ZoneId.of("America/New_York")
        val now = java.time.LocalDate.of(2026,3,8).atStartOfDay(zone)
        assertEquals(23L*3600000,AgendaWidget.nextMidnight(now)-now.toInstant().toEpochMilli())
    }

    @Test fun unsupportedRulePreviewCannotDeleteRemote() = db { db,cal,server ->
        val href = collection + "custom.ics"
        val custom = ics("UID:custom\nDTSTART:20261221T010000Z\nSUMMARY:每年第20天\nRRULE:FREQ=YEARLY;BYYEARDAY=20")
        server.touch(href,custom)
        fun sync() = Sync(ctx,db,cal,collection,server).run()
        val stats = sync()
        assertEquals(1,stats.skipped)
        assertTrue(stats.notes.single().contains("每年第20天"))
        val item = db.EventsDao().getAllEvents().single()
        assertTrue(item.importId.startsWith("mo-preview-"))
        val idle = sync()
        assertEquals(Stats(), idle)
        assertEquals(item.title, idle.pendingItems.single().title)
        db.EventsDao().deleteEvents(listOf(item.id!!))
        sync()
        assertEquals(custom,server.map.getValue(href).ics)
        assertEquals(1,db.EventsDao().getAllEvents().size)
    }

    @Test fun recurrenceUnknownPropertiesSurviveEdit() {
        val custom = ics("UID:custom\nDTSTART:20261221T010000Z\nSUMMARY:首次\nRDATE:20261223T010000Z\nX-CLIENT:a")
        val parsed = Series.read(custom,1)
        parsed.root.title = "改名"
        val written = parsed.write("",custom)
        assertTrue(written, "X-CLIENT:a" in written)
        assertTrue(written, "RDATE" in written)
        assertEquals(1,Series.read(written,1).children.size)
    }

    @Test fun changingZoneRetainsAllDayLocalDisplayAndServerDates() = db { db,cal,server ->
        val originalZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"))
            val body = ics("UID:date\nDTSTART;VALUE=DATE:20261225\nDTEND;VALUE=DATE:20261227\nSUMMARY:旅行")
            server.touch(collection+"day.ics",body)
            fun sync() = Sync(ctx,db,cal,collection,server).run()
            sync()
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertEquals(Stats(),sync())
            val row = db.EventsDao().getAllEvents().single()
            assertEquals("2026-12-25",java.time.Instant.ofEpochSecond(row.startTS).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString())
            db.EventsDao().update(row.copy(title="旅行2"))
            assertEquals(1,sync().pushed)
            val text = server.map.values.single().ics
            assertTrue("DTSTART;VALUE=DATE:20261225" in text)
            assertTrue("DTEND;VALUE=DATE:20261227" in text)
        } finally { TimeZone.setDefault(originalZone) }
    }
}
