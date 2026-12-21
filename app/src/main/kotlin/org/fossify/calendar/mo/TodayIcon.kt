package org.fossify.calendar.mo

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import org.fossify.calendar.R
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.helpers.EVENT_OCCURRENCE_TS
import org.fossify.calendar.helpers.EVENT_ID

// An undated tap means "today" at tap time, even after a month or year boundary.
internal const val OPEN_MONTH_AGENDA = "org.fossify.calendar.mo.OPEN_MONTH_AGENDA"

internal fun Context.monthAgendaTap(id: Long? = null, occurrence: Long? = null): PendingIntent {
    val target = Intent(this, MainActivity::class.java).setAction(OPEN_MONTH_AGENDA)
    if (occurrence != null) target.putExtra(EVENT_OCCURRENCE_TS, occurrence)
    // Extras don't distinguish PendingIntents. Keep the widget and every reminder separate.
    if (id != null) {
        target.putExtra(EVENT_ID, id)
        target.data = android.net.Uri.parse("calendar-reminder://local/$id/$occurrence")
    }
    return PendingIntent.getActivity(this, id?.toInt() ?: 0, target,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
}

class TodayIcon : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.mo_date_widget)
        views.setOnClickPendingIntent(R.id.date_launcher, context.monthAgendaTap())
        manager.updateAppWidget(ids, views)
    }
}

internal fun NotificationCompat.Builder.liveDate(context: Context, title: String, details: String): NotificationCompat.Builder {
    fun card(expanded: Boolean) = RemoteViews(context.packageName, R.layout.mo_reminder).apply {
        setTextViewText(R.id.reminder_title, title)
        setTextViewText(R.id.reminder_details, details)
        if (expanded) {
            setInt(R.id.reminder_title, "setMaxLines", 2)
            setInt(R.id.reminder_details, "setMaxLines", 7)
        }
    }
    return setColor(context.getColor(R.color.mo_red))
        .setStyle(NotificationCompat.DecoratedCustomViewStyle())
        .setCustomContentView(card(false))
        .setCustomHeadsUpContentView(card(false))
        .setCustomBigContentView(card(true))
}
