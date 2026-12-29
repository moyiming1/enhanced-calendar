package org.fossify.calendar.mo

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.extensions.calendarsDB
import org.fossify.calendar.extensions.eventsDB
import org.fossify.calendar.extensions.updateWidgets
import org.fossify.calendar.helpers.DAY_CODE
import org.fossify.calendar.helpers.MONTHLY_VIEW
import org.fossify.calendar.helpers.VIEW_TO_OPEN
import org.fossify.calendar.models.CalendarEntity
import org.junit.Assume.assumeTrue
import java.io.File
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.extensions.config
import org.fossify.calendar.models.DayMonthly
import org.fossify.calendar.models.Event
import org.fossify.calendar.views.MonthView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

@RunWith(AndroidJUnit4::class)
class MonthNavigationTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext
    private val first = LocalDate.of(2026, 11, 30)
    private val blue = 0xff0878e8.toInt()
    private fun page(count: Int): ArrayList<DayMonthly> {
        val days = ArrayList<DayMonthly>()
        for (index in 0..41) {
            val date = first.plusDays(index.toLong())
            val events = ArrayList<Event>()
            val start = date.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
            repeat(count) { n ->
                val hour = start + (n + 8) * 3600L
                events.add(Event((100 * index + n + 1).toLong(), hour, hour + 1800,
                    if (n == 0) "实验室每周例会" else "会议$n", color = blue))
            }
            days.add(DayMonthly(date.dayOfMonth, date.monthValue == 12, index == 28,
                date.format(DateTimeFormatter.BASIC_ISO_DATE), index / 7 + 49, events, index, index % 7 >= 5))
        }
        return days
    }

    @Test fun crowdedMonthPreservesDateAndLunarPixels() {
        val prefs = ctx.getSharedPreferences("mo_display", Context.MODE_PRIVATE)
        val lunar = ChineseDates.showLunar(ctx)
        val grid = ctx.config.showGrid
        val numbers = ctx.config.showWeekNumbers
        try {
            ctx.config.showGrid = false
            ctx.config.showWeekNumbers = false
            for ((width, scale) in listOf(411 to 1f, 320 to 1.3f)) {
                val host = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply { fontScale = scale })
                val density = host.resources.displayMetrics.density
                val w = (width * density).toInt()
                val h = (640 * density).toInt()
                val weekHeader = host.resources.getDimensionPixelSize(org.fossify.commons.R.dimen.normal_text_size) * 2
                fun render(days: ArrayList<DayMonthly>): Bitmap {
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    runner.runOnMainSync {
                        val view = LayoutInflater.from(host).inflate(R.layout.month_view, FrameLayout(host), false) as MonthView
                        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                        view.layout(0, 0, w, h)
                        view.updateDays(days, false)
                        view.draw(Canvas(bitmap))
                    }
                    return bitmap
                }
                prefs.edit().putBoolean("show_lunar", true).apply()
                val plain = render(page(0))
                val crowded = render(page(8))
                prefs.edit().putBoolean("show_lunar", false).apply()
                val noLunar = render(page(0))
                val compact = render(page(8))
                val base = IntArray(w)
                val filled = IntArray(w)
                val off = IntArray(w)
                val short = IntArray(w)
                for (row in 0..5) {
                    var lastLabel = -1
                    var firstBlue = h
                    var noLunarBlue = h
                    for (y in weekHeader + row * (h - weekHeader) / 6 until weekHeader + (row + 1) * (h - weekHeader) / 6) {
                        plain.getPixels(base, 0, w, 0, y, w, 1)
                        crowded.getPixels(filled, 0, w, 0, y, w, 1)
                        noLunar.getPixels(off, 0, w, 0, y, w, 1)
                        compact.getPixels(short, 0, w, 0, y, w, 1)
                        for (x in 0 until w) {
                            if (base[x] != off[x]) lastLabel = y
                            if (Color.alpha(base[x]) > 0 && base[x] != filled[x]) fail("Header overwritten at $x,$y")
                            if (Color.alpha(off[x]) > 0 && off[x] != short[x]) fail("Date overwritten at $x,$y")
                            if (filled[x] == blue) firstBlue = minOf(firstBlue, y)
                            if (short[x] == blue) noLunarBlue = minOf(noLunarBlue, y)
                        }
                    }
                    assertTrue("Lunar row missing", lastLabel > 0)
                    assertTrue("Missing or overlapping event in row $row", firstBlue < h && firstBlue > lastLabel + 1)
                    assertTrue("Disabled lunar row still occupies space", noLunarBlue < firstBlue)
                }
                if (width == 411) {
                    val sample = page(0)
                    val start = first.plusDays(5).atStartOfDay(ZoneId.systemDefault()).toEpochSecond() + 3600
                    val spanning = Event(888888L, start, start + 4 * 86400, "跨周项目会议 / Project review", color = blue)
                    for (cell in 5..9) sample[cell].dayEvents.add(spanning)
                    val bitmap = render(sample)
                    fun hasBlue(cell: Int): Boolean {
                        val x = (w * (cell % 7 + .1f) / 7).toInt()
                        val row = cell / 7
                        return (weekHeader + row * (h - weekHeader) / 6 until weekHeader + (row + 1) * (h - weekHeader) / 6)
                            .any { y -> bitmap.getPixel(x, y) == blue }
                    }
                    assertTrue((5..9).all { hasBlue(it) })
                    assertFalse(hasBlue(4) || hasBlue(10))
                }
            }
        } finally {
            prefs.edit().putBoolean("show_lunar", lunar).apply()
            ctx.config.showGrid = grid
            ctx.config.showWeekNumbers = numbers
        }
    }


    @Test fun monthlyScreenWithBusyDaysAndBottomActions() {
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts)
        val config = ctx.config
        val oldView = config.storedView
        val oldDisplay = config.displayCalendars.toSet()
        val oldQuick = config.quickFilterCalendars.toSet()
        val id = ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "工作日程", blue))
        val added = mutableListOf<Long>()
        var screen: MainActivity? = null
        try {
            config.storedView = MONTHLY_VIEW
            config.displayCalendars = setOf(id.toString())
            config.quickFilterCalendars = setOf(id.toString())
            fun add(day: Int, title: String, hour: Int = 9, length: Int = 1) {
                val start = first.plusDays(day.toLong()).atStartOfDay(ZoneId.systemDefault()).toEpochSecond() + hour * 3600
                added.add(ctx.eventsDB.insertOrUpdate(Event(null, start, start + length * 3600L, title, calendarId = id)))
            }
            for (day in listOf(2, 7, 15, 21, 28, 29, 30, 36)) add(day, "小组会")
            for (day in listOf(2, 7, 15, 28, 29)) add(day, "新课题", 11)
            add(2, "大组会", 15)
            add(4, "签到")
            add(6, "研讨会", length = 29)
            add(10, "International Chemistry Conference", length = 81)
            add(10, "讨论", 16)
            add(16, "文献汇报", 14)
            add(22, "项目总结")
            add(23, "答辩")
            add(26, "合作交流")
            add(28, "实验讨论", 14)
            add(29, "数据复核", 14)
            add(29, "报告", 17)
            repeat(7) { add(30, "讨论会", it + 10) }
            val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(DAY_CODE, "20261229").putExtra(VIEW_TO_OPEN, MONTHLY_VIEW)
            val activity = runner.startActivitySync(intent) as MainActivity
            screen = activity
            runner.waitForIdleSync()
            SystemClock.sleep(1100)
            runner.runOnMainSync {
                val root = activity.findViewById<ViewGroup>(android.R.id.content)
                val middle = root.findViewById<TextView>(R.id.mo_view)
                val newEvent = root.findViewById<TextView>(R.id.mo_new)
                assertEquals("切换视图", middle.text)
                assertEquals("新建日程", newEvent.text)
                assertTrue(middle.isClickable && newEvent.isClickable && middle.left < newEvent.left)
                for (action in listOf(R.id.sync_all, R.id.mo_search, R.id.mo_settings)) {
                    val button = root.findViewById<ImageButton>(action)
                    assertTrue(button.isClickable && button.isShown && !button.contentDescription.isNullOrBlank())
                }
            }
            val image = runner.uiAutomation.takeScreenshot()
            val mode = if (Appearance.dark(activity)) "dark" else "light"
            File(ctx.filesDir, "month-$mode.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            runner.runOnMainSync { screen?.finish() }
            runner.waitForIdleSync()
            if (added.isNotEmpty()) ctx.eventsDB.deleteEvents(added)
            ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
            config.storedView = oldView
            config.displayCalendars = oldDisplay
            config.quickFilterCalendars = oldQuick
            ctx.updateWidgets()
        }
    }
}
