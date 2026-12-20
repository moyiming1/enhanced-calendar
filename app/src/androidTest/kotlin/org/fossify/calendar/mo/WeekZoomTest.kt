package org.fossify.calendar.mo

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.viewpager.widget.ViewPager
import org.fossify.calendar.R
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.*
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.fossify.calendar.views.WeekTimelineLayout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class WeekZoomTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    @Test fun pinchAcrossDaysThenPageAndReopen() {
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts)
        val oldView = ctx.config.storedView
        val oldDisplay = ctx.config.displayCalendars.toSet()
        val oldStart = ctx.config.startWeeklyAt
        val oldDays = ctx.config.weeklyViewDays
        val id = ctx.calendarsDB.insertOrUpdate(CalendarEntity(null,"周视图测试",0xff306bba.toInt()))
        val eventIds = mutableListOf<Long>()
        var activity: MainActivity? = null
        fun launch(): MainActivity {
            val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(DAY_CODE, Formatter.getTodayCode()).putExtra(VIEW_TO_OPEN, WEEKLY_VIEW)
            val screen = runner.startActivitySync(intent) as MainActivity
            activity = screen
            SystemClock.sleep(850)
            runner.waitForIdleSync()
            return screen
        }
        fun layout() = activity!!.findViewById<WeekTimelineLayout>(R.id.week_view_holder)
        fun pager() = layout().descendants.filterIsInstance<ViewPager>().first()
        fun current() = pager().run { (0 until childCount).map { getChildAt(it) }.minBy { kotlin.math.abs(it.left - scrollX) } }
        fun grid() = current().findViewById<View>(R.id.week_horizontal_grid_holder)
        fun scroll() = current().findViewById<View>(R.id.week_events_scrollview)
        fun row() = grid().height / 24
        fun focus() = (scroll().scrollY + scroll().height * .5f) / row()
        fun snapshot(name: String) = runner.runOnMainSync {
            val root = activity!!.findViewById<View>(android.R.id.content)
            val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
            image.eraseColor(ctx.getColor(R.color.mo_background))
            root.draw(Canvas(image))
            File(ctx.filesDir, "week-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
            val ticks = layout().findViewById<ViewGroup>(R.id.week_view_hours_holder)
            assertEquals(row(),ticks.getChildAt(5).height)
            assertEquals(scroll().scrollY, layout().findViewById<View>(R.id.week_view_hours_scrollview).scrollY)
            val event = (current() as ViewGroup).descendants.filterIsInstance<TextView>().first { it.text == "例会" }
            assertEquals(10f * row(), (event.parent as View).y, 1f)
        }
        fun pinch(from: Float, to: Float) {
            val t0 = SystemClock.uptimeMillis()
            val container = IntArray(2)
            runner.runOnMainSync { scroll().getLocationInWindow(container) }
            fun motion(action: Int, span: Float, count: Int = 2) {
                runner.runOnMainSync {
                    val pointers = Array(count) { n -> MotionEvent.PointerProperties().apply {
                        this.id = n
                        toolType = MotionEvent.TOOL_TYPE_FINGER
                    } }
                    val pos = Array(count) { n -> MotionEvent.PointerCoords().apply {
                        x = container[0] + (if (n == 0) .22f else .72f) * scroll().width
                        y = container[1] + (.5f + (n - .5f) * span) * scroll().height
                        pressure = 1f
                        size = .1f
                    } }
                    val event = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, count, pointers, pos,
                        0,0,1f,1f,0,0,InputDevice.SOURCE_TOUCHSCREEN,0)
                    try { activity!!.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                SystemClock.sleep(18)
            }
            motion(MotionEvent.ACTION_DOWN, from, 1)
            motion(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), from)
            for (i in 1..10) motion(MotionEvent.ACTION_MOVE, from + (to - from) * i / 10)
            motion(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), to)
            motion(MotionEvent.ACTION_UP, to, 1)
            SystemClock.sleep(230)
            runner.waitForIdleSync()
        }
        try {
            ctx.config.storedView = WEEKLY_VIEW
            ctx.config.displayCalendars = setOf(id.toString())
            ctx.config.weeklyViewDays = 7
            ctx.config.startWeeklyAt = 7
            val first = LocalDate.now().minusDays((LocalDate.now().dayOfWeek.value - 1).toLong())
            val names = listOf("晨会", "例会", "午餐", "评审", "阅读", "跑步", "晚餐")
            for (d in names.indices) {
                val start = first.plusDays(d.toLong()).atTime(listOf(8,10,12,14,16,18,20)[d],0)
                    .atZone(ZoneId.systemDefault()).toEpochSecond()
                val color = listOf(0xff3978cc,0xffe14c52,0xff488b78)[d%3].toInt()
                eventIds.add(ctx.eventsDB.insertOrUpdate(Event(null,start,start+3600,names[d],color=color,calendarId=id)))
            }
            launch()
            val original = ctx.resources.getDimensionPixelSize(R.dimen.weekly_view_row_height)
            assertEquals(original, row())
            snapshot("default")
            val hour = focus()
            pinch(.30f,.55f)
            assertTrue("expanded",row() > original * 1.6)
            assertEquals("anchor", hour, focus(), .08f)
            snapshot("expanded")
            pinch(.75f,.225f)
            assertTrue("compressed",row() < original * .75f)
            snapshot("compressed")
            pinch(.7f, .1f)
            assertTrue(grid().height >= scroll().height)
            assertTrue(row() < original * .6f)
            val compressed = row()
            runner.runOnMainSync { pager().setCurrentItem(pager().currentItem + 1,false) }
            SystemClock.sleep(250)
            assertEquals(compressed,row())
            runner.runOnMainSync { activity!!.openDayFromWeekly(org.joda.time.DateTime.now()) }
            runner.waitForIdleSync()
            runner.runOnMainSync { activity!!.onBackPressedDispatcher.onBackPressed() }
            SystemClock.sleep(500)
            assertEquals("back from day", original, row())
            pinch(.38f, .64f)
            assertTrue(row() > original)
            runner.runOnMainSync { activity!!.finish() }
            runner.waitForIdleSync()
            launch()
            assertEquals("new visit",original,row())
            snapshot("reopened")
        } finally {
            runner.runOnMainSync { activity?.finish() }
            runner.waitForIdleSync()
            if (eventIds.isNotEmpty()) ctx.eventsDB.deleteEvents(eventIds)
            ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
            ctx.config.weeklyViewDays = oldDays
            ctx.config.startWeeklyAt = oldStart
            ctx.config.storedView = oldView
            ctx.config.displayCalendars = oldDisplay
            ctx.updateWidgets()
        }
    }
}
