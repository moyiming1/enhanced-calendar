package org.fossify.calendar.mo

import android.content.Context
import androidx.core.app.NotificationCompat
import org.fossify.calendar.R

// Always supply a transparent mask to SystemUI. The full-colour, undated
// package icon is used separately by launchers and some notification panels.
internal fun NotificationCompat.Builder.calendarIcon(ctx: Context): NotificationCompat.Builder =
    setSmallIcon(NotificationIcon.selected(ctx).image)
        .setColor(Appearance.resolved(ctx).getColor(R.color.mo_notification_blue))
