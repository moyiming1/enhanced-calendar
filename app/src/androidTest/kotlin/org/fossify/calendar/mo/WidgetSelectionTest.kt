package org.fossify.calendar.mo

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class WidgetSelectionTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val prefs = ctx.getSharedPreferences("mo_widget", 0)
    private val today = LocalDate.of(2028, 2, 29)
    private val start = SystemClock.elapsedRealtime()
    // Synthetic widget IDs keep the tests independent of real home screen selections.
    private val first = -251
    private val second = -252
    private fun at(ms: Long) = WidgetSelection(ctx, today, start + ms)

    @After fun cleanUp() {
        at(0).clear(first)
        at(0).clear(second)
    }

    @Test fun syncResizeAndRedrawDoNotPostponeTheTenMinuteDeadline() {
        val next = today.plusMonths(1)
        at(0).select(first, next)
        assertEquals(next, at(60_000).current(first, "mo.sync"))
        assertEquals(next, at(120_000).current(first, AppWidgetManager.ACTION_APPWIDGET_OPTIONS_CHANGED))
        assertEquals(next, at(599_999).current(first, "mo.refresh"))
        assertEquals(today, at(600_000).current(first, WidgetSelection.EXPIRE))
        assertCleared(first)
    }

    @Test fun lastTapWinsEvenIfOldAlarmIsInFlight() {
        at(0).select(first, today.minusDays(1))
        val day = today.minusMonths(2)
        at(570_000).select(first, day)
        assertEquals(day, at(600_000).current(first, WidgetSelection.EXPIRE))
        assertEquals(day, at(1_169_999).current(first, "mo.refresh"))
        assertEquals(today, at(1_170_000).current(first, WidgetSelection.EXPIRE))
        assertCleared(first)
    }

    @Test fun widgetsExpireIndependentlyAndManualReturnClearsTheOtherTimer() {
        at(0).select(first, today.minusDays(4))
        at(90_000).select(second, today.plusDays(1))
        assertEquals(today, at(600_000).current(first, WidgetSelection.EXPIRE))
        assertEquals(today.plusDays(1), at(600_000).current(second, "mo.refresh"))
        at(610_000).select(second, today)
        assertCleared(first)
        assertCleared(second)
    }

    @Test fun delayedAlarmDoesNotLeaveAStaleMonthOnRefresh() {
        at(0).select(first, today.plusYears(1))
        assertEquals(today, at(900_000).current(first, "mo.refresh"))
        assertCleared(first)
    }

    @Test fun midnightAndRebootDiscardSelectionsEvenDuringTheTenMinutes() {
        val tomorrow = today.plusDays(1)
        at(0).select(first, today.minusDays(4))
        at(0).select(second, today.minusDays(3))
        assertEquals(tomorrow, WidgetSelection(ctx, tomorrow, start + 1000).current(first, "mo.midnight"))
        assertEquals(today, at(1000).current(second, Intent.ACTION_BOOT_COMPLETED))
        assertCleared(first)
        assertCleared(second)
    }

    @Test fun upgradeDiscardsUntimedSelectionsAndKeepsExistingDeadlines() {
        prefs.edit().putString("day$first", today.minusWeeks(1).toString())
            .putString("today$first", today.toString()).apply()
        at(0).select(second, today.plusMonths(1))
        assertEquals(today, at(300_000).current(first, Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(today.plusMonths(1), at(300_000).current(second, Intent.ACTION_MY_PACKAGE_REPLACED))
        assertEquals(today, at(600_000).current(second, WidgetSelection.EXPIRE))
        assertCleared(first)
        assertCleared(second)
    }

    private fun assertCleared(id: Int) {
        for (key in listOf("day", "today", "until")) assertFalse(prefs.contains("$key$id"))
    }
}
