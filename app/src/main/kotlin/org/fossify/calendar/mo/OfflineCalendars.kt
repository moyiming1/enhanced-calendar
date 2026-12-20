package org.fossify.calendar.mo

import android.content.Context
import org.fossify.calendar.extensions.*
import org.fossify.calendar.models.CalendarEntity
import java.util.UUID

/** A kept offline calendar belongs to exactly one login and collection. */
internal object OfflineCalendars {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mo_offline", Context.MODE_PRIVATE)
    private fun key(user: String, url: String) = UUID.nameUUIDFromBytes((user + "\u0000" + url).toByteArray()).toString()
    fun ids(ctx: Context) = prefs(ctx).all.values.filterIsInstance<Long>().toSet()

    fun keep(ctx: Context, user: String, url: String, id: Long) {
        val calendar = ctx.calendarsDB.getCalendarWithId(id) ?: return
        check(prefs(ctx).edit().putLong(key(user, url), id).commit())
        ctx.calendarsDB.insertOrUpdate(calendar.copy(title = calendar.title.removeSuffix("（离线）") + "（离线）"))
    }

    fun forget(ctx: Context, id: Long) {
        val settings = prefs(ctx)
        val edit = settings.edit()
        settings.all.filterValues { it == id }.keys.forEach { edit.remove(it) }
        edit.commit()
    }

    fun connect(ctx: Context, user: String, selected: CollectionRef, color: Int): Long {
        require(selected.writable)
        val key = key(user, selected.url)
        val previous = prefs(ctx).getLong(key, -1L)
        val cached = ctx.calendarsDB.getCalendarWithId(previous)?.takeIf { it.caldavCalendarId == 0 }
        val name = selected.name
        val id = if (cached != null) {
            ctx.calendarsDB.insertOrUpdate(cached.copy(title = name))
            previous
        } else {
            ctx.eventsHelper.insertOrUpdateCalendarSync(CalendarEntity(null, name, color))
        }
        check(prefs(ctx).edit().putLong(key, id).commit())
        return id
    }
}
