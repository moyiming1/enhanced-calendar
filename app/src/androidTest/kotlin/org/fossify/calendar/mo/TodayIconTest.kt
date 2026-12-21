package org.fossify.calendar.mo

import android.app.Notification
import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.SystemClock
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextClock
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.extensions.*
import org.fossify.calendar.fragments.MonthDayFragmentsHolder
import org.fossify.calendar.helpers.*
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@RunWith(AndroidJUnit4::class)
class TodayIconTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    @Test fun liveClockAndNotificationPrivacy() {
        val info = AppWidgetManager.getInstance(ctx).installedProviders.single {
            it.provider == ComponentName(ctx, TodayIcon::class.java)
        }
        assertEquals(0, info.updatePeriodMillis)
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            assertEquals(1, info.targetCellWidth)
            assertEquals(1, info.targetCellHeight)
        }
        val event = Event(884201L, getNowSeconds(), getNowSeconds() + 3600, "私人会议")
        val tap = ctx.monthAgendaTap(event.id, event.startTS)
        assertNotEquals(ctx.monthAgendaTap(), tap)
        assertNotEquals(ctx.monthAgendaTap(884202L, event.startTS), tap)
        assertNotEquals(ctx.monthAgendaTap(event.id, event.startTS + 86400), tap)
        val notification = ctx.getNotification(tap, event, "地点未公开")!!
        assertEquals(R.drawable.ic_calendar_vector, notification.smallIcon.resId)
        assertEquals(Notification.CATEGORY_EVENT, notification.category)
        assertTrue(notification.actions.isNotEmpty())
        assertEquals(tap, notification.contentIntent)
        runner.runOnMainSync {
            fun verify(views: RemoteViews, masked: Boolean? = null) {
                val face = views.apply(ctx, FrameLayout(ctx))
                val month = face.findViewById<TextClock>(R.id.live_month)
                val day = face.findViewById<TextClock>(R.id.live_day)
                assertNull(month.timeZone)
                assertNull(day.timeZone)
                assertEquals("M月", month.format12Hour.toString())
                assertEquals(month.format12Hour, month.format24Hour)
                assertEquals("d", day.format24Hour.toString())
                assertEquals(day.format12Hour, day.format24Hour)
                if (masked != null) {
                    val title = face.findViewById<TextView>(R.id.reminder_title).text.toString()
                    val body = face.findViewById<TextView>(R.id.reminder_details).text.toString()
                    assertEquals(!masked, title.contains(event.title))
                    assertEquals(!masked, body.contains("地点未公开"))
                }
            }
            verify(RemoteViews(ctx.packageName, info.initialLayout))
            for (n in listOf(notification, notification.publicVersion)) {
                for (card in listOf(n.contentView, n.bigContentView, n.headsUpContentView))
                    verify(card, n !== notification)
            }
        }
    }

    @Test fun reminderAndTodayTapsReplaceWeekWithCorrectMonthAgenda() {
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts)
        val saved = ctx.config.storedView
        val today = LocalDate.now()
        val target = today.plusMonths(1).withDayOfMonth(4)
        val occurrence = target.atTime(9, 30).atZone(ZoneId.systemDefault()).toEpochSecond()
        val visible = ctx.config.displayCalendars.toSet()
        val cal = ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "当月列表测试", 0xff3578df.toInt()))
        val event = Event(null, occurrence, occurrence + 3600, "跨月提醒", calendarId = cal)
        event.id = ctx.eventsDB.insertOrUpdate(event)
        val other = ctx.eventsDB.insertOrUpdate(event.copy(id = null, title = "当天之后的会议",
            startTS = occurrence + 86400, endTS = occurrence + 90000))
        val prior = ctx.eventsDB.insertOrUpdate(event.copy(id = null, title = "上个月的会议",
            startTS = occurrence - 5 * 86400, endTS = occurrence - 5 * 86400 + 3600))
        ctx.config.displayCalendars = setOf(cal.toString())
        val notification = ctx.getNotification(ctx.monthAgendaTap(event.id, occurrence), event, "测试")!!
        val screen = runner.startActivitySync(Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(DAY_CODE, Formatter.getTodayCode()).putExtra(VIEW_TO_OPEN, WEEKLY_VIEW)) as MainActivity
        try {
            fun verify(date: LocalDate) {
                val expected = date.format(DateTimeFormatter.BASIC_ISO_DATE)
                val deadline = SystemClock.elapsedRealtime() + 6000
                var selected: String? = null
                do {
                    SystemClock.sleep(120)
                    runner.runOnMainSync {
                        val holder = screen.supportFragmentManager.findFragmentById(R.id.fragments_holder)
                        if (screen.hasWindowFocus() && holder is MonthDayFragmentsHolder) {
                            selected = holder.arguments?.getString(DAY_CODE)
                        }
                    }
                } while (expected != selected && SystemClock.elapsedRealtime() < deadline)
                assertEquals(expected, selected)
                assertEquals(MONTHLY_DAILY_VIEW, ctx.config.storedView)
            }
            runner.waitForIdleSync()
            notification.contentIntent.send()
            verify(target)
            val deadline = SystemClock.elapsedRealtime() + 5000
            var titles = emptyList<String>()
            do {
                SystemClock.sleep(100)
                runner.runOnMainSync {
                    val lists = screen.findViewById<android.view.ViewGroup>(R.id.fragments_holder).descendants
                        .filterIsInstance<androidx.recyclerview.widget.RecyclerView>()
                    val current = lists.firstOrNull {
                        it.id == R.id.month_day_events_list && it.getGlobalVisibleRect(android.graphics.Rect())
                    }
                    val rows = (current?.adapter as? org.fossify.calendar.adapters.EventListAdapter)?.listItems
                    titles = rows.orEmpty().filterIsInstance<org.fossify.calendar.models.ListEvent>().map { it.title }
                }
            } while (titles.isEmpty() && SystemClock.elapsedRealtime() < deadline)
            assertEquals(listOf("跨月提醒", "当天之后的会议"), titles)
            ctx.monthAgendaTap().send()
            verify(today)
        } finally {
            runner.runOnMainSync { screen.finish() }
            ctx.config.storedView = saved
            ctx.config.displayCalendars = visible
            ctx.eventsDB.deleteEvents(listOf(event.id!!, other, prior))
            ctx.calendarsDB.getCalendarWithId(cal)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
        }
    }

    // Opt-in visual fixture for a disposable offline AVD. Leaves a real reminder
    // posted so SystemUI can be examined with the app process gone.
    @Test fun postOvernightFixture() {
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts &&
            InstrumentationRegistry.getArguments().getString("overnight") == "yes")
        val target = LocalDate.now().plusDays(1).atTime(9, 30).atZone(ZoneId.systemDefault()).toEpochSecond()
        val cal = ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "工作", 0xff3578df.toInt()))
        val event = Event(null, target, target + 3600, "项目进度讨论", description = "三楼会议室",
            calendarId = cal, color = 0xff3578df.toInt())
        event.id = ctx.eventsDB.insertOrUpdate(event)
        val next = target + 2 * 86400
        ctx.eventsDB.insertOrUpdate(Event(null, next, next + 1800, "文献分享", calendarId = cal))
        ctx.config.displayCalendars = setOf(cal.toString())
        ctx.config.quickFilterCalendars = setOf(cal.toString())
        ctx.eventsHelper.getEventsSync(target - 1, target + 3601, applyTypeFilter = true) { rows ->
            assertTrue(rows.any { it.id == event.id })
        }
        ctx.notifyEvent(event)
        val manager = ctx.getSystemService(NotificationManager::class.java)
        val end = SystemClock.elapsedRealtime() + 5000
        while (manager.activeNotifications.none { it.id == event.id!!.toInt() }) {
            if (SystemClock.elapsedRealtime() > end) fail("Reminder not posted")
            SystemClock.sleep(100)
        }
        val posted = manager.activeNotifications.single { it.id == event.id!!.toInt() }.notification
        val body = posted.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertFalse(body.contains("明天", true))
        assertFalse(body.contains("tomorrow", true))
        SystemClock.sleep(550)
    }
}
