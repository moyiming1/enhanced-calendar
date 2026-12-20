package org.fossify.calendar.dialogs

import androidx.appcompat.app.AlertDialog
import org.fossify.calendar.mo.showPhoneDialog
import org.fossify.calendar.activities.SimpleActivity
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.extensions.config
import org.fossify.commons.helpers.ensureBackgroundThread

class ManageSyncedCalendarsDialog(activity: SimpleActivity, callback: (Set<Int>) -> Unit) {
    init {
        val ids = activity.config.getSyncedCalendarIdsAsList().toSet()
        ensureBackgroundThread {
            val calendars = activity.calDAVHelper.getCalDAVCalendars("", false)
                .sortedWith(compareBy({ it.accountName }, { it.displayName }))
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val builder = AlertDialog.Builder(activity, org.fossify.calendar.R.style.MoPhoneDialog)
                    .setNegativeButton("取消", null)
                if (calendars.isEmpty()) {
                    builder.setMessage("未找到可访问的系统日历。先请小布在系统日历中新建一条日程，再回来选择。如果日程只存在小布的待办或私有日历中，日程日历无法读取。")
                } else {
                    val labels = calendars.map { calendar ->
                        val name = calendar.displayName.ifBlank { "未命名日历" }
                        val owner = calendar.accountName.takeIf { it.isNotBlank() && it != name }
                        name + (if (calendar.canWrite()) "" else "（只读）") + (owner?.let { "\n$it" } ?: "")
                    }.toTypedArray()
                    val checked = BooleanArray(calendars.size) { calendars[it].id in ids }
                    builder.setMultiChoiceItems(labels, checked) { _, index, value -> checked[index] = value }
                        .setPositiveButton("完成") { _, _ ->
                            callback(calendars.filterIndexed { i, _ -> checked[i] }.map { it.id }.toSet())
                        }
                }
                if (ids.isNotEmpty()) builder.setNeutralButton("断开连接") { _, _ -> callback(emptySet()) }
                builder.showPhoneDialog("选择系统日历")
            }
        }
    }
}
