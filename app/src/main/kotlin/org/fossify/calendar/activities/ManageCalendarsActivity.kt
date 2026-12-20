package org.fossify.calendar.activities

import android.os.Bundle
import org.fossify.calendar.mo.moStyle
import org.fossify.calendar.mo.isCloudCalendar
import org.fossify.calendar.R
import org.fossify.calendar.adapters.ManageCalendarsAdapter
import org.fossify.calendar.databinding.ActivityManageCalendarsBinding
import org.fossify.calendar.dialogs.EditCalendarDialog
import org.fossify.calendar.extensions.eventsHelper
import org.fossify.calendar.interfaces.DeleteCalendarsListener
import org.fossify.calendar.models.CalendarEntity
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.NavigationIcon
import org.fossify.commons.helpers.ensureBackgroundThread

class ManageCalendarsActivity : SimpleActivity(), DeleteCalendarsListener {

    private val binding by viewBinding(ActivityManageCalendarsBinding::inflate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        setupOptionsMenu()

        setupEdgeToEdge(padBottomSystem = listOf(binding.moCalContainer))
        binding.manageCalendarsList.addOnLayoutChangeListener { list, _, _, _, _, _, _, _, _ ->
            val cap = (binding.moCalContainer.height * .58f).toInt()
            if (cap > 0 && list.height > cap) list.layoutParams = list.layoutParams.apply { height = cap }
        }

        binding.moAddCalendar.setOnClickListener { showEditCalendarDialog() }
        updateTextColors(binding.manageCalendarsList)
    }

    override fun onResume() {
        super.onResume()
        setupTopAppBar(binding.manageCalendarsAppbar, NavigationIcon.Arrow)
        binding.manageCalendarsToolbar.moStyle()
        binding.manageCalendarsToolbar.menu.findItem(R.id.add_calendar).icon?.setTint(getColor(R.color.mo_red))
        getCalendars()
    }

    private fun showEditCalendarDialog(calendar: CalendarEntity? = null) {
        EditCalendarDialog(this, calendar?.copy()) {
            getCalendars()
        }
    }

    private fun getCalendars() {
        eventsHelper.getCalendars(this, false) {
            val adapter = ManageCalendarsAdapter(this, it, this, binding.manageCalendarsList) {
                showEditCalendarDialog(it as CalendarEntity)
            }
            binding.manageCalendarsList.adapter = adapter
        }
    }

    private fun setupOptionsMenu() {
        binding.manageCalendarsToolbar.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.add_calendar -> showEditCalendarDialog()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    override fun deleteCalendars(
        calendars: ArrayList<CalendarEntity>,
        deleteEvents: Boolean
    ): Boolean {
        if (calendars.isEmpty()) return false
        if (calendars.any { isCloudCalendar(it.id) }) {
            toast(R.string.mo_disconnect_first)
            return false
        }
        if (calendars.any { it.caldavCalendarId != 0 }) {
            toast(R.string.unsync_caldav_calendar)
            return false
        }

        ensureBackgroundThread {
            eventsHelper.deleteCalendars(calendars, deleteEvents)
        }

        return true
    }
}
