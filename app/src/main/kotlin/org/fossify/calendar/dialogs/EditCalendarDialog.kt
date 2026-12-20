package org.fossify.calendar.dialogs

import org.fossify.calendar.mo.cloudOwner
import org.fossify.calendar.mo.isCloudCalendar
import android.app.Activity
import android.widget.ImageView
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.core.widget.doAfterTextChanged
import org.fossify.calendar.mo.dp
import org.fossify.calendar.R
import org.fossify.calendar.databinding.DialogCalendarBinding
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.extensions.eventsHelper
import org.fossify.calendar.models.CalendarEntity
import org.fossify.commons.dialogs.ColorPickerDialog
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.setFillWithStroke
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.value
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.ensureBackgroundThread

class EditCalendarDialog(
    val activity: Activity,
    var calendar: CalendarEntity? = null,
    val callback: (calendar: CalendarEntity) -> Unit
) {
    private var isNewEvent = calendar == null
    private val binding by activity.viewBinding(DialogCalendarBinding::inflate)

    init {
        if (calendar == null) {
            calendar = CalendarEntity(null, "", activity.getProperPrimaryColor())
        }

        binding.apply {
            val remote = activity.isCloudCalendar(calendar!!.id)
            moFormTitle.setText(if (isNewEvent) R.string.add_new_type else R.string.edit_type)
            moOwner.text = when {
                remote -> activity.cloudOwner(calendar!!.id)?.label ?: "CalDAV"
                calendar!!.caldavCalendarId != 0 -> calendar!!.caldavEmail
                else -> "我的手机"
            }
            if (remote || calendar!!.caldavCalendarId != 0) moStorageNote.visibility = View.GONE
            if (calendar!!.caldavCalendarId != 0) moPalette.visibility = View.GONE
            val palette = listOf("红色" to 0xfffa3f44, "橙色" to 0xffff9500, "黄色" to 0xffffcc00,
                "绿色" to 0xff34c759, "蓝色" to 0xff007aff, "紫色" to 0xffaf52de, "粉色" to 0xffff2d55)
            if (isNewEvent) calendar!!.color = palette[4].second.toInt()
            palette.forEach { (name, color) ->
                val swatch = ImageView(activity).apply {
                    contentDescription = name
                    tag = color.toInt()
                    val diameter = activity.dp(30)
                    setImageDrawable(GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setSize(diameter, diameter)
                        setColor(color.toInt())
                    })
                    scaleType = ImageView.ScaleType.CENTER
                    setOnClickListener {
                        calendar!!.color = color.toInt()
                        setupColor(typeColor)
                    }
                }
                moPalette.addView(swatch, LinearLayout.LayoutParams(0, activity.dp(44), 1f))
            }
            setupColor(typeColor)
            typeTitle.setText(if (remote) calendar!!.localLabel() else calendar!!.title)
            typeColor.setOnClickListener {
                if (calendar?.caldavCalendarId == 0) {
                    ColorPickerDialog(
                        activity = activity,
                        color = calendar!!.color
                    ) { wasPositivePressed, color ->
                        if (wasPositivePressed) {
                            calendar!!.color = color
                            setupColor(typeColor)
                        }
                    }
                } else {
                    val currentColor = calendar!!.color
                    val colors =
                        activity.calDAVHelper.getAvailableCalDAVCalendarColors(calendar!!).keys.toIntArray()
                    SelectCalendarColorDialog(
                        activity = activity,
                        colors = colors,
                        currentColor = currentColor
                    ) {
                        calendar!!.color = it
                        setupColor(typeColor)
                    }
                }
            }
        }

        val sheet = Dialog(activity, if (org.fossify.calendar.mo.Appearance.dark(activity))
            android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)
        sheet.setContentView(binding.root)
        sheet.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(.42f)
        }
        binding.apply {
            colorPickerRow.setOnClickListener { typeColor.performClick() }
            moCancel.setOnClickListener { sheet.dismiss() }
            fun validate() {
                moDone.isEnabled = typeTitle.text.isNotBlank()
                moDone.alpha = if (moDone.isEnabled) 1f else .38f
            }
            typeTitle.doAfterTextChanged { validate() }
            validate()
            moDone.setOnClickListener {
                val title = typeTitle.value.trim()
                ensureBackgroundThread { calendarConfirmed(title, sheet) }
            }
        }
        sheet.show()
        val area = activity.window.decorView
        sheet.window?.setLayout(area.width, (area.height * .92).toInt())
        if (isNewEvent) binding.typeTitle.requestFocus()
    }

    private fun setupColor(view: ImageView) {
        view.setFillWithStroke(calendar!!.color, activity.getColor(R.color.mo_card_surface))
        with(binding.moPalette) {
            for (index in 0 until childCount) {
                val item = getChildAt(index)
                item.isSelected = item.tag == calendar!!.color
                item.background = if (!item.isSelected) null else GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setStroke(activity.dp(2), calendar!!.color)
                }
            }
        }
    }

    private fun calendarConfirmed(title: String, dialog: Dialog) {
        val existing = calendar!!
        val original = if (activity.isCloudCalendar(existing.id)) existing.localLabel() else existing.title
        val unchanged = !isNewEvent && title == original.trim()
        if (title.isEmpty()) {
            activity.toast(R.string.title_empty)
            return
        } else if (!unchanged && activity.eventsHelper.calendarTitleTaken(existing, title)) {
            activity.toast(R.string.type_already_exists)
            return
        }

        if (!unchanged) existing.title = title
        if (!unchanged && existing.caldavCalendarId != 0) {
            calendar!!.caldavDisplayName = title
        }

        calendar!!.id = activity.eventsHelper.insertOrUpdateCalendarSync(calendar!!)

        if (calendar!!.id != -1L) {
            activity.runOnUiThread {
                dialog.dismiss()
                callback(calendar!!)
            }
        } else {
            activity.toast(R.string.editing_calendar_failed)
        }
    }
}
