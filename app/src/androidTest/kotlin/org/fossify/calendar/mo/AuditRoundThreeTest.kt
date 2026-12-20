package org.fossify.calendar.mo

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.activities.ManageCalendarsActivity
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.HOLIDAY_EVENT
import org.fossify.calendar.helpers.HolidayHelper
import org.fossify.calendar.helpers.IcsImporter
import org.fossify.calendar.helpers.REMINDER_OFF
import org.fossify.calendar.helpers.HOLIDAY_DATA_VERSION
import org.fossify.calendar.helpers.HOLIDAY_PATHS
import org.fossify.calendar.helpers.HOLIDAY_REMINDERS
import org.fossify.commons.extensions.getSharedPrefs
import org.fossify.calendar.helpers.MANAGED_HOLIDAY_PREFIX
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AuditRoundThreeTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    @Test fun widgetProviderFailureAndOneRemovedInstanceDoNotStopDrawing() {
        val drawn = mutableListOf<Int>()
        refreshAgendaWidgets(intArrayOf(1, 2, 3), { throw SecurityException("permission revoked") }) {
            if (it == 2) throw IllegalStateException("removed")
            drawn.add(it)
        }
        assertEquals(listOf(1, 3), drawn)
    }

    @Test fun unpublishedHolidayYearAndFailedNetworkAreDifferent() {
        assertNull(HolidayUpdates.fetchFromMirrors(2029) { url ->
            if ("githubusercontent" in url) throw IOException()
            null
        })
        assertTrue(runCatching { HolidayUpdates.fetchFromMirrors(2029) { throw IOException() } }.isFailure)
        assertTrue(runCatching { HolidayUpdates.fetchFromMirrors(2029) { "{}" } }.isFailure)
        val name = "test-days-" + UUID.randomUUID()
        val storage = ctx.getSharedPreferences(name, Context.MODE_PRIVATE)
        val isolated = object : ContextWrapper(ctx) {
            override fun getSharedPreferences(file: String, mode: Int): SharedPreferences = storage
        }
        try {
            storage.edit().putString("ics", "kept").putString("revision","old").commit()
            val status = HolidayUpdates.update(isolated, 2029) { null }
            assertTrue(status.contains("2029年暂无新数据") && status.contains("2030年暂无新数据"))
            assertEquals("kept",storage.getString("ics", null))
            assertEquals("old", HolidayUpdates.version(isolated))
        } finally { ctx.deleteSharedPreferences(name) }
    }

    @Test fun importRealBundledHolidaysDoesNotTargetASyncedNamesake() {
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty() &&
            ctx.config.holidayPaths.isEmpty() && ctx.eventsHelper.predefinedId(HOLIDAY_EVENT) == null)
        val display = ctx.config.displayCalendars.toSet()
        val quick = ctx.config.quickFilterCalendars.toSet()
        val settings = ctx.getSharedPrefs()
        val keys = setOf(HOLIDAY_DATA_VERSION, HOLIDAY_PATHS, HOLIDAY_REMINDERS)
        val saved = settings.all.filterKeys { it in keys }
        val name = ctx.getString(R.string.holidays)
        val cloud = CalendarEntity(null, name, 0xff1288ab.toInt())
        val id = ctx.calendarsDB.insertOrUpdate(cloud)
        val fixture = CloudBook(id, "https://example.invalid/holidays/", name)
        var screen: ManageCalendarsActivity? = null
        val reminders = arrayListOf(REMINDER_OFF, REMINDER_OFF, REMINDER_OFF)
        try {
            ctx.account.edit().books(listOf(fixture), fixture).commit()
            val activity = runner.startActivitySync(Intent(ctx, ManageCalendarsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ManageCalendarsActivity
            screen = activity
            val helper = HolidayHelper(activity)
            assertEquals(IcsImporter.ImportResult.IMPORT_OK, helper.updateSelection(setOf(HolidayUpdates.path), reminders))
            val managed = checkNotNull(ctx.eventsHelper.predefinedId(HOLIDAY_EVENT))
            assertNotEquals(id, managed)
            val rows = ctx.eventsDB.getAllEventsWithCalendarIds(listOf(managed))
            assertTrue(rows.isNotEmpty() && rows.all { it.importId.startsWith(MANAGED_HOLIDAY_PREFIX) })
            assertEquals(cloud.copy(id = id), ctx.calendarsDB.getCalendarWithId(id))
            assertTrue(ctx.eventsDB.getAllEventsWithCalendarIds(listOf(id)).isEmpty())
            assertEquals(IcsImporter.ImportResult.IMPORT_NOTHING_NEW, helper.refreshIfNeeded())
            assertEquals(IcsImporter.ImportResult.IMPORT_OK, helper.updateSelection(emptySet(), reminders))
            assertTrue(ctx.eventsDB.getAllEventsWithCalendarIds(listOf(managed)).isEmpty())
        } finally {
            runner.runOnMainSync { screen?.finish() }
            runner.waitForIdleSync()
            val generated = ctx.eventsHelper.predefinedId(HOLIDAY_EVENT)
            val ids = listOfNotNull(generated,id)
            val rows = ctx.eventsDB.getAllEventsWithCalendarIds(ids).mapNotNull { it.id }
            if (rows.isNotEmpty()) ctx.eventsDB.deleteEvents(rows)
            ctx.calendarsDB.deleteCalendars(ids.mapNotNull { ctx.calendarsDB.getCalendarWithId(it) })
            ctx.account.edit().clear().commit()
            val restore = settings.edit()
            keys.forEach { restore.remove(it) }
            saved.forEach { (key,value) -> when (value) {
                is Set<*> -> restore.putStringSet(key, value.filterIsInstance<String>().toSet())
                is String -> restore.putString(key, value)
            } }
            restore.commit()
            ctx.config.displayCalendars = display
            ctx.config.quickFilterCalendars = quick
            ctx.updateWidgets()
        }
    }

    @Test fun separateHolidaysAndKeepOfflineVisibilityAcrossTwoSameNameCalendars() {
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty())
        val prefs = ctx.config
        val displayed = prefs.displayCalendars.toSet()
        val quick = prefs.quickFilterCalendars.toSet()
        val initial = prefs.defaultCalendarId
        val server = "https://test.invalid/" + UUID.randomUUID() + "/"
        val left = CollectionRef(server + "a/", "节假日")
        val right = CollectionRef(server + "b/", "节假日")
        val db = EventsDatabase.getInstance(ctx)
        val originalIds = ctx.calendarsDB.getCalendars().mapNotNull { it.id }.toSet()
        val created = mutableSetOf<Long>()
        var screen: ManageCalendarsActivity? = null
        var eventId: Long? = null
        try {
            val account = ctx.configureBooks("demo", server, "fixture", listOf(left, right), left, 0xff112233.toInt())
            val (a,b) = account.books
            created.addAll(listOf(a.id,b.id))
            val calendars = ctx.calendarsDB
            val first = calendars.getCalendarWithId(a.id)!!
            val second = calendars.getCalendarWithId(b.id)!!
            val events = ctx.eventsHelper
            assertFalse(events.calendarTitleTaken(second, second.title))
            assertTrue(events.calendarTitleTaken(CalendarEntity(null, "节假日", 1), "节假日"))
            events.insertOrUpdateCalendarSync(second.copy(color = 1234))
            assertEquals(1234, calendars.getCalendarWithId(b.id)!!.color)
            val activity = runner.startActivitySync(Intent(ctx, ManageCalendarsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ManageCalendarsActivity
            screen = activity
            runner.runOnMainSync { assertFalse(activity.deleteCalendars(arrayListOf(first, second), true)) }
            assertEquals(first, calendars.getCalendarWithId(a.id))
            assertTrue(VoiceUpload.canRoute(ctx, a.id))
            val system = calendars.insertOrUpdate(CalendarEntity(null,"system",0, caldavCalendarId = 909090))
            created.add(system)
            assertFalse(VoiceUpload.canRoute(ctx, system))
            val local = calendars.insertOrUpdate(CalendarEntity(null,"节假日",1))
            created.add(local)
            assertTrue(VoiceUpload.canRoute(ctx, local))
            // A legacy build could already have marked a synced calendar as holidays.
            calendars.insertOrUpdate(second.copy(type = HOLIDAY_EVENT))
            val holidays = events.createPredefinedCalendar("节假日", R.color.default_holidays_color, HOLIDAY_EVENT)
            if (holidays !in originalIds) created.add(holidays)
            assertFalse(holidays in listOf(a.id, b.id, local))
            assertEquals(holidays, events.predefinedId(HOLIDAY_EVENT))
            assertEquals(first, calendars.getCalendarWithId(a.id))
            val owned = Event(null,1600000000,1600003600,"test",calendarId = a.id,
                importId = MANAGED_HOLIDAY_PREFIX + "test")
            eventId = db.EventsDao().insertOrUpdate(owned)
            assertEquals(0, Sync(ctx, db, a.id, a.url, Dav("", "", a.url, server = server)).pending())
            prefs.addDisplayCalendar(b.id.toString())
            prefs.addQuickFilterCalendar(b.id.toString())
            fun selectBoth() = ctx.configureBooks("demo", server, "fixture", listOf(left,right), null, 1)
            fun selectFirst() = ctx.configureBooks("demo", server, "fixture", listOf(left), null, 1)
            selectFirst()
            assertFalse(VoiceUpload.canRoute(ctx, b.id))
            assertTrue(b.id.toString() in prefs.displayCalendars)
            assertTrue(b.id.toString() in prefs.quickFilterCalendars)
            assertTrue(calendars.getCalendarWithId(b.id)!!.title.endsWith("（离线）"))
            assertEquals(holidays, events.predefinedId(HOLIDAY_EVENT))
            selectBoth()
            prefs.removeDisplayCalendars(setOf(b.id.toString()))
            prefs.quickFilterCalendars = setOf(a.id.toString())
            selectFirst()
            assertFalse(b.id.toString() in prefs.displayCalendars)
            selectBoth()
            assertFalse(b.id.toString() in prefs.displayCalendars)
            assertFalse(b.id.toString() in prefs.quickFilterCalendars)
        } finally {
            runner.runOnMainSync { screen?.finish() }
            runner.waitForIdleSync()
            ctx.account.edit().clear().commit()
            eventId?.let { db.EventsDao().deleteEvents(listOf(it)) }
            for (id in created - originalIds) {
                ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
                OfflineCalendars.forget(ctx, id)
            }
            prefs.defaultCalendarId = initial
            prefs.displayCalendars = displayed
            prefs.quickFilterCalendars = quick
            ctx.updateWidgets()
        }
    }
}
