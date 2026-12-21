package org.fossify.calendar.integration

import org.fossify.calendar.mo.account
import org.fossify.calendar.mo.hasCloudAccounts

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.extensions.*
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** Opt-in seed for the two real launcher widgets on the disposable test AVD. */
class WidgetRowsFixture {
    @Test fun rows() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val count = InstrumentationRegistry.getArguments().getString("widgetRows")?.toIntOrNull()
        assumeTrue(ctx.packageName.endsWith(".debug") && !ctx.account.hasCloudAccounts && count in listOf(1, 9))
        val cal = ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "工作安排", 0xff3876d2.toInt()))
        val base = LocalDate.now().atTime(9, 0).atZone(ZoneId.systemDefault()).toEpochSecond()
        val labels = listOf("组会", "项目进度讨论", "文献分享", "实验记录", "整理数据", "研究生讨论",
            "实验室例会", "文章修订", "校对图表")
        for (i in 0 until count!!) {
            val start = base + i * 3600L
            ctx.eventsDB.insertOrUpdate(Event(null, start, start + 1800, labels[i],
                calendarId = cal, color = 0xff3876d2.toInt()))
        }
        ctx.eventsDB.insertOrUpdate(Event(null, base+172800, base+174600, "课题交流", calendarId = cal))
        ctx.config.displayCalendars = setOf(cal.toString())
        ctx.config.quickFilterCalendars = ctx.config.displayCalendars
        ctx.eventsHelper.getEventsSync(base - 1, base + 36000, applyTypeFilter = true) { assertEquals(count, it.size) }
        ctx.updateWidgets()
        SystemClock.sleep(1300)
    }
}
