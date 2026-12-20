package org.fossify.calendar.mo

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import org.fossify.calendar.extensions.*
import org.fossify.calendar.jobs.CalDAVUpdateListener
import org.fossify.calendar.models.CalendarEntity
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

internal data class EventDraft(
    val start: Long, val end: Long, val allDay: Boolean,
    val title: String?, val location: String?, val notes: String?
)

// CalendarContract uses milliseconds and an exclusive UTC end date for all-day events.
// Fossify's editor uses local seconds and an inclusive last day.
internal fun Intent.eventDraft(defaultMinutes: Int, now: Long = System.currentTimeMillis()): EventDraft {
    val zone = ZoneId.systemDefault()
    val allDay = getBooleanExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false)
    fun timestamp(key: String) = getLongExtra(key, -1L).takeIf { it in 0..253402214399999L }
    val start = timestamp(CalendarContract.EXTRA_EVENT_BEGIN_TIME) ?: timestamp(Events.DTSTART)
    val end = timestamp(CalendarContract.EXTRA_EVENT_END_TIME) ?: timestamp(Events.DTEND)
    val (first, last) = if (allDay) {
        fun date(value: Long) = Instant.ofEpochMilli(value).atZone(ZoneOffset.UTC).toLocalDate()
        val day = start?.let(::date) ?: Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val through = end?.let { date(it).minusDays(1) }?.takeIf { it >= day } ?: day
        day.atStartOfDay(zone).toEpochSecond() to through.atStartOfDay(zone).toEpochSecond()
    } else {
        val begin = (start ?: now) / 1000
        val minutes = defaultMinutes.takeIf { it > 0 } ?: 60
        begin to (end?.div(1000)?.takeIf { it > begin } ?: (begin + minutes * 60L))
    }
    fun text(key: String) = getCharSequenceExtra(key)?.toString()
    return EventDraft(first, last, allDay, text(Events.TITLE) ?: text(Intent.EXTRA_TITLE),
        text(Events.EVENT_LOCATION), text(Events.DESCRIPTION) ?: text(Intent.EXTRA_TEXT))
}

/** Shared by the calendar chooser, background refresh and foreground refresh. */
internal object PhoneCalendars {
    fun allowed(ctx: Context) = listOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        .all { ctx.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    @Synchronized
    fun select(ctx: Context, selected: Set<Int>) {
        val config = ctx.config
        val db = ctx.calendarsDB
        val helper = ctx.calDAVHelper
        val keep = if (selected.isEmpty()) emptyList() else {
            check(allowed(ctx))
            helper.getCalDAVCalendars(selected.joinToString(","), false).also { calendars ->
                check(calendars.map { it.id }.toSet() == selected)
            }
        }
        // Only remove provider-backed copies. Never delete the phone's original events
        // or merge these rows into the private calendar used by SyncWorker.
        val removed = db.getCalendars().filter { it.caldavCalendarId != 0 && it.caldavCalendarId !in selected }
        removed.forEach { helper.deleteCalDAVCalendarEvents(it.caldavCalendarId.toLong()) }
        if (removed.isNotEmpty()) {
            val ids = removed.map { it.id.toString() }.toSet()
            config.removeDisplayCalendars(ids.toHashSet())
            config.quickFilterCalendars = config.quickFilterCalendars - ids
            if (config.defaultCalendarId.toString() in ids) config.defaultCalendarId = -1L
            db.deleteCalendars(removed)
        }
        keep.forEach { phone ->
            val cached = db.getCalendarWithCalDAVCalendarId(phone.id)
            if (cached == null) {
                ctx.eventsHelper.insertOrUpdateCalendarSync(CalendarEntity(
                    null, phone.displayName, phone.color, phone.id, phone.displayName, phone.accountName
                ))
            } else {
                config.addDisplayCalendar(cached.id.toString())
            }
        }
        config.caldavSyncedCalendarIds = selected.joinToString(",")
        config.caldavSync = selected.isNotEmpty()
        CalDAVUpdateListener.ensureScheduled(ctx)
        if (selected.isEmpty()) ctx.updateWidgets()
        else helper.refreshCalendars(false, true) {}
    }
}
