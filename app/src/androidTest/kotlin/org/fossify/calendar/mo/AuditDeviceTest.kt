package org.fossify.calendar.mo

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.ListView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AuditDeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    @Test fun manageTwoCloudCalendarsAndFollowDefaults() {
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty())
        val display = ctx.config.displayCalendars.toSet()
        val quick = ctx.config.quickFilterCalendars.toSet()
        val initialDefault = ctx.config.defaultCalendarId
        val url = "https://fixture.invalid/" + UUID.randomUUID() + "/"
        val a = CollectionRef(url + "a/", "工作")
        val b = CollectionRef(url + "b/", "家庭")
        val refs = listOf(a, b)
        val user = "fixture"
        val before = OfflineCalendars.ids(ctx)
        try {
            // No worker scheduled. Deliberately invalid token cannot authenticate.
            ctx.configureBooks(user, url, "fixture", refs, b, 0)
            val active = ctx.account.cloudBooks()
            val (left, right) = active
            assertEquals(right.id, ctx.config.defaultCalendarId)
            assertTrue(ctx.isCloudCalendar(left.id) && ctx.isCloudCalendar(right.id))
            ctx.account.edit().putInt("voice_source", 7).commit()
            ctx.chooseDefault(left.id)
            assertEquals(left.id, ctx.config.defaultCalendarId)
            assertEquals(left.id, VoiceUpload.destination(ctx))
            ctx.configureBooks(user, url, "fixture", listOf(a), a, 0)
            assertEquals(7, VoiceUpload.source(ctx))
            assertFalse(ctx.isCloudCalendar(right.id))
            assertTrue(right.id.toString() in ctx.config.displayCalendars)
            assertTrue(ctx.calendarsDB.getCalendarWithId(right.id)!!.title.endsWith("（离线）"))
            ctx.configureBooks(user, url, "fixture", refs, a, 0)
            assertEquals(active, ctx.account.cloudBooks())
            assertTrue(right.id.toString() in ctx.config.displayCalendars)
            assertEquals(2, (OfflineCalendars.ids(ctx) - before).size)
        } finally {
            ctx.account.edit().clear().commit()
            for (id in OfflineCalendars.ids(ctx) - before) {
                ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
                OfflineCalendars.forget(ctx, id)
            }
            ctx.config.defaultCalendarId = initialDefault
            ctx.config.displayCalendars = display
            ctx.config.quickFilterCalendars = quick
            ctx.updateWidgets()
        }
    }

    @Test fun disconnectKeepsCalendarAndBinding() {
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts)
        val ref = CollectionRef(SERVER + UUID.randomUUID() + "/", "临时重连测试")
        val display = ctx.config.displayCalendars.toSet()
        val quick = ctx.config.quickFilterCalendars.toSet()
        val id = OfflineCalendars.connect(ctx,"fixture",ref,0)
        val db = EventsDatabase.getInstance(ctx)
        try {
            val date = LocalDate.of(2020,1,1)
            val start = date.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
            repeat(12) { i ->
                ctx.eventsDB.insertOrUpdate(Event(null,start+i*3600,start+i*3600+60,"滚动测试$i",calendarId=id))
            }
            val events = ctx.eventsDB.getAllEventsWithCalendarIds(listOf(id))
            val b = Binding(ref.url+"a.ics", events.first().id!!, id, "test", "test", "test")
            db.bindings().store(b)
            OfflineCalendars.keep(ctx,"fixture",ref.url,id)
            assertTrue(ctx.calendarsDB.getCalendarWithId(id)!!.title.endsWith("（离线）"))
            assertEquals(id,OfflineCalendars.connect(ctx,"fixture",ref,0))
            assertEquals(listOf(b),db.bindings().all(id))
            assertEquals(12,ctx.eventsDB.getAllEventsWithCalendarIds(listOf(id)).size)
            if (Build.VERSION.SDK_INT >= 31) {
                ctx.config.displayCalendars = setOf(id.toString())
                val remote = AgendaWidget().render(ctx, 42, date, 174, 320)
                runner.runOnMainSync {
                    val parent = android.appwidget.AppWidgetHostView(ctx)
                    val root = remote.apply(ctx, parent)
                    val list = root.findViewById<ListView>(R.id.mo_scroll)
                    assertEquals(View.VISIBLE,list.visibility)
                    assertEquals(12,list.adapter.count)
                }
            }
        } finally {
            db.bindings().all(id).forEach { db.bindings().remove(it) }
            ctx.eventsDB.deleteEvents(ctx.eventsDB.getAllEventsWithCalendarIds(listOf(id)).mapNotNull { it.id })
            ctx.calendarsDB.deleteCalendars(listOf(ctx.calendarsDB.getCalendarWithId(id)!!))
            OfflineCalendars.forget(ctx,id)
            ctx.config.displayCalendars = display
            ctx.config.quickFilterCalendars = quick
            ctx.updateWidgets()
        }
    }

    @Test fun midnightIntentRevertsYesterdaysSelection() {
        assumeTrue(ctx.packageName.endsWith(".debug"))
        val ids = AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, AgendaWidget::class.java))
        assumeTrue(ids.isNotEmpty())
        val id = ids.first()
        val prefs = ctx.getSharedPreferences("mo_widget",Context.MODE_PRIVATE)
        val saved = prefs.getString("day$id", null)
        val anchor = prefs.getString("today$id", null)
        val today = LocalDate.now()
        val alarm = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, AgendaWidget::class.java).setAction("mo.midnight"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        try {
            SystemClock.sleep(600)
            prefs.edit().putString("today$id",today.minusDays(1).toString()).putString("day$id",today.minusDays(5).toString()).commit()
            ctx.setExactAlarm(System.currentTimeMillis()+5500, alarm)
            SystemClock.sleep(1800)
            assertTrue(prefs.contains("day$id"))
            val end = SystemClock.elapsedRealtime()+12000
            while (prefs.contains("day$id") && SystemClock.elapsedRealtime() < end) SystemClock.sleep(250)
            assertFalse(prefs.contains("day$id"))
        } finally {
            prefs.edit().putString("today$id",anchor).putString("day$id",saved).commit()
            AgendaWidget.scheduleMidnight(ctx, true)
            AgendaWidget.refresh(ctx)
        }
    }
}
