package org.fossify.calendar.mo

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowCompat
import org.fossify.calendar.R
import org.fossify.calendar.extensions.config

object Appearance {
    val choices = listOf("跟随系统", "浅色", "深色")
    private val modes = listOf(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
        AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.MODE_NIGHT_YES)
    private fun prefs(c: Context) = c.getSharedPreferences("mo_display", Context.MODE_PRIVATE)
    fun mode(c: Context) = prefs(c).getInt("appearance", 0).coerceIn(0, 2)
    fun dark(c: Context) = when (mode(c)) {
        1 -> false
        2 -> true
        else -> c.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
    fun resolved(c: Context): Context {
        if (mode(c) == 0) return c
        val night = if (dark(c)) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
        return c.createConfigurationContext(Configuration(c.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        })
    }
    fun apply(c: Context) {
        val theme = resolved(c)
        c.config.apply {
            isSystemThemeEnabled = false // Fossify's dynamic wallpaper colors are independent of night mode.
            textColor = theme.getColor(R.color.mo_main)
            backgroundColor = theme.getColor(R.color.mo_background)
            primaryColor = theme.getColor(R.color.mo_red)
            accentColor = primaryColor
        }
        AppCompatDelegate.setDefaultNightMode(modes[mode(c)])
    }
    fun select(c: Context, index: Int) {
        if (index == mode(c)) return
        prefs(c).edit().putInt("appearance", index).apply()
        apply(c.applicationContext)
        AgendaWidget.refresh(c.applicationContext)
    }
}

fun Context.dp(value: Int) = (resources.displayMetrics.density * value + .5f).toInt()

fun android.app.Activity.styleBars() {
    WindowCompat.getInsetsController(window, window.decorView).apply {
        isAppearanceLightStatusBars = !Appearance.dark(this@styleBars)
        isAppearanceLightNavigationBars = !Appearance.dark(this@styleBars)
    }
}

fun com.google.android.material.appbar.MaterialToolbar.moStyle() {
    val surface = context.getColor(R.color.mo_page)
    setBackgroundColor(surface)
    // The app bar owns the top system inset on edge-to-edge screens.
    (parent as? com.google.android.material.appbar.AppBarLayout)?.apply {
        setBackgroundColor(surface)
        setStatusBarForegroundColor(surface)
        post {
            (context as? android.app.Activity)?.styleBars()
        }
    }
    setTitleTextColor(context.getColor(R.color.mo_main))
    isTitleCentered = true
    setNavigationIcon(R.drawable.mo_back)
    setNavigationIconTint(context.getColor(R.color.mo_red))
    elevation = 0f
    post {
        for (i in 0 until childCount) {
            (getChildAt(i) as? TextView)?.apply {
                textSize = 17f
                setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
            }
        }
    }
}

fun android.app.Activity.styleSettings(holder: android.widget.LinearLayout) {
    holder.setBackgroundColor(getColor(R.color.mo_page))
    holder.setPadding(dp(16), 0, dp(16), dp(28))
    val sections = mutableListOf<View>()
    fun finishGroup() {
        if (sections.isEmpty()) return
        val radius = dp(13).toFloat()
        sections.forEachIndexed { index, row ->
            val a = if (index == 0) radius else 0f
            val b = if (index == sections.lastIndex) radius else 0f
            val shape = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.mo_card_surface))
                cornerRadii = floatArrayOf(a,a,a,a,b,b,b,b)
            }
            row.background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x20777777), shape, null)
            row.minimumHeight = dp(48)
            (row.layoutParams as android.view.ViewGroup.MarginLayoutParams).bottomMargin = if (b == 0f) 1 else 0
        }
        sections.clear()
    }
    for (i in 0 until holder.childCount) {
        val row = holder.getChildAt(i)
        if (row.visibility == View.GONE) {
            if (row.id != View.NO_ID && resources.getResourceEntryName(row.id).endsWith("_divider")) finishGroup()
            continue
        }
        if (row is TextView && row.id != R.id.settings_mo_connect) {
            finishGroup()
            row.textSize = 14f
            row.setTypeface(android.graphics.Typeface.DEFAULT)
            row.setTextColor(getColor(R.color.mo_hint))
            row.setPadding(dp(12), dp(19), dp(12), dp(7))
        } else if (row.id != View.NO_ID && resources.getResourceEntryName(row.id).endsWith("_divider")) {
            row.visibility = View.GONE
            finishGroup()
        } else sections.add(row)
    }
    finishGroup()
    fun applySwitches(view: View) {
        if (view is android.widget.CompoundButton) view.styleToggle()
        if (view is android.view.ViewGroup) for (i in 0 until view.childCount) applySwitches(view.getChildAt(i))
    }
    applySwitches(holder)
}

