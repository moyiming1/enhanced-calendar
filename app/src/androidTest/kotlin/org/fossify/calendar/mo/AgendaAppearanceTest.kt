package org.fossify.calendar.mo

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.*
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class AgendaAppearanceTest {
    @Test fun allDayAndOngoingEventsUseBodyText() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val ctx = runner.targetContext
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts)
        val oldView = ctx.config.storedView
        val oldDisplay = ctx.config.displayCalendars.toSet()
        val oldQuick = ctx.config.quickFilterCalendars.toSet()
        val id = ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "工作", 0xff007aff.toInt()))
        val ids = mutableListOf<Long>()
        var activity: MainActivity? = null
        try {
            ctx.config.storedView = MONTHLY_DAILY_VIEW
            ctx.config.displayCalendars = setOf(id.toString())
            ctx.config.quickFilterCalendars = setOf(id.toString())
            val midnight = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
            val hour = getNowSeconds() / 3600 * 3600
            ids.add(ctx.eventsDB.insertOrUpdate(Event(null, midnight, midnight, "文献阅读", flags = FLAG_ALL_DAY, calendarId = id)))
            ids.add(ctx.eventsDB.insertOrUpdate(Event(null, hour, hour + 3600, "项目讨论", calendarId = id)))
            val intent = Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(DAY_CODE, Formatter.getTodayCode()).putExtra(VIEW_TO_OPEN, MONTHLY_DAILY_VIEW)
            val screen = runner.startActivitySync(intent) as MainActivity
            activity = screen
            val root = screen.findViewById<ViewGroup>(android.R.id.content)
            fun titles() = root.descendants.filterIsInstance<TextView>().filter {
                it.id == R.id.event_item_title && it.text.toString() in setOf("文献阅读", "项目讨论")
            }.toList()
            val deadline = SystemClock.elapsedRealtime() + 5000
            var loaded = false
            while (!loaded && SystemClock.elapsedRealtime() < deadline) {
                runner.waitForIdleSync()
                runner.runOnMainSync { loaded = titles().size == 2 }
                SystemClock.sleep(50)
            }
            assertTrue("Both sample events must appear in the month agenda", loaded)
            SystemClock.sleep(450)
            runner.runOnMainSync {
                val ink = screen.getColor(R.color.mo_main)
                val action = screen.getColor(R.color.mo_red)
                assertNotEquals(action, ink)
                assertEquals(action, screen.findViewById<android.widget.ImageButton>(R.id.sync_all).imageTintList?.defaultColor)
                assertEquals(action, screen.findViewById<TextView>(R.id.mo_year).currentTextColor)
                for (title in titles()) {
                    assertEquals(ink, title.currentTextColor)
                    assertFalse(title.typeface.isBold)
                    val time = (title.parent as ViewGroup).findViewById<TextView>(R.id.event_item_time)
                    assertEquals(ink, time.currentTextColor)
                }
                val mode = if (Appearance.dark(screen)) "dark" else "light"
                val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                image.eraseColor(screen.getColor(R.color.mo_background))
                root.draw(Canvas(image))
                File(ctx.filesDir, "agenda-$mode.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        } finally {
            runner.runOnMainSync { activity?.finish() }
            runner.waitForIdleSync()
            if (ids.isNotEmpty()) ctx.eventsDB.deleteEvents(ids)
            ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
            ctx.config.storedView = oldView
            ctx.config.displayCalendars = oldDisplay
            ctx.config.quickFilterCalendars = oldQuick
            ctx.updateWidgets()
        }
    }
}
