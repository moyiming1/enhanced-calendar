package org.fossify.calendar.mo

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.*
import org.fossify.calendar.R
import org.fossify.calendar.extensions.config
import org.fossify.commons.extensions.hideKeyboard
import org.joda.time.DateTime

private fun Activity.pickerTheme() = ContextThemeWrapper(this, if (Appearance.dark(this))
    android.R.style.Theme_Material_NoActionBar else android.R.style.Theme_Material_Light_NoActionBar)

private fun Activity.wheel(title: String, picker: View, done: () -> Unit) {
    hideKeyboard()
    val dialog = Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar)
    val box = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setBackgroundResource(R.drawable.mo_sheet)
        setPadding(0, dp(6), 0, dp(20))
    }
    val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
    fun label(text: String, action: Boolean) = TextView(this).apply {
        this.text = text
        gravity = Gravity.CENTER
        textSize = 17f
        setTextColor(getColor(if (action) R.color.mo_red else R.color.mo_main))
        if (!action) setTypeface(Typeface.DEFAULT_BOLD)
    }
    bar.addView(label("取消", true).apply { setOnClickListener { dialog.dismiss() } }, dp(74), dp(48))
    bar.addView(label(title, false), LinearLayout.LayoutParams(0, dp(48), 1f))
    bar.addView(label("完成", true).apply {
        setTypeface(Typeface.DEFAULT_BOLD)
        setOnClickListener {
            picker.clearFocus()
            done()
            dialog.dismiss()
        }
    }, dp(74), dp(48))
    box.addView(bar, -1, -2)
    box.addView(picker, -2, -2)
    dialog.setContentView(ScrollView(this).apply { addView(box) })
    dialog.window?.apply {
        setGravity(Gravity.BOTTOM)
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        setDimAmount(.3f)
    }
    dialog.show()
    dialog.window?.setLayout(minOf(window.decorView.width, dp(560)), -2)
}

fun Activity.dateWheel(title: String, current: DateTime, result: (Int, Int, Int) -> Unit) {
    val picker = LayoutInflater.from(pickerTheme()).inflate(R.layout.mo_date_wheel, null) as DatePicker
    picker.init(current.year, current.monthOfYear - 1, current.dayOfMonth, null)
    wheel(title, picker) { result(picker.year, picker.month, picker.dayOfMonth) }
}

fun Activity.timeWheel(title: String, current: DateTime, result: (Int, Int) -> Unit) {
    val picker = LayoutInflater.from(pickerTheme()).inflate(R.layout.mo_time_wheel, null) as TimePicker
    picker.setIs24HourView(config.use24HourFormat)
    picker.hour = current.hourOfDay
    picker.minute = current.minuteOfHour
    wheel(title, picker) { result(picker.hour, picker.minute) }
}
