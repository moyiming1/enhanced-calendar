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
class DirectUploadLiveTest {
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
        check(target.writable)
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
        // Never configure the real account in WorkManager. The adapter exposes just
        // the fresh event under test, regardless of other data in this calendar.
        var href: String? = null
        try {
            val book = CloudBook(cloud, target.url, target.name)
            check(prefs.edit().books(listOf(book), book).commit())
            ctx.chooseDefault(cloud)
            val phone = ctx.calDAVHelper.getCalDAVCalendars(id.toString(), false).single()
            insert("历史")
            VoiceUpload.enable(ctx, phone, false)
            insert("其他来源", false)
            val item = insert("小布验证")
            fun rows() = db.EventsDao().getAllEventsWithCalendarIds(listOf(cloud))
            fun await(condition: () -> Boolean) {
                val deadline = SystemClock.elapsedRealtime()+15000
                while (!condition()) {
                    check(SystemClock.elapsedRealtime()<deadline)
                    SystemClock.sleep(100)
                }
            }
            await { rows().isNotEmpty() }
            val first = rows().single()
            check(first.title == "$token 小布验证" && first.importId.startsWith("mo-voice-"))
            check(!ctx.config.caldavSync && ctx.calendarsDB.getCalendarWithCalDAVCalendarId(id)==null)
            val key = target.url + first.importId + ".ics"
            check(client.gone(key))
            href = key
            val scoped = object : Remote {
                override fun list() = client.list().filterKeys { it == key }
                override fun gone(url: String): Boolean { check(url==key); return client.gone(key) }
                override fun delete(url: String, etag: String) = error("No deletes allowed")
                override fun put(url: String, ics: String, etag: String?): Resource {
                    check(url == key && ics.contains(token) && ics.contains("UID:" + first.importId))
                    return client.put(key,ics,etag)
                }
            }
            fun sync() = Sync(ctx,db,cloud,target.url,scoped).run()
            assertEquals(1,sync().pushed)
            resolver.update(item,ContentValues().apply { put(Events.EVENT_LOCATION,"A101") },null,null)
            await { rows().single().location=="A101" }
            assertEquals(1,sync().pushed)
            repeat(2) { VoiceUpload.scan(ctx); assertEquals(Stats(),sync()) }
            val owned = client.list().filterValues { it.ics.contains(token) }
            assertEquals(setOf(key),owned.keys)
            assertEquals("A101",Icalendar.read(owned.getValue(key).ics,cloud).location)
        } finally {
            VoiceUpload.disable(ctx)
            prefs.edit().clear().commit()
            resolver.delete(ContentUris.withAppendedId(calendars,id.toLong()),null,null)
            ctx.config.defaultCalendarId = previousDefault
            ctx.config.displayCalendars = originalDisplay
            ctx.config.quickFilterCalendars = originalQuick
            db.voiceLinks().clear(cloud)
            db.bindings().all(cloud).forEach { db.bindings().remove(it) }
            val ids=db.EventsDao().getAllEventsWithCalendarIds(listOf(cloud)).mapNotNull { it.id }
            if (ids.isNotEmpty()) db.EventsDao().deleteEvents(ids)
            ctx.calendarsDB.deleteCalendars(listOf(ctx.calendarsDB.getCalendarWithId(cloud)!!))
            ctx.updateWidgets()
            href?.let { key ->
                client.list()[key]?.let { resource ->
                    check(resource.ics.contains(token))
                    client.delete(key,resource.etag)
                }
                check(client.gone(key))
            }
        }
    }
}
