package org.fossify.calendar.integration

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.*
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.mo.*
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

// Explicit opt-in on the lab emulator only. No credentials in source, runner arguments or logs.
@RunWith(AndroidJUnit4::class)
class LiveCalendarTest {
    @Test fun bidirectionalWorker() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val serverArg = InstrumentationRegistry.getArguments().getString("caldavServer")
        assumeTrue(!serverArg.isNullOrBlank())
        val server = serverUrl(checkNotNull(serverArg))
        val input = File(ctx.cacheDir, "mo-live-input")
        assumeTrue(ctx.packageName.endsWith(".debug") && input.isFile)
        val (user, password) = try { input.readText().trimEnd().split(' ', limit = 2) }
            finally { check(input.delete()) }
        val prefs = ctx.account
        check(prefs.all.isEmpty())
        val calendar = Dav(user, password, server = server).discover().single { it.url.endsWith("/default/") }
        val client = Dav(user, password, calendar.url, server = server)
        check(client.list().isEmpty()) { "Live test requires an empty test calendar" }
        val db = EventsDatabase.getInstance(ctx)
        val cal = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "临时同步验证", 0xff1877d2.toInt()))
        val marker = "MoSync-" + UUID.randomUUID()
        val manager = WorkManager.getInstance(ctx)
        val serverHref = calendar.url + marker + ".ics"
        val tag = "mo-live-interval"
        fun rows() = db.EventsDao().getAllEventsWithCalendarIds(listOf(cal))
        fun ourItems() = client.list().filterValues { it.ics.contains(marker) }
        fun runSync(step: String, trigger: () -> Unit) {
            val before = prefs.getLong("last", 0)
            trigger()
            val end = SystemClock.elapsedRealtime() + 70000
            while (prefs.getLong("last", 0) <= before) {
                val status = prefs.getString("status","").orEmpty()
                if (SystemClock.elapsedRealtime() > end || status.contains("失败") || status.contains("HTTP"))
                    fail("$step $status")
                SystemClock.sleep(300)
            }
            assertTrue(step, prefs.getString("status", "")!!.contains("冲突0项，跳过0项"))
        }
        try {
            val initial = Event(null, 1600000000, 1600003600, "$marker 云端", calendarId = cal)
            client.put(serverHref, Icalendar.write(initial, marker), null)
            check(prefs.edit().putLong("id", cal).putString("user", user).putString("server", server).putString("password", Vault.seal(password))
                .putString("url", calendar.url).putString("name", "临时同步验证").commit())
            runSync("download") { SyncWorker.enable(ctx) }
            assertEquals(initial.title, rows().single().title)
            val local = Event(null, 1600100000, 1600103600, "$marker 手机", calendarId = cal)
            runSync("upload") { ctx.eventsHelper.insertEvent(local, false, false) }
            val uploaded = ourItems().filterKeys { it != serverHref }.values.single()
            assertEquals(local.title, Icalendar.read(uploaded.ics, cal).title)
            local.location = "会议室A"
            runSync("local edit") { ctx.eventsHelper.updateEvent(local, false, false) }
            assertEquals(local.location, Icalendar.read(ourItems().filterKeys { it != serverHref }.values.single().ics, cal).location)
            val previous = ourItems().getValue(serverHref)
            client.put(serverHref, Icalendar.write(initial.copy(title = "$marker 云端已改"), marker, previous.ics), previous.etag)
            // Trigger the first execution of a real periodic worker now, without waiting for a full interval.
            runSync("periodic pull") {
                manager.enqueueUniquePeriodicWork(tag, ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).build())
            }
            assertEquals(1, rows().count { it.title == "$marker 云端已改" })
            assertEquals(2, rows().size)
            runSync("delete on phone") { ctx.eventsHelper.deleteEvents(mutableListOf(local.id!!), false) }
            assertEquals(setOf(serverHref), ourItems().keys)
            client.delete(serverHref, ourItems().getValue(serverHref).etag)
            runSync("delete on server") { SyncWorker.request(ctx) }
            assertTrue(rows().isEmpty())
            assertTrue(ourItems().isEmpty())
        } finally {
            synchronized(SyncWorker.lock) {
                manager.cancelUniqueWork(tag).result.get(10, TimeUnit.SECONDS)
                SyncWorker.disable(ctx)
                prefs.edit().clear().commit()
                val ids = rows().mapNotNull { it.id }
                if (ids.isNotEmpty()) db.EventsDao().deleteEvents(ids)
                db.bindings().all(cal).forEach { db.bindings().remove(it) }
                db.CalendarsDao().deleteCalendars(listOf(db.CalendarsDao().getCalendarWithId(cal)!!))
                ctx.updateWidgets()
            }
            ourItems().forEach { (href, item) -> client.delete(href, item.etag) }
            check(ourItems().isEmpty())
        }
    }
}
