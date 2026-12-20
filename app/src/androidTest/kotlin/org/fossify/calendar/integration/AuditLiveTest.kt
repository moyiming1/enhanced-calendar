package org.fossify.calendar.integration

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.mo.*
import org.fossify.calendar.models.CalendarEntity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Opt-in, random UID. The test adapter cannot write outside its single resource. */
@RunWith(AndroidJUnit4::class)
class AuditLiveTest {
    @Test fun twoClientsOneTemporarySeries() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val serverArg = InstrumentationRegistry.getArguments().getString("caldavServer")
        assumeTrue(!serverArg.isNullOrBlank())
        val server = serverUrl(checkNotNull(serverArg))
        val input = File(ctx.cacheDir,"mo-live-input")
        assumeTrue(input.isFile && ctx.packageName.endsWith(".debug"))
        val (user,password) = try { input.readText().trimEnd().split(' ',limit=2) } finally { check(input.delete()) }
        val available = Dav(user,password, server = server).discover()
        android.util.Log.i("MoCalendarCheck", "Writable collections: " + available.count { it.writable })
        val calendar = available.single { it.url.endsWith("/default/") }
        check(calendar.writable)
        val a = Dav(user,password,calendar.url, server = server)
        val b = Dav(user,password,calendar.url, server = server)
        val uid = "MoCheck-" + UUID.randomUUID()
        val href = calendar.url + uid + ".ics"
        val db = Room.inMemoryDatabaseBuilder(ctx,EventsDatabase::class.java).build()
        val cal = db.CalendarsDao().insertOrUpdate(CalendarEntity(null,"audit",0))
        val remote = object : Remote {
            override fun list() = a.listCached(db.bindings().all(cal)).filterKeys { it == href }
            override fun gone(url: String): Boolean { check(url == href); return a.gone(url) }
            override fun put(url: String, ics: String, etag: String?): Resource {
                check(url == href && ics.contains("UID:$uid"))
                return a.put(url,ics,etag)
            }
            override fun delete(url: String, etag: String) = error("No delete expected")
        }
        fun sync() = Sync(ctx,db,cal,calendar.url,remote).run()
        fun root() = db.EventsDao().getAllEventsWithCalendarIds(listOf(cal)).single { it.parentId == 0L }
        val series = listOf("BEGIN:VCALENDAR","VERSION:2.0","PRODID:-//Mo Audit//CN","BEGIN:VEVENT",
            "UID:$uid","DTSTAMP:20200101T010000Z","DTSTART;TZID=Asia/Shanghai:20200106T090000",
            "DTEND;TZID=Asia/Shanghai:20200106T100000","RRULE:FREQ=WEEKLY;COUNT=3;BYDAY=MO",
            "SUMMARY:Audit initial","BEGIN:VALARM","ACTION:DISPLAY","DESCRIPTION:Alarm","TRIGGER:PT0M",
            "END:VALARM","END:VEVENT","END:VCALENDAR").joinToString("\r\n",postfix="\r\n")
        val moved = listOf("BEGIN:VEVENT","UID:$uid","DTSTAMP:20200101T010000Z",
            "RECURRENCE-ID;TZID=Asia/Shanghai:20200113T090000",
            "DTSTART;TZID=Asia/Shanghai:20200113T110000","DTEND;TZID=Asia/Shanghai:20200113T120000",
            "SUMMARY:Audit moved","END:VEVENT","END:VCALENDAR").joinToString("\r\n")
        check(b.gone(href))
        try {
            val created = b.put(href,series,null)
            assertEquals(1,sync().pulled)
            assertEquals(0,root().reminder1Minutes)
            db.EventsDao().update(root().copy(title="Audit local"))
            b.put(href,series.replace("Audit initial","Audit remote").replace("END:VCALENDAR",moved),created.etag)
            assertEquals(1,sync().conflicts)
            assertEquals("Audit remote",root().title)
            assertEquals(1,db.EventsDao().seriesChildren(root().id!!,cal).size)
            assertTrue(db.EventsDao().getAllEvents().any { it.title=="Audit local（冲突副本）" && it.calendarId!=cal })
            assertEquals(Stats(),sync())
            db.EventsDao().update(root().copy(title="Audit final", startTS=root().startTS+3600, endTS=root().endTS+3600))
            assertEquals(1,sync().pushed)
            val updated = b.list().getValue(href).ics
            assertTrue(updated.contains("BEGIN:VTIMEZONE"))
            assertTrue(updated.contains("RECURRENCE-ID;TZID=Asia/Shanghai:20200113T100000"))
            val received = Series.read(updated,cal)
            assertEquals("Audit final",received.root.title)
            assertEquals("Audit moved",received.children.single().title)
            assertEquals(0,received.root.reminder1Minutes)
            assertEquals(Stats(),sync())
        } finally {
            db.close()
            b.list()[href]?.let { check(it.ics.contains("UID:$uid")); b.delete(href,it.etag) }
            check(b.gone(href))
        }
    }
}
