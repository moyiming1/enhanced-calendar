package org.fossify.calendar.mo

import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.extensions.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PhoneTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext
    private val zone = ZoneId.systemDefault()

    @Test fun voiceAttributionRequiresExplicitPackage() {
        assertTrue(VoiceUpload.recognized("com.heytap.speechassist", null))
        assertTrue(VoiceUpload.recognized(null, "com.coloros.speechassist"))
        assertFalse(VoiceUpload.recognized(null, null))
        assertFalse(VoiceUpload.recognized("com.android.calendar", "org.example"))
        assertFalse(VoiceUpload.recognized("com.heytap.speechassist.fake", null))
        assertFalse(VoiceUpload.recognized(null, "org.example,com.heytap.speechassist"))
    }

    @Test fun assistantIntent() {
        val whenMs = 1900000000000L
        val intent = Intent(Intent.ACTION_INSERT, Events.CONTENT_URI)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, whenMs)
            .putExtra(Events.TITLE, "项目讨论会")
            .putExtra(Events.EVENT_LOCATION, "会议室")
            .putExtra(Events.DESCRIPTION, "带资料")
        assertEquals(EventDraft(whenMs/1000, whenMs/1000 + 3600, false, "项目讨论会", "会议室", "带资料"),
            intent.eventDraft(0))
        intent.putExtra(CalendarContract.EXTRA_EVENT_END_TIME, whenMs - 1000)
        assertEquals(1800, intent.eventDraft(30).let { it.end - it.start })
        intent.putExtra(CalendarContract.EXTRA_EVENT_END_TIME, whenMs + 2700000)
        assertEquals(2700, intent.eventDraft(30).let { it.end - it.start })
        val resolved = intent.setPackage(ctx.packageName).resolveActivity(ctx.packageManager)
        assertTrue(resolved?.className?.endsWith(".EventActivity") == true)
    }

    @Test fun assistantAllDay() {
        val first = LocalDate.of(2028, 2, 29)
        val intent = Intent(Intent.ACTION_INSERT).setType("vnd.android.cursor.item/event")
            .putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, true)
            .putExtra(Events.DTSTART, first.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
            .putExtra(Events.DTEND, first.plusDays(2).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
        assertEquals(first.atStartOfDay(zone).toEpochSecond(), intent.eventDraft(60).start)
        assertEquals(first.plusDays(1).atStartOfDay(zone).toEpochSecond(), intent.eventDraft(60).end)
        intent.removeExtra(Events.DTEND)
        assertEquals(intent.eventDraft(0).start, intent.eventDraft(0).end)
    }

    // Only opt in on the dedicated emulator. Create and remove our own LOCAL provider rows.
    @Test fun phoneCalendarLifecycle() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("phoneTest") == "yes")
        check(PhoneCalendars.allowed(ctx) && !ctx.config.caldavSync && ctx.config.caldavSyncedCalendarIds.isBlank())
        check(!ctx.account.hasCloudAccounts)
        val resolver = ctx.contentResolver
        val accountName = "mo-test-" + UUID.randomUUID()
        val originalDisplay = ctx.config.displayCalendars.toSet()
        val originalQuick = ctx.config.quickFilterCalendars.toSet()
        val calendars = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, accountName)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build()
        val owned = mutableListOf<Long>()
        fun calendar(name: String): Long {
            val uri = resolver.insert(calendars, ContentValues().apply {
                put(Calendars.ACCOUNT_NAME, accountName)
                put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                put(Calendars.NAME, name)
                put(Calendars.CALENDAR_DISPLAY_NAME, name)
                put(Calendars.OWNER_ACCOUNT, accountName)
                put(Calendars.CALENDAR_COLOR, 0xff3478f6.toInt())
                put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
                put(Calendars.VISIBLE, 1)
                put(Calendars.SYNC_EVENTS, 1)
                put(Calendars.CALENDAR_TIME_ZONE, zone.id)
            })
            return ContentUris.parseId(checkNotNull(uri)).also { owned.add(it) }
        }
        val day = LocalDate.now().plusDays(1)
        val begin = day.atTime(15, 0).atZone(zone).toInstant().toEpochMilli()
        fun insert(id: Long, name: String) = checkNotNull(resolver.insert(Events.CONTENT_URI, ContentValues().apply {
            put(Events.CALENDAR_ID, id)
            put(Events.TITLE, name)
            put(Events.EVENT_LOCATION, "会议室")
            put(Events.DTSTART, begin)
            put(Events.DTEND, begin + 3600000)
            put(Events.EVENT_TIMEZONE, zone.id)
        }))
        fun awaitChange(name: String, condition: () -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 25000
            while (!condition()) {
                if (SystemClock.elapsedRealtime() > deadline) fail(name)
                SystemClock.sleep(350)
            }
        }
        try {
            val id = calendar("手机日历")
            val ignored = calendar("不共享的日历")
            val title = "课题组例会"
            PhoneCalendars.select(ctx, setOf(id.toInt()))
            val local = ctx.calendarsDB.getCalendarWithCalDAVCalendarId(id.toInt())!!.id!!
            fun copies() = ctx.eventsDB.getAllEventsWithCalendarIds(listOf(local))
            insert(ignored, "不应读取")
            val uri = insert(id, title)
            awaitChange("provider insert did not wake calendar") { copies().size == 1 }
            val event = copies().single()
            assertEquals(title, event.title)
            assertEquals("会议室", event.location)
            assertEquals(begin/1000, event.startTS)
            assertEquals(event.startTS + 3600, event.endTS)
            assertNull(ctx.calendarsDB.getCalendarWithCalDAVCalendarId(ignored.toInt()))
            assertTrue(ctx.eventsDB.getAllEvents().none { it.title == "不应读取" })
            ctx.calDAVHelper.refreshCalendars(false, false) {}
            assertEquals(event.id, copies().single().id)
            val views = AgendaWidget().render(ctx, 43, day, 230)
            runner.runOnMainSync {
                val root = views.apply(ctx, FrameLayout(ctx))
                fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec(
                    (dp * ctx.resources.displayMetrics.density).toInt(), View.MeasureSpec.EXACTLY)
                root.measure(spec(364), spec(230))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                assertEquals(title, root.findViewById<TextView>(R.id.mo_title).text.toString())
                val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(image))
                File(ctx.filesDir, "phone-widget.png").outputStream().use {
                    image.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
            resolver.update(uri, ContentValues().apply { put(Events.TITLE, "调整后的例会") }, null, null)
            awaitChange("provider update") { copies().singleOrNull()?.title == "调整后的例会" }
            assertEquals(event.id, copies().single().id)
            resolver.delete(uri, null, null)
            awaitChange("provider removal") { copies().isEmpty() }
            val retained = insert(id, "保留在手机")
            ctx.calDAVHelper.refreshCalendars(false, false) {}
            PhoneCalendars.select(ctx, emptySet())
            assertTrue(copies().isEmpty())
            assertTrue(resolver.query(retained, arrayOf(Events.TITLE), null, null, null)!!.use { it.moveToFirst() })
        } finally {
            try { PhoneCalendars.select(ctx, emptySet()) }
            finally {
                owned.forEach { resolver.delete(ContentUris.withAppendedId(calendars, it), null, null) }
                ctx.config.displayCalendars = originalDisplay
                ctx.config.quickFilterCalendars = originalQuick
            }
        }
    }
}
