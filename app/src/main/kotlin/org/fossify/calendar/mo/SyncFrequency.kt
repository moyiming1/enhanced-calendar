package org.fossify.calendar.mo

import android.app.Activity
import android.content.Context

internal object SyncFrequency {
    private val options = linkedMapOf(
        15 to "每15分钟", 30 to "每30分钟", 60 to "每小时",
        120 to "每2小时", 360 to "每6小时", 720 to "每12小时",
        1440 to "每天", 0 to "仅手动"
    )
    val intervals = options.keys.toList()
    private fun settings(ctx: Context) = ctx.getSharedPreferences("mo_sync_settings", Context.MODE_PRIVATE)
    fun minutes(ctx: Context) = settings(ctx).getInt("minutes", 15).takeIf { it in options } ?: 15
    fun label(ctx: Context) = options.getValue(minutes(ctx))

    fun summary(ctx: Context): String {
        if (minutes(ctx) == 0) return "首次连接后，仅在点按“立即同步”或手动刷新时下载和上传日程。"
        return "新建和编辑后立即请求上传。连接失败时按所选间隔再试，也可手动同步。系统省电可能推迟后台任务。"
    }

    fun choose(activity: Activity, changed: () -> Unit) {
        activity.choiceSheet("CalDAV同步频率", options.values.toList(), intervals.indexOf(minutes(activity))) { index ->
            val value = intervals[index]
            if (value != minutes(activity)) {
                settings(activity).edit().putInt("minutes", value).apply()
                if (activity.account.hasCloudAccounts) {
                    SyncWorker.schedule(activity, value)
                    SyncPlan.arm(activity)
                    if (value != 0) SyncWorker.request(activity, foreground = true)
                }
            }
            changed()
        }
    }
}
