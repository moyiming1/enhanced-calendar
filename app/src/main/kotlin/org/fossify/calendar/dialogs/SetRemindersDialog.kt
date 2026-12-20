package org.fossify.calendar.dialogs

import org.fossify.calendar.R
import org.fossify.calendar.activities.SimpleActivity
import org.fossify.calendar.databinding.DialogSetRemindersBinding
import org.fossify.calendar.helpers.REMINDER_OFF
import org.fossify.commons.dialogs.PermissionRequiredDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.getAlertDialogBuilder
import org.fossify.commons.extensions.getFormattedMinutes
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.openNotificationSettings
import org.fossify.commons.extensions.setupDialogStuff
import org.fossify.commons.extensions.showPickSecondsDialogHelper
import org.fossify.commons.extensions.viewBinding

class SetRemindersDialog(
    val activity: SimpleActivity,
    initialReminders: List<Int> = emptyList(),
    val callback: (reminders: ArrayList<Int>) -> Unit
) {
    private var mReminder1Minutes = initialReminders.getOrElse(0) { REMINDER_OFF }
    private var mReminder2Minutes = initialReminders.getOrElse(1) { REMINDER_OFF }
    private var mReminder3Minutes = initialReminders.getOrElse(2) { REMINDER_OFF }

    private val binding by activity.viewBinding(DialogSetRemindersBinding::inflate)

    init {
        binding.apply {
            setRemindersImage.applyColorFilter(activity.getProperTextColor())
            setReminders1.text = activity.getFormattedMinutes(mReminder1Minutes)
            setReminders2.text = activity.getFormattedMinutes(mReminder2Minutes)
            setReminders3.text = activity.getFormattedMinutes(mReminder3Minutes)
            if (mReminder1Minutes != REMINDER_OFF) setReminders2.beVisible()
            if (mReminder2Minutes != REMINDER_OFF) setReminders3.beVisible()

            setReminders1.setOnClickListener {
                activity.handleNotificationPermission { granted ->
                    if (granted) {
                        activity.showPickSecondsDialogHelper(
                            mReminder1Minutes,
                            showDuringDayOption = true
                        ) {
                            mReminder1Minutes = if (it == -1 || it == 0) it else it / 60
                            setReminders1.text = activity.getFormattedMinutes(mReminder1Minutes)
                            if (mReminder1Minutes != REMINDER_OFF) {
                                setReminders2.beVisible()
                            }
                        }
                    } else {
                        PermissionRequiredDialog(
                            activity = activity,
                            textId = org.fossify.commons.R.string.allow_notifications_reminders,
                            positiveActionCallback = { activity.openNotificationSettings() }
                        )
                    }
                }
            }

            setReminders2.setOnClickListener {
                activity.showPickSecondsDialogHelper(
                    mReminder2Minutes,
                    showDuringDayOption = true
                ) {
                    mReminder2Minutes = if (it == -1 || it == 0) it else it / 60
                    setReminders2.text = activity.getFormattedMinutes(mReminder2Minutes)
                    if (mReminder2Minutes != REMINDER_OFF) {
                        setReminders3.beVisible()
                    }
                }
            }

            setReminders3.setOnClickListener {
                activity.showPickSecondsDialogHelper(
                    mReminder3Minutes,
                    showDuringDayOption = true
                ) {
                    mReminder3Minutes = if (it == -1 || it == 0) it else it / 60
                    setReminders3.text = activity.getFormattedMinutes(mReminder3Minutes)
                }
            }

        }

        activity.getAlertDialogBuilder()
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ -> dialogConfirmed() }
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .apply {
                activity.setupDialogStuff(binding.root, this, R.string.event_reminders)
            }
    }

    private fun dialogConfirmed() {
        val tempReminders = arrayListOf(
            mReminder1Minutes,
            mReminder2Minutes,
            mReminder3Minutes
        ).filter { it != REMINDER_OFF }.sorted()
        val reminders = arrayListOf(
            tempReminders.getOrNull(0) ?: REMINDER_OFF,
            tempReminders.getOrNull(1) ?: REMINDER_OFF,
            tempReminders.getOrNull(2) ?: REMINDER_OFF
        )

        callback(reminders)
    }
}
