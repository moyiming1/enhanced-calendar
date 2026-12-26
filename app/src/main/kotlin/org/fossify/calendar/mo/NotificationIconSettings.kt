package org.fossify.calendar.mo

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.widget.Toast
import androidx.core.app.NotificationCompat
import org.fossify.calendar.databinding.ActivitySettingsBinding

// A single silent preview, separate from calendar events and their channels.
internal object IconPreview {
    const val TAG = "mo.icon.preview"
    const val ID = 1

    fun post(ctx: Context): Boolean {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) return false
        val channel = NotificationChannel(TAG, "通知图标测试", NotificationManager.IMPORTANCE_DEFAULT)
        channel.setSound(null, null)
        channel.enableVibration(false)
        manager.createNotificationChannel(channel)
        if (manager.getNotificationChannel(TAG)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val preview = NotificationCompat.Builder(ctx, TAG)
            .calendarIcon(ctx)
            .setCategory(Notification.CATEGORY_EVENT)
            .setContentTitle("日程提醒预览")
            .setContentText("这是测试通知，90秒后自动消失。")
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(90000L)
            .build()
        manager.notify(TAG, ID, preview)
        return true
    }
}

internal fun Activity.setupNotificationIcons(binding: ActivitySettingsBinding) {
    binding.moNotificationIconRow.setOnClickListener {
        val sent = runCatching { IconPreview.post(this) }.getOrDefault(false)
        val message = if (sent) "已试发通知，下拉查看效果" else "请在系统设置中允许日程日历发送测试通知"
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