fun com.google.android.material.appbar.MaterialToolbar.editorStyle(isNew: Boolean, cancel: () -> Unit) {
    moStyle()
    title = null
    isTitleCentered = false
    navigationIcon = null
    setContentInsetsRelative(0, 0)
    contentInsetEndWithActions = 0
    fun action(label: String, click: () -> Unit) = TextView(context).apply {
        text = label
        textSize = 17f
        gravity = android.view.Gravity.CENTER
        setTextColor(context.getColor(R.color.mo_red))
        setPadding(context.dp(16), 0, context.dp(16), 0)
        minHeight = context.dp(46)
        setOnClickListener { click() }
    }
    findViewWithTag<View>("cancel") ?: addView(action("取消", cancel).apply {
        tag = "cancel"
        layoutParams = androidx.appcompat.widget.Toolbar.LayoutParams(
            android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
        )
    })
    menu.findItem(R.id.save).actionView = action(if (isNew) "添加" else "完成") {
        menu.performIdentifierAction(R.id.save, 0)
    }.apply { setTypeface(android.graphics.Typeface.DEFAULT_BOLD) }
    overflowIcon?.mutate()?.setTint(context.getColor(R.color.mo_red))
}

fun android.widget.CompoundButton.styleToggle() {
    if (this is androidx.appcompat.widget.SwitchCompat) {
        if (this is com.google.android.material.materialswitch.MaterialSwitch) {
            trackDecorationDrawable = null
        }
        val active = intArrayOf(android.R.attr.state_checked)
        thumbTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        trackTintList = android.content.res.ColorStateList(arrayOf(active, intArrayOf()),
            intArrayOf(context.getColor(R.color.mo_green), context.getColor(R.color.mo_rule)))
    }
}

fun android.app.Activity.choiceSheet(title: String, choices: List<String>, selected: Int, choose: (Int) -> Unit) {
    val dialog = android.app.Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar)
    val column = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setPadding(dp(12), 0, dp(12), dp(20))
    }
    val rows = android.widget.LinearLayout(this).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        setBackgroundResource(R.drawable.mo_group)
        dividerDrawable = getDrawable(R.drawable.mo_line)
        showDividers = android.widget.LinearLayout.SHOW_DIVIDER_MIDDLE
    }
    fun option(label: String, primary: Boolean) = TextView(this).apply {
        gravity = android.view.Gravity.CENTER
        text = label
        textSize = if (primary) 18f else 14f
        setTextColor(getColor(if (primary) R.color.mo_red else R.color.mo_hint))
        minHeight = dp(if (primary) 54 else 42)
        setPadding(dp(20), dp(6), dp(20), dp(6))
    }
    rows.addView(option(title, false), -1, -2)
    choices.forEachIndexed { index, choice ->
        val line = android.widget.FrameLayout(this)
        val item = option(choice, true)
        item.isSelected = index == selected
        line.addView(item, -1, -2)
        if (item.isSelected) {
            item.setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
            line.addView(android.widget.ImageView(this).apply { setImageResource(R.drawable.mo_check) },
                android.widget.FrameLayout.LayoutParams(dp(24), dp(24), android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END)
                    .apply { marginEnd = dp(19) })
        }
        line.setOnClickListener { dialog.dismiss(); choose(index) }
        rows.addView(line, -1, -2)
    }
    column.addView(rows, -1, -2)
    column.addView(option("取消", true).apply {
        setBackgroundResource(R.drawable.mo_group)
        setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        setOnClickListener { dialog.dismiss() }
    }, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(9) })
    dialog.setContentView(android.widget.ScrollView(this).apply { addView(column) })
    dialog.window?.apply {
        setGravity(android.view.Gravity.BOTTOM)
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        setDimAmount(.3f)
    }
    dialog.show()
    dialog.window?.setLayout(minOf(window.decorView.width, dp(560)), -2)
}
