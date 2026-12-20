package org.fossify.calendar.mo

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.Challenge
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.fossify.calendar.R
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.WEEK
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class MoTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext
    private val collection = SERVER + "calendars/test/default/"
    private val uri = collection + "first.ics"
    private val initial = """
        BEGIN:VCALENDAR
        VERSION:2.0
        BEGIN:VEVENT
        UID:demo
        DTSTART;TZID=Asia/Shanghai:20261221T090000
        DTEND;TZID=Asia/Shanghai:20261221T100000
        SUMMARY:会议
        X-PRIVATE:keep
        RRULE:FREQ=WEEKLY;BYDAY=MO,WE;COUNT=4
        EXDATE;TZID=Asia/Shanghai:20261223T090000
        BEGIN:VALARM
        ACTION:DISPLAY
        TRIGGER:-PT15M
        DESCRIPTION:提醒
        END:VALARM
        END:VEVENT
        END:VCALENDAR
    """.trimIndent()
    private class Server : Remote {
        val map = mutableMapOf<String, Resource>()
        var version = 1
        var offline = false
        override fun list(): Map<String, Resource> = if (offline) throw java.io.IOException() else map.toMap()
        override fun put(url: String, ics: String, etag: String?): Resource {
            assertEquals(map[url]?.etag, etag)
            val value = Resource((version++).toString(), ics)
            map[url] = value
            return value
        }
        override fun gone(url: String) = url !in map
        override fun delete(url: String, etag: String) {
            assertEquals(map[url]?.etag, etag)
            map.remove(url)
        }
    }

    @Test fun syncRoundTripAndOfflineConflicts() {
        val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
        try {
            val local = db.EventsDao()
            val cal = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Test", 0))
            val server = Server()
            server.put(uri, initial.replace("TRIGGER:-PT15M","TRIGGER:PT0S").replace("202612", "202012"), null)
            fun sync() = Sync(ctx, db, cal, collection, server).run()
            assertEquals(1, sync().pulled)
            assertEquals(0, sync().pushed)
            val event = local.getAllEvents().single()
            assertEquals("会议", event.title)
            event.title = "离线修改"
            local.update(event)
            server.offline = true
            assertTrue(runCatching { sync() }.isFailure)
            server.offline = false
            assertEquals(1, sync().pushed)
            assertTrue(server.map[uri]!!.ics.contains("SUMMARY:离线修改"))
            val after = server.map.getValue(uri)
            server.put(uri, after.ics.replace("离线修改", "新的标题"), after.etag)
            assertEquals(1, sync().pulled)
            assertEquals("新的标题", local.getAllEvents().single().title)
            val another = local.insertOrUpdate(Event(null, event.startTS, event.endTS, "新建", calendarId = cal))
            assertEquals(1, sync().pushed)
            assertEquals(2, server.map.size)
            local.deleteEvents(listOf(another))
            assertEquals(1, sync().pushed)
            assertEquals(1, server.map.size)
            local.update(event.copy(title = "仅本地"))
            server.put(uri, initial, server.map[uri]!!.etag)
            assertEquals(1, sync().conflicts)
            assertTrue(local.getAllEvents().any { it.title == "仅本地（冲突副本）" && it.calendarId != cal })
            assertEquals(initial, server.map[uri]!!.ics)
            assertEquals(Stats(), sync())
            server.map.clear()
            assertEquals(1, sync().pulled)
            assertTrue(local.getAllEventsWithCalendarIds(listOf(cal)).isEmpty())
        } finally { db.close() }
    }

    @Test fun lostCreateResponseAndOfflineEdit() {
        val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
        try {
            val calendar = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Test", 0))
            val server = Server()
            val flaky = object : Remote by server {
                override fun put(url: String, ics: String, etag: String?): Resource {
                    server.put(url, ics, etag)
                    throw java.io.IOException("response lost after successful upload")
                }
            }
            val id = db.EventsDao().insertOrUpdate(Event(null, 1600000000, 1600003600, "会议", calendarId = calendar))
            assertTrue(runCatching { Sync(ctx, db, calendar, collection, flaky).run() }.exceptionOrNull() is java.io.IOException)
            db.EventsDao().update(db.EventsDao().getEventWithId(id)!!.copy(title = "离线修改"))
            val stats = Sync(ctx, db, calendar, collection, server).run()
            assertEquals(0, stats.conflicts)
            assertEquals(1, stats.pushed)
            assertEquals("离线修改", Icalendar.read(server.map.values.single().ics, calendar).title)
            assertEquals(Stats(), Sync(ctx, db, calendar, collection, server).run())
        } finally { db.close() }
    }

    @Test fun calendarCodec() {
        val e = Icalendar.read(initial, 2)
        assertEquals(15, e.reminder1Minutes)
        assertEquals(WEEK, e.repeatInterval)
        assertEquals(5, e.repeatRule)
        assertEquals(-4L, e.repeatLimit)
        assertEquals(listOf("20261223"), e.repetitionExceptions)
        e.title = "组会，研讨会😀;".repeat(14)
        e.description = "第一行\n第二行, 反斜线\\"
        val edited = Icalendar.write(e, "", initial)
        assertTrue(edited.contains("X-PRIVATE:keep"))
        assertTrue(edited.contains("DTSTART;TZID=Asia/Shanghai:20261221T090000"))
        assertTrue(edited.lines().all { it.toByteArray().size <= 75 })
        assertEquals(e.title, Icalendar.read(edited, 2).title)
        assertEquals(e.description, Icalendar.read(edited, 2).description)
        val all = "BEGIN:VCALENDAR\nBEGIN:VEVENT\nUID:day\nDTSTART;VALUE=DATE:20261222\nDTEND;VALUE=DATE:20261224\nEND:VEVENT\nEND:VCALENDAR"
        val fullDay = Icalendar.read(all, 2)
        assertTrue(fullDay.getIsAllDay())
        assertTrue(Icalendar.write(fullDay, "day").contains("DTEND;VALUE=DATE:20261224"))
        assertTrue(runCatching { Icalendar.read(initial + initial, 2) }.isFailure)
    }

    @Test fun discoveryAndAuth() {
        val xml = """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav.php/a</d:href></d:response></d:multistatus>"""
        assertEquals("/dav.php/a", multistatus(xml).single().tags("href").single().textContent)
        assertTrue(runCatching { multistatus("<!DOCTYPE root>" + xml) }.isFailure)
        val req = Request.Builder().url(collection).method("REPORT", "<query/>".toRequestBody()).build()
        val challenge = Challenge("Digest", mapOf("realm" to "BaikalDAV", "nonce" to "abc", "qop" to "auth"))
        val result = digestHeader(req, challenge, "demo", "secret_demo")
        assertTrue(result.contains("uri=\"/dav.php/calendars/test/default/\""))
        assertTrue(result.contains("nc=00000001"))
        assertFalse(result.contains("secret_demo"))
        val token = Vault.seal("test模拟密码")
        assertEquals("test模拟密码", Vault.open(token))
    }

    @Test fun monthLayout() {
        val leap = monthCells(LocalDate.of(2024, 2, 1))
        assertEquals(42, leap.size)
        assertEquals(LocalDate.of(2024, 1, 29), leap.first())
        assertEquals(29, leap.count { it.monthValue == 2 })
        assertEquals(31, monthCells(LocalDate.of(2026, 3, 31)).count { it.monthValue == 3 })
    }

    @Test fun widgetWithExamples() {
        val day = LocalDate.now()
        val begin = day.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        val originalCalendars = ctx.config.displayCalendars.toSet()
        val id = ctx.eventsHelper.insertOrUpdateCalendarSync(CalendarEntity(null, "组件测试", 0xff3982e2.toInt()))
        val samples = listOf(Triple("课题组例会", 9, 0xff4089ee.toInt()), Triple("实验数据整理",14,0xff20aa89.toInt()), Triple("论文讨论",16,0xfff1963c.toInt()))
        val ids = samples.map { (title, hour, color) ->
            ctx.eventsDB.insertOrUpdate(Event(null, begin + hour * 3600, begin + (hour + 1) * 3600, title, color = color, calendarId = id))
        }
        try {
            ctx.config.displayCalendars = setOf(id.toString())
            for (night in listOf(false,true)) {
                val conf = Configuration(ctx.resources.configuration)
                conf.uiMode = (conf.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
                val host = ctx.createConfigurationContext(conf)
                val views = AgendaWidget().render(host, 1, day, 230)
                runner.runOnMainSync {
                    val root = views.apply(host, FrameLayout(host))
                    val scale = host.resources.displayMetrics.density
                    fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp * scale).toInt(),View.MeasureSpec.EXACTLY)
                    root.measure(spec(364),spec(230))
                    root.layout(0,0,root.measuredWidth,root.measuredHeight)
                    assertEquals("课题组例会", root.findViewById<TextView>(R.id.mo_title).text.toString())
                    val bitmap = Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
                    root.draw(Canvas(bitmap))
                    val grid = root.findViewById<android.view.ViewGroup>(R.id.mo_grid)
                    val row = grid.getChildAt(2) as android.view.ViewGroup
                    val cell = row.getChildAt(0) as TextView
                    assertTrue(cell.text.toString().toInt() in 1..31)
                    val x = grid.left + (grid.parent as View).left + row.left + cell.left
                    val y = grid.top + (grid.parent as View).top + row.top + cell.top
                    val pixels = IntArray(cell.width * cell.height)
                    bitmap.getPixels(pixels, 0, cell.width, x, y, cell.width, cell.height)
                    assertTrue("Day text must be drawn", pixels.distinct().size > 4)
                    File(ctx.filesDir, if(night) "night.png" else "light.png").outputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG,100,it)
                    }
                }
            }
        } finally {
            if (InstrumentationRegistry.getArguments().getString("keepExamples") == "yes") {
                ctx.config.displayCalendars = originalCalendars + id.toString()
            } else {
                ctx.eventsDB.deleteEvents(ids)
                ctx.calendarsDB.deleteCalendars(listOf(ctx.calendarsDB.getCalendarWithId(id)!!))
                ctx.config.displayCalendars = originalCalendars
            }
        }
    }
}
