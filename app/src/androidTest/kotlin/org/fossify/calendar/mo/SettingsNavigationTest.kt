package org.fossify.calendar.mo

import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.activities.SettingsActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SettingsNavigationTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val context = runner.targetContext

    private fun visit(page: String?, inspect: (SettingsActivity) -> Unit) {
        val intent = Intent(context, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (page != null) intent.putExtra(SettingsPage.EXTRA, page)
        val activity = runner.startActivitySync(intent) as SettingsActivity
        try {
            runner.waitForIdleSync()
            runner.runOnMainSync { inspect(activity) }
        } finally {
            runner.runOnMainSync { activity.finish() }
            runner.waitForIdleSync()
        }
    }

    @Test fun indexListsEachCategoryOnceAndKeepsUpdateLast() {
        for (value in listOf(null, "unknown")) visit(value) { screen ->
            val root = screen.findViewById<ViewGroup>(R.id.settings_index)
            val titles = root.descendants.filter { it.id == R.id.category_name }.map { (it as TextView).text }.toList()
            assertEquals(SettingsPage.entries.map { it.title }, titles)
            val update = screen.findViewById<View>(R.id.mo_update_row)
            assertSame(root.getChildAt(root.childCount - 1), update.parent)
            assertTrue(update.hasOnClickListeners())
            assertNull(screen.findViewById<View>(R.id.settings_holder))
        }
    }

    @Test fun detailPagesUseConsistentTextSizesAfterBinding() {
        val secondaryIds = setOf(
            R.id.mo_appearance_value, R.id.mo_frequency_value, R.id.mo_history_limit,
            R.id.mo_power_status, R.id.mo_notify_status, R.id.mo_alarm_status,
            R.id.mo_holiday_status, R.id.mo_lunar_note, R.id.mo_voice_status, R.id.mo_phone_status
        )
        for (page in SettingsPage.entries) visit(page.name) { screen ->
            val root = screen.findViewById<ViewGroup>(page.container)
            val primary = screen.resources.getDimension(R.dimen.mo_settings_primary_size)
            val secondary = screen.resources.getDimension(R.dimen.mo_settings_secondary_size)
            val labels = root.descendants.filterIsInstance<TextView>().filter { it.text.isNotBlank() }.toList()
            assertTrue(page.title, labels.isNotEmpty())
            for (label in labels) {
                val params = label.layoutParams as? RelativeLayout.LayoutParams
                val belowLabel = params != null && params.getRule(RelativeLayout.BELOW) != 0
                val small = label.parent === root || belowLabel || label.id in secondaryIds
                val description = page.title + " / " + label.text
                assertEquals(description, if (small) secondary else primary, label.textSize, 1f)
                val layout = label.layout ?: continue
                if (label.isShown && label.isLaidOut) {
                    assertTrue(description, layout.height <= label.height)
                    for (line in 0 until layout.lineCount) assertEquals(description, 0, layout.getEllipsisCount(line))
                }
            }
        }
    }

    @Test fun everyPageIsIsolatedAndHasWorkingControls() {
        val actions = mapOf(
            SettingsPage.APPEARANCE to listOf(R.id.settings_mo_connect, R.id.mo_frequency_row, R.id.schedule_icon_row),
            SettingsPage.REMINDERS to listOf(R.id.mo_sync_history, R.id.mo_manage_holidays, R.id.mo_holiday_refresh),
            SettingsPage.CALENDAR to listOf(R.id.mo_lunar_row, R.id.settings_manage_calendars_holder),
            SettingsPage.EVENTS to listOf(R.id.settings_default_calendar_holder, R.id.settings_default_duration_holder),
            SettingsPage.WIDGETS to listOf(R.id.mo_clear_widget_row, R.id.mo_pin_row),
            SettingsPage.ASSISTANT to listOf(R.id.mo_phone_row),
            SettingsPage.DATA to listOf(R.id.events_import_holder, R.id.settings_export_holder)
        )
        for (page in SettingsPage.entries) visit(page.name) { screen ->
            val current = screen.findViewById<ViewGroup>(page.container)
            assertTrue(current.isShown)
            assertNull(screen.findViewById<View>(R.id.mo_update_row))
            for ((other, ids) in actions) {
                for (id in ids) {
                    val row = screen.findViewById<View>(id)
                    assertEquals(page == other, row.isShown)
                    if (page == other) assertTrue(row.hasOnClickListeners())
                }
            }
            if (page == SettingsPage.APPEARANCE) {
                val language = current.findViewById<View>(R.id.settings_language_holder)
                assertEquals(android.os.Build.VERSION.SDK_INT >= 33, language.isShown)
            }
            if (page == SettingsPage.REMINDERS) {
                val group = current.getChildAt(current.childCount - 1) as ViewGroup
                assertEquals(R.id.mo_holiday_refresh, group.getChildAt(group.childCount - 1).id)
            }
        }
    }
}
