package org.fossify.calendar.mo

import android.app.Activity
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.fossify.calendar.R
import android.app.ActivityManager
import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationManagerCompat
import org.fossify.calendar.databinding.ActivitySettingsBinding

fun Activity.pinAgenda() {
    AlertDialog.Builder(this, R.style.MoPhoneDialog)
        .setItems(arrayOf("4×2", "4×3", "1×1　今日图标")) { _, index ->
            pinCalendarWidget(when (index) {
                0 -> CompactAgendaWidget::class.java
                1 -> AgendaWidget::class.java
                else -> TodayIcon::class.java
            })
        }
        .setNegativeButton("取消", null).showPhoneDialog("选择桌面组件尺寸")
}

internal fun Activity.pinCalendarWidget(provider: Class<out android.appwidget.AppWidgetProvider>) {
    val manager = AppWidgetManager.getInstance(this)
    val accepted = runCatching {
        manager.isRequestPinAppWidgetSupported &&
            manager.requestPinAppWidget(ComponentName(this, provider), null, null)
    }.getOrDefault(false)
    if (!accepted) {
        val choice = if (provider == TodayIcon::class.java) "1×1「今日图标」" else "4×2或4×3组件"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("在桌面添加日历")
            .setMessage("当前桌面未接受直接添加请求。请返回桌面，双指捏合或长按空白处，在小组件、卡片或插件列表中选择日程日历的$choice。")
            .setPositiveButton("知道了", null).show()
    }
}

/** Read public Android signals only. Vendor-specific power rules are not fully observable. */
fun Activity.showDeviceSettings(binding: ActivitySettingsBinding) {
    val info = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + packageName))
    fun open(intent: Intent) {
        if (runCatching { startActivity(intent) }.isFailure && runCatching { startActivity(info) }.isFailure) {
            Toast.makeText(this, "请在系统设置中打开日程日历的应用信息", Toast.LENGTH_LONG).show()
        }
    }
    val canNotify = NotificationManagerCompat.from(this).areNotificationsEnabled()
    val canSchedule = Build.VERSION.SDK_INT < 31 || getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    val restricted = Build.VERSION.SDK_INT >= 28 && getSystemService(ActivityManager::class.java).isBackgroundRestricted
    val exempt = getSystemService(android.os.PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    with(binding) {
        moNotifyStatus.text = if (canNotify) "通知已开启" else "通知未开启"
        moAlarmStatus.text = if (canSchedule) "可安排精确提醒" else "精确提醒受限，可能延迟"
        moPowerStatus.text = when {
            restricted -> "系统限制了后台活动 · 查看设置"
            exempt -> "已豁免Android电池优化 · 查看设置"
            else -> "受Android电池优化管理 · 查看设置"
        }
        moNotifyRow.setOnClickListener {
            open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
        moAlarmRow.setOnClickListener {
            if (!canSchedule && Build.VERSION.SDK_INT >= 31) open(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, info.data))
            else open(info)
        }
        moPowerRow.setOnClickListener {
            AlertDialog.Builder(this@showDeviceSettings, R.style.MoPhoneDialog)
                .setMessage("如果同步或提醒延迟，可在ColorOS设置中搜索“自启动”，允许日程日历自启动。再进入应用信息的耗电管理，允许后台活动。必要时可在最近任务中锁定应用。\n\n菜单名称可能随系统版本变化。这里仅能读取Android的电池优化状态，无法判断一加的全部后台限制。")
                .setPositiveButton("应用信息") { _, _ -> open(info) }
                .setNeutralButton("电池优化") { _, _ -> open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                .setNegativeButton("关闭", null).showPhoneDialog("后台同步与提醒")
        }
        val prefs = getSharedPreferences("mo_widget", Activity.MODE_PRIVATE)
        moClearWidget.isChecked = prefs.getBoolean("transparent", false)
        moClearWidget.styleToggle()
        moClearWidgetRow.setOnClickListener {
            moClearWidget.toggle()
            prefs.edit().putBoolean("transparent", moClearWidget.isChecked).apply()
            AgendaWidget.refresh(applicationContext)
        }
        moPinRow.setOnClickListener { pinAgenda() }
    }
}

internal fun AlertDialog.Builder.showPhoneDialog(title: String): AlertDialog {
    setCustomTitle(TextView(context).apply {
        text = title
        textSize = 18f
        setTypeface(android.graphics.Typeface.DEFAULT_BOLD)
        setTextColor(context.getColor(R.color.mo_main))
        setPadding(context.dp(20), context.dp(20), context.dp(20), context.dp(12))
    })
    val dialog = show()
    val color = context.getColor(R.color.mo_red)
    for (id in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
        dialog.getButton(id)?.setTextColor(color)
    }
    dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(context.getColor(R.color.mo_main))
    return dialog
}
