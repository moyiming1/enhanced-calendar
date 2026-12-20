package org.fossify.calendar.mo

import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.models.CalDAVCalendar
import java.time.ZoneId

/** A writable system destination for assistants which can choose a calendar.
 * Only new input is read. No personal CalDAV data is published to the provider. */
internal object VoiceInbox {
    const val label = "日程日历 · 默认"
    fun accountName(ctx: Context) = ctx.packageName + ".voice"
    fun owns(ctx: Context, c: CalDAVCalendar) = c.accountType == CalendarContract.ACCOUNT_TYPE_LOCAL &&
        c.accountName == accountName(ctx)

    // Preserve the provider row and all event IDs. Leave user-defined titles untouched.
    @SuppressLint("MissingPermission")
    fun current(ctx: Context, calendar: CalDAVCalendar): CalDAVCalendar {
        if (!owns(ctx, calendar) || calendar.displayName != "Mo默认日历") return calendar
        val uri = ContentUris.withAppendedId(Calendars.CONTENT_URI, calendar.id.toLong()).buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, calendar.accountName)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, calendar.accountType).build()
        val renamed = runCatching {
            ctx.contentResolver.update(uri, ContentValues().apply { put(Calendars.CALENDAR_DISPLAY_NAME, label) }, null, null)
        }.getOrNull() == 1
        if (!renamed) return calendar
        if (VoiceUpload.source(ctx) == calendar.id) ctx.account.edit().putString("voice_name", label).apply()
        return calendar.copy(displayName = label)
    }

    @SuppressLint("MissingPermission")
    fun create(ctx: Context): CalDAVCalendar = synchronized(PhoneCalendars) {
        check(PhoneCalendars.allowed(ctx))
        val helper = ctx.calDAVHelper
        helper.getCalDAVCalendars("", false).firstOrNull { owns(ctx, it) }?.let { return current(ctx, it) }
        val name = accountName(ctx)
        val type = CalendarContract.ACCOUNT_TYPE_LOCAL
        val uri = Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, name)
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, type).build()
        val values = ContentValues().apply {
            put(Calendars.ACCOUNT_NAME, name)
            put(Calendars.ACCOUNT_TYPE, type)
            put(Calendars.OWNER_ACCOUNT, name)
            put(Calendars.NAME, "mo-default-inbox")
            put(Calendars.CALENDAR_DISPLAY_NAME, label)
            put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER)
            put(Calendars.CALENDAR_TIME_ZONE, ZoneId.systemDefault().id)
            put(Calendars.CALENDAR_COLOR, 0xffe92a34.toInt())
            put(Calendars.VISIBLE, 1)
            put(Calendars.SYNC_EVENTS, 1)
        }
        val id = ContentUris.parseId(checkNotNull(ctx.contentResolver.insert(uri, values)))
        helper.getCalDAVCalendars(id.toString(), false).single().also { check(owns(ctx, it)) }
    }
}
