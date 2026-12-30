package org.fossify.calendar.mo

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.LinearLayout
import androidx.annotation.DrawableRes
import androidx.annotation.IdRes
import org.fossify.calendar.R
import org.fossify.calendar.activities.SettingsActivity
import org.fossify.calendar.databinding.ActivitySettingsHomeBinding
import org.fossify.calendar.databinding.MoSettingsCategoryBinding

internal enum class SettingsPage(
    @IdRes val container: Int, val title: String, val summary: String,
    @DrawableRes val icon: Int, val color: Int
) {
    APPEARANCE(R.id.page_appearance, "外观", "显示模式、图标、语言与同步账号", R.drawable.mo_pref_appearance, 0xff3478e5.toInt()),
    REMINDERS(R.id.page_reminders, "提醒", "同步记录、通知与节假日管理", R.drawable.ic_bell_outline_vector, 0xffed4752.toInt()),
    CALENDAR(R.id.page_calendar, "日历视图", "管理日历、农历、月视图与周视图", R.drawable.ic_calendar_vector, 0xff5264cf.toInt()),
    EVENTS(R.id.page_events, "日程与任务", "默认日历、日程列表与任务", R.drawable.mo_pref_tasks, 0xffe4822c.toInt()),
    WIDGETS(R.id.page_widgets, "桌面组件", "添加组件、背景与字号", R.drawable.mo_pref_widgets, 0xff2486c2.toInt()),
    ASSISTANT(R.id.page_assistant, "小布与系统日历", "小布助手转存、系统日历显示", R.drawable.mo_pref_voice, 0xff8760d6.toInt()),
    DATA(R.id.page_data, "数据与备份", "自动备份、导入与导出", R.drawable.mo_pref_archive, 0xff596e89.toInt());

    companion object {
        const val EXTRA = "settings_page"
        fun from(intent: Intent) = entries.firstOrNull { it.name == intent.getStringExtra(EXTRA) }
    }
}

internal fun SettingsActivity.setupSettingsIndex(home: ActivitySettingsHomeBinding) {
    fun add(group: LinearLayout, page: SettingsPage) {
        group.clipToOutline = true
        val row = MoSettingsCategoryBinding.inflate(layoutInflater, group, false)
        row.categoryName.text = page.title
        row.categorySummary.text = page.summary
        row.categoryIcon.background = GradientDrawable().apply {
            setColor(page.color)
            cornerRadius = dp(9).toFloat()
        }
        row.categoryIcon.setImageResource(page.icon)
        row.categoryIcon.setColorFilter(Color.WHITE)
        row.root.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java).putExtra(SettingsPage.EXTRA, page.name))
        }
        group.addView(row.root)
    }
    for (page in SettingsPage.entries) {
        val group = when (page) {
            SettingsPage.APPEARANCE, SettingsPage.REMINDERS -> home.settingsPrimary
            SettingsPage.DATA -> home.settingsData
            else -> home.settingsCalendar
        }
        add(group, page)
    }
}
