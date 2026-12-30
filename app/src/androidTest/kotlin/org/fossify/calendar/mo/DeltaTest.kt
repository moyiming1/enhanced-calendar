package org.fossify.calendar.mo

import android.os.Debug
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DeltaTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val base = "https://calendar.example/"
    private val url = base + "work/"
    private val operations = mutableListOf<String>()
    private var token = "baseline"
    private var tokenError = false
    private var change = ""
    private var original = ""
    private var version = "v1"
    private var empty = false
    private var confirmedGone = false
    private var reportHook: (() -> Unit)? = null

    private fun wrap(data: String) = """<d:multistatus xmlns:d="DAV:" xmlns:c="urn:ietf:params:xml:ns:caldav">$data</d:multistatus>"""
    private fun entry(props: String) = """<d:response><d:href>/work/event.ics</d:href><d:propstat><d:prop>$props</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"""
    private fun event(text: String) = Event(null, 1789223400,1789227000,text)
    private fun client(): Dav {
        val builder = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val text = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            val reply = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            var code = 207
            val response = when {
                request.method == "PROPFIND" -> {
                    operations += "baseline"
                    wrap(entry("<d:sync-token>$token</d:sync-token>"))
                }
                request.method == "GET" -> {
                    operations += "confirm"
                    code = if (confirmedGone) 404 else 200
                    original
                }
                request.method == "PUT" -> {
                    operations += "write"
                    code = 204
                    reply.header("ETag","\"put\"")
                    original = text
                    ""
                }
                request.method == "DELETE" -> {
                    operations += "remove"
                    code = 204
                    ""
                }
                text.contains("sync-collection") -> {
                    operations += "delta"
                    assertEquals("0",request.header("Depth"))
                    reportHook?.invoke()
                    if (tokenError) code = 403
                    wrap(change + "<d:sync-token>$token</d:sync-token>")
                }
                else -> {
                    check(request.method == "REPORT")
                    val full = text.contains("calendar-data")
                    operations += when {
                        text.contains("multiget") -> "body"
                        full -> "full"
                        else -> "index"
                    }
                    val body = if (full) "<c:calendar-data><![CDATA[$original]]></c:calendar-data>" else ""
                    wrap(if (empty) "" else entry("<d:getetag>\"$version\"</d:getetag>$body"))
                }
            }
            reply.code(code).body(response.toResponseBody()).build()
        }
        return Dav("test", "fixture", url, builder, server = base)
    }

    private fun fixture(block: (EventsDatabase, Long, () -> Stats) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
        try {
            trackCalendarChanges(db.openHelper.writableDatabase)
            val id = db.CalendarsDao().insertOrUpdate(CalendarEntity(null,"演示", 0))
            original = Icalendar.write(event("initial"),"event")
            val run = { Sync(ctx,db,id,url,client(), incremental = true).run() }
            assertEquals(1,run().pulled)
            assertEquals(Stats(),run())
            operations.clear()
            block(db,id,run)
        } finally { db.close() }
    }

    @Test fun tokenOnlyWhenCleanAndOnlyChangedBodyWhenDirty() = fixture { db, id, run ->
        assertEquals(Stats(),run())
        assertEquals(listOf("delta"),operations)
        operations.clear()
        version = "v2"
        change = entry("<d:getetag>\"v2\"</d:getetag>")
        original = Icalendar.write(event("from server"), "event")
        token = "changed"
        assertEquals(1,run().pulled)
        assertEquals(listOf("delta","body"), operations)
        assertEquals("from server",db.EventsDao().getAllEvents().single().title)
        assertEquals("changed",db.cursors().read(id)!!.token)
        operations.clear()
        change = ""
        run()
        db.EventsDao().update(db.EventsDao().getAllEvents().single().copy(title="from phone"))
        assertEquals(1,run().pushed)
        assertTrue(original.contains("from phone"))
        assertEquals(Stats(),run())
        assertEquals(1, operations.count { it=="write" })
    }

    @Test fun malformedChangeDoesNotAdvancePastTheUnresolvedResource() = fixture { db, id, run ->
        val saved = original
        version = "v2"
        change = entry("<d:getetag>\"v2\"</d:getetag>")
        original = saved.replace("DTSTART", "X-MISSING-START")
        token = "broken"
        assertEquals(1, run().formatSkipped)
        assertEquals("baseline", db.cursors().read(id)!!.token)
        assertEquals("initial", db.EventsDao().getAllEvents().single().title)
        original = saved.replace("initial", "fixed")
        version = "v3"
        change = entry("<d:getetag>\"v3\"</d:getetag>")
        token = "fixed"
        assertEquals(1, run().pulled)
        assertEquals("fixed", db.cursors().read(id)!!.token)
        assertEquals("fixed", db.EventsDao().getAllEvents().single().title)
    }

    @Test fun inFlightEditsAreNotAcknowledgedAsAlreadyUploaded() = fixture { db, id, run ->
        val events = db.EventsDao()
        reportHook = {
            reportHook = null
            events.insertOrUpdate(event("new during request").copy(calendarId=id))
        }
        val first = run()
        val second = run()
        assertEquals(1,first.pushed + second.pushed)
        assertEquals(1,operations.count { it=="write" })
        assertEquals(Stats(),run())
        assertEquals(2, events.getAllEvents().size)
    }

    @Test fun remoteTombstoneStillRequiresIndependentConfirmation() = fixture { db, id, run ->
        change = "<d:response><d:href>/work/event.ics</d:href><d:status>HTTP/1.1 404 Not Found</d:status></d:response>"
        token = "gone"
        assertEquals(1,run().skipped)
        assertEquals(1,db.EventsDao().getAllEvents().size)
        assertEquals("baseline",db.cursors().read(id)!!.token)
        confirmedGone = true
        assertEquals(1,run().pulled)
        assertTrue(db.EventsDao().getAllEvents().isEmpty())
        assertEquals(2,operations.count { it=="confirm" })
    }

    @Test fun expiredTokenAndIncompleteReplyFallBackToFullIndex() = fixture { db, id, run ->
        token = "new"
        tokenError = true
        run()
        assertEquals(listOf("delta","baseline","index"), operations)
        assertEquals("new",db.cursors().read(id)!!.token)
        tokenError = false
        change = "<d:response><d:href>/work/event.ics</d:href></d:response>"
        operations.clear()
        run()
        assertEquals(listOf("delta","baseline","index"), operations)
        assertEquals(1,db.EventsDao().getAllEvents().size)
    }

    @Test fun localRemovalAndMovingOutInvalidateTheOriginalCollection() = fixture { db,id,run ->
        val other=db.CalendarsDao().insertOrUpdate(CalendarEntity(null,"local",0))
        db.EventsDao().update(db.EventsDao().getAllEvents().single().copy(calendarId=other))
        assertEquals(1, run().pushed)
        assertEquals(1,operations.count { it=="remove" })
        assertEquals(1,db.EventsDao().getAllEventsWithCalendarIds(listOf(other)).size)
        assertTrue(db.bindings().all(id).isEmpty())
    }

    @Test fun roomReplaceCannotHideMovesFromTheOldCalendar() = fixture { db, id, run ->
        val other = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "Other", 0))
        val original = db.EventsDao().getAllEvents().single()
        db.EventsDao().insertOrUpdate(original.copy(calendarId = other))
        val cursor = db.cursors().read(id)!!
        assertNotEquals(cursor.verified, cursor.revision)
        assertEquals(1, run().pushed)
        assertEquals("remove", operations.last())
        assertEquals(other, db.EventsDao().getAllEvents().single().calendarId)
    }

    @Test fun steadyStateDoesNotRehashLargeCalendars() = fixture { db,id,run ->
        val output=File(ctx.filesDir,"delta17.csv")
        output.writeText("resources,iteration,wall_ns,thread_cpu_ns,process_cpu_ms,reports\n")
        val dao=db.EventsDao()
        val template=dao.getAllEvents().single()
        var previous=1
        for(size in listOf(10,100,500,1000,2000)) {
            db.runInTransaction(Runnable {
                for(k in previous+1..size) {
                    val e=template.copy(id=null,title="Demo $k",importId="local-$k")
                    val key=dao.insertOrUpdate(e)
                    db.bindings().store(Binding(url+"demo-$k.ics",key,id,"\"v$k\"",Series(e).hash(),Icalendar.write(e,"demo-$k")))
                }
            })
            previous=size
            assertEquals(Stats(), run())
            val row=db.cursors().read(id)!!
            assertEquals(row.revision,row.verified)
            for(i in 1..5) {
                operations.clear()
                val start=System.nanoTime()
                val cpu=Debug.threadCpuTimeNanos()
                val proc=android.os.Process.getElapsedCpuTime()
                val result=run()
                val wall=System.nanoTime()-start
                val cost=Debug.threadCpuTimeNanos()-cpu
                val process=android.os.Process.getElapsedCpuTime()-proc
                assertEquals(Stats(),result)
                assertEquals(listOf("delta"),operations)
                output.appendText("$size,$i,$wall,$cost,$process,"+operations.size+"\n")
            }
        }
    }
}
