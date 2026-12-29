package org.fossify.calendar.mo

import android.content.Context
import androidx.annotation.DrawableRes
import org.fossify.calendar.R

// Use stable keys so a new resource table or an old dynamic-icon preference
// cannot accidentally select a different notification mask after an upgrade.
internal enum class NotificationIcon(val key: String, val title: String, @DrawableRes val image: Int) {
    MONTH("month", "月历", R.drawable.ic_calendar_vector),
    OUTLINE("outline", "线框", R.drawable.mo_notification_outline),
    CHECK("check", "日程勾选", R.drawable.mo_notification_check);

    fun save(ctx: Context) = prefs(ctx).edit().putString(KEY, key).apply()

    companion object {
        private const val KEY = "notification_mask"
        private fun prefs(ctx: Context) = ctx.getSharedPreferences("mo_display", Context.MODE_PRIVATE)
        fun selected(ctx: Context): NotificationIcon {
            val key = prefs(ctx).getString(KEY, null)
            return entries.firstOrNull { it.key == key } ?: MONTH
        }
    }
}
