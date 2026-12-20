package org.fossify.calendar.integration

import android.content.ContentUris
import android.content.ContentValues
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.mo.*
import org.fossify.calendar.models.CalendarEntity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VoiceLiveTest {
    @Test fun phoneProviderToRealCalDav() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val serverArg = InstrumentationRegistry.getArguments().getString("caldavServer")
        assumeTrue(!serverArg.isNullOrBlank())
        val server = serverUrl(checkNotNull(serverArg))
        val input = File(ctx.cacheDir, "mo-live-input")
        assumeTrue(ctx.packageName.endsWith(".debug") && input.isFile)
        val (user, password) = try { input.readText().trimEnd().split(' ', limit = 2) }
            finally { check(input.delete()) }
        val prefs = ctx.account
        check(prefs.all.isEmpty() && PhoneCalendars.allowed(ctx) && !ctx.config.caldavSync)
        check(ctx.config.caldavSyncedCalendarIds.isBlank())
        val target = Dav(user, password, server = server).discover().single { it.url.endsWith("/default/") }
        val client = Dav(user, password, target.url, server = server)
        check(client.list().isEmpty()) { "Requires an empty test calendar" }
        val db = EventsDatabase.getInstance(ctx)
        val previousDefault = ctx.config.defaultCalendarId
        val originalDisplay = ctx.config.displayCalendars.toSet()
        val originalQuick = ctx.config.quickFilterCalendars.toSet()
        val token = "MoVoice-" + UUID.randomUUID()
        val resolver = ctx.contentResolver
        val calendars = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, token)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val id = ContentUris.parseId(checkNotNull(resolver.insert(calendars, ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, token)
            put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            put(Calendars.OWNER_ACCOUNT, token)
            put(Calendars.NAME, "VoiceLab")
            put(Calendars.CALENDAR_DISPLAY_NAME, "小布专用测试")
            put(Calendars.CALENDAR_COLOR, 0xff3478f6.toInt())
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
            put(Calendars.CALENDAR_TIME_ZONE, "Asia/Shanghai")
        }))).toInt()
        val cloud = db.CalendarsDao().insertOrUpdate(CalendarEntity(null, "临时云日历", 0xff1877d2.toInt()))
        val begin = 1600000000000L
        fun insert(name: String, marked: Boolean = true) = checkNotNull(resolver.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, id)
            put(Events.TITLE, "$token $name")
            if (marked) put(Events.CUSTOM_APP_PACKAGE, "com.heytap.speechassist")
            put(Events.DTSTART, begin)
            put(Events.DTEND, begin + 3600000)
            put(Events.EVENT_TIMEZONE, "Asia/Shanghai")
        }))
        fun ours() = client.list().filterValues { it.ics.contains(token) }
        fun rows() = db.EventsDao().getAllEventsWithCalendarIds(listOf(cloud))
        fun waitFor(step: String, ready: () -> Boolean) {
            val until = SystemClock.elapsedRealtime() + 55000
            while (!ready()) {
                if (SystemClock.elapsedRealtime() > until) fail(step + " " + prefs.getString("status", ""))
                SystemClock.sleep(400)
            }
        }
        fun refresh() {
            val before = prefs.getLong("last", 0L)
            SyncWorker.request(ctx, manual = true)
            waitFor("manual sync") { prefs.getLong("last", 0L) > before }
            synchronized(SyncWorker.lock) {}
        }
        try {
            insert("历史")
            ctx.config.defaultCalendarId = cloud
            val phone = ctx.calDAVHelper.getCalDAVCalendars(id.toString(), false).single()
            ctx.config.addDisplayCalendar(cloud.toString())
            check(prefs.edit().putLong("id", cloud).putString("user", user).putString("server", server).putString("password", Vault.seal(password))
                .putString("url", target.url).putString("name", "临时同步验证").commit())
            VoiceUpload.enable(ctx, phone, false)
            assertFalse(ctx.config.caldavSync)
            insert("不上传", false)
            val saveAt = SystemClock.elapsedRealtime()
            val uri = insert("组会")
            // Wait for the actual provider observer and WorkManager. No manual refresh.
            waitFor("automatic phone upload") { rows().size == 1 && prefs.getLong("last",0L) > 0 }
            synchronized(SyncWorker.lock) {}
            assertEquals("$token 组会", rows().single().title)
            val first = ours().keys.single()
            val sentAfter = SystemClock.elapsedRealtime() - saveAt
            File(ctx.filesDir, "voice-upload.txt").writeText("remoteConfirmedMs=$sentAfter")
            assertTrue("voice event uploaded without opening app", sentAfter < 30_000)
            repeat(2) { refresh() }
            assertEquals(setOf(first), ours().keys)
            var displayed = -1
            ctx.eventsHelper.getEventsSync(begin/1000 - 10, begin/1000 + 3700, applyTypeFilter = true) { events ->
                displayed = events.count { it.title == "$token 组会" }
            }
            assertEquals(1, displayed)
            resolver.update(uri, ContentValues().apply { put(Events.EVENT_LOCATION, "A101") }, null, null)
            waitFor("automatic phone edit") { rows().singleOrNull()?.location == "A101" && ours()[first]?.ics?.contains("A101") == true }
            synchronized(SyncWorker.lock) {}
            assertEquals("A101", Icalendar.read(ours().getValue(first).ics, cloud).location)
            assertEquals(1, ours().size)
            VoiceUpload.disable(ctx)
            insert("关闭期间")
            refresh()
            assertEquals(1, ours().size)
            VoiceUpload.enable(ctx, phone, true)
            insert("专用", false)
            refresh()
            val both = ours()
            assertEquals(2, both.size)
            assertTrue(both.values.any { Icalendar.read(it.ics, cloud).title == "$token 专用" })
            insert("专用", false)
            refresh()
            assertEquals(2, ours().size)
            val second = both.keys.single { it != first }
            client.delete(second, both.getValue(second).etag)
            repeat(2) { refresh() }
            assertEquals(setOf(first), ours().keys)
            assertEquals(1, rows().size)
        } finally {
            synchronized(SyncWorker.lock) {
                VoiceUpload.disable(ctx)
                SyncWorker.disable(ctx)
                prefs.edit().clear().commit()
                PhoneCalendars.select(ctx, emptySet())
                resolver.delete(ContentUris.withAppendedId(calendars, id.toLong()), null, null)
                ctx.config.defaultCalendarId = previousDefault
                ctx.config.displayCalendars = originalDisplay
                ctx.config.quickFilterCalendars = originalQuick
                db.voiceLinks().clear(cloud)
                val ids = rows().mapNotNull { it.id }
                if (ids.isNotEmpty()) db.EventsDao().deleteEvents(ids)
                db.bindings().all(cloud).forEach { db.bindings().remove(it) }
                db.CalendarsDao().deleteCalendars(listOf(db.CalendarsDao().getCalendarWithId(cloud)!!))
                ctx.updateWidgets()
            }
            ours().forEach { (url, resource) -> client.delete(url, resource.etag) }
            check(ours().isEmpty())
        }
    }
}
