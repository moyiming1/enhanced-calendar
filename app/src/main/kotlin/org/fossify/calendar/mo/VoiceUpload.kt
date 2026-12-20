package org.fossify.calendar.mo

import android.annotation.SuppressLint
import android.content.Context
import android.provider.CalendarContract.Events
import androidx.room.*
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.CALDAV
import org.fossify.calendar.helpers.SOURCE_SIMPLE_CALENDAR
import org.fossify.calendar.models.CalDAVCalendar
import org.fossify.calendar.models.Event
import java.util.UUID

// The mapping survives refreshes and restarts. A missing cloud row is a tombstone:
// deleting an uploaded event must not make the next scan upload it again.
@Entity(tableName = "mo_voice_links", primaryKeys = ["target", "origin"])
data class VoiceLink(
    val target: Long, val origin: String, val phoneId: Long, val cloudId: Long,
    val phoneHash: String, val cloudHash: String, val owned: Boolean
)

@Dao
interface VoiceLinksDao {
    @Query("SELECT * FROM mo_voice_links WHERE target = :target")
    fun links(target: Long): List<VoiceLink>
    @Query("SELECT * FROM mo_voice_links WHERE origin LIKE :prefix")
    fun bySource(prefix: String): List<VoiceLink>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun store(link: VoiceLink)
    @Query("SELECT * FROM mo_voice_links WHERE phoneId IN (:ids)")
    fun forPhones(ids: List<Long>): List<VoiceLink>
    @Query("""SELECT EXISTS(SELECT 1 FROM mo_voice_links AS link
        JOIN events AS cloud ON cloud.id = link.cloudId AND cloud.event_type = link.target
        WHERE link.phoneId = :phone AND link.owned = 1)""")
    fun hasCloudReminderOwner(phone: Long): Boolean
    @Query("DELETE FROM mo_voice_links WHERE target = :target")
    fun clear(target: Long)
}

internal object VoiceUpload {
    private const val SOURCE = "voice_source"
    private const val BASE = "voice_after"
    private const val WATERMARK = "voice_last_seen"
    private const val FULL = "voice_checked_at"
    private const val IDENTITY = "voice_identity"
    private const val ALL = "voice_all"
    private val assistants = setOf("com.heytap.speechassist", "com.coloros.speechassist", "com.oppo.speechassist")
    // The provider calendar is an input, never the destination. Resolve the current
    // default for each new event. Already routed entries keep their original link.
    fun destination(ctx: Context): Long {
        val chosen = ctx.config.defaultCalendarId
        return if (chosen > 0) chosen else ctx.account.getLong("id", -1L)
    }
    // The input is a system calendar. The destination must be an actual app
    // calendar, either local or currently connected, never another provider row.
    fun canRoute(ctx: Context, id: Long): Boolean = id > 0 &&
        ctx.calendarsDB.getCalendarWithId(id)?.caldavCalendarId == 0 &&
        (id !in OfflineCalendars.ids(ctx) || ctx.isCloudCalendar(id))

    fun source(ctx: Context) = ctx.account.getInt(SOURCE, -1)
    fun wholeCalendar(ctx: Context) = ctx.account.getBoolean(ALL, false)
    private fun identity(c: CalDAVCalendar) = UUID.nameUUIDFromBytes(
        listOf(c.accountType, c.accountName, c.id.toString()).joinToString("\u0000").toByteArray()).toString()

    fun disable(ctx: Context) = synchronized(PhoneCalendars) {
        if (source(ctx) >= 0) ctx.account.edit().remove(SOURCE).remove(BASE).remove(IDENTITY).remove(WATERMARK).remove(FULL)
            .remove("voice_target").remove(ALL).remove("voice_observed").remove("voice_name").apply()
        org.fossify.calendar.jobs.CalDAVUpdateListener.ensureScheduled(ctx)
    }

    @SuppressLint("MissingPermission")
    fun enable(ctx: Context, calendar: CalDAVCalendar, all: Boolean) = synchronized(PhoneCalendars) {
        check(PhoneCalendars.allowed(ctx) && calendar.canWrite())
        val target = destination(ctx)
        check(canRoute(ctx, target))
        val last = checkNotNull(ctx.contentResolver.query(Events.CONTENT_URI, arrayOf(Events._ID),
            "${Events.CALENDAR_ID}=?", arrayOf(calendar.id.toString()), "${Events._ID} DESC")).use {
            if (it.moveToFirst()) it.getLong(0) else 0L
        }
        check(ctx.account.edit().remove("voice_target").putInt(SOURCE, calendar.id).putLong(BASE, last).putLong(WATERMARK, last).remove(FULL)
            .putString(IDENTITY, identity(calendar)).putBoolean(ALL, all).remove("voice_observed")
            .putString("voice_name", calendar.displayName).commit())
        val selected = ctx.config.getSyncedCalendarIdsAsList().toSet()
        if (calendar.id in selected) PhoneCalendars.select(ctx, selected - calendar.id)
        org.fossify.calendar.jobs.CalDAVUpdateListener.ensureScheduled(ctx, replace = true)
        org.fossify.calendar.jobs.PhoneChanges.signal(ctx)
    }

    // Android may report a system proxy instead of the assistant. Do not guess from
    // meeting text, time or location. Unmarked rows require the separate calendar opt-in.
    internal fun recognized(custom: String?, mutators: String?): Boolean =
        custom in assistants || mutators?.split(',')?.map { it.trim() }?.firstOrNull() in assistants

    fun scan(ctx: Context, requestUpload: Boolean = true, stats: Stats = Stats(), quick: Boolean = false) {
        if (ctx.account.contains("voice_target") && source(ctx) >= 0 && PhoneCalendars.allowed(ctx)) {
            synchronized(PhoneCalendars) {
                val selected = ctx.config.getSyncedCalendarIdsAsList().toSet()
                if (source(ctx) in selected) PhoneCalendars.select(ctx, selected - source(ctx))
                ctx.account.edit().remove("voice_target").apply()
            }
        }
        val target = destination(ctx)
        if (source(ctx) < 0 || target <= 0 || !PhoneCalendars.allowed(ctx)) return
        val db = EventsDatabase.getInstance(ctx)
        if (transfer(ctx, db, target, stats, quick) && ctx.isCloudCalendar(target)) {
            if (requestUpload) SyncWorker.request(ctx, changed = true, calendarId = target)
            else SyncPlan.mark(ctx, target, enqueue = false)
        }
    }

    @SuppressLint("MissingPermission")
    private fun candidates(ctx: Context, source: Int, after: Long): Map<Long, String?> {
        val selection = "${Events.CALENDAR_ID}=? AND ${Events._ID}>? AND ${Events.DELETED}=0"
        val args = arrayOf(source.toString(), after.toString())
        val normal = arrayOf(Events._ID, Events.UID_2445, Events.CUSTOM_APP_PACKAGE)
        fun query(columns: Array<String>) = ctx.contentResolver.query(Events.CONTENT_URI, columns, selection, args, null)
        val cursor = runCatching { query(normal + Events.MUTATORS) }.getOrNull() ?: query(normal)
        val eligible = mutableMapOf<Long, String?>()
        cursor?.use {
            while (it.moveToNext()) {
                val assistant = recognized(it.getString(2), if (it.columnCount > 3) it.getString(3) else null)
                if (assistant || wholeCalendar(ctx)) eligible[it.getLong(0)] = it.getString(1)?.takeIf(String::isNotBlank)
            }
        }
        return eligible
    }

    // Also recognise a copy already in the target calendar, even if alarm defaults differ.
    internal fun same(a: Event, b: Event) = a.title.trim() == b.title.trim() &&
        a.startTS == b.startTS && a.endTS == b.endTS && a.getIsAllDay() == b.getIsAllDay() &&
        a.location.trim() == b.location.trim() && a.description.trim() == b.description.trim() &&
        a.repeatInterval == b.repeatInterval && a.repeatRule == b.repeatRule &&
        a.repeatLimit == b.repeatLimit && a.repetitionExceptions == b.repetitionExceptions

    fun transfer(ctx: Context, db: EventsDatabase, target: Long, stats: Stats, quick: Boolean = false): Boolean = synchronized(PhoneCalendars) {
        val id = source(ctx)
        if (id < 0 || target != destination(ctx) || !PhoneCalendars.allowed(ctx)) return false
        if (!canRoute(ctx, target)) return false
        val calendar = ctx.calDAVHelper.getCalDAVCalendars(id.toString(), false).singleOrNull() ?: return false
        val identity = identity(calendar)
        if (identity != ctx.account.getString(IDENTITY, null)) return false
        VoiceInbox.current(ctx, calendar)
        // Provider notifications always revisit earlier rows (including edits).
        // A routine sync after a recent scan only needs to catch new IDs.
        val stamp = System.currentTimeMillis()
        val base = ctx.account.getLong(BASE, Long.MAX_VALUE)
        val after = if (quick && stamp - ctx.account.getLong(FULL, 0) in 0L until 3_600_000L)
            ctx.account.getLong(WATERMARK, base) else base
        val selected = candidates(ctx, id, after)
        if (selected.isEmpty()) return false
        val incoming = ctx.calDAVHelper.voiceEvents(calendar, target, selected.keys)
        val dao = db.EventsDao()
        val links = db.voiceLinks()
        val reminders = mutableListOf<Event>()
        var linked = false
        db.runInTransaction(Runnable {
            val known = links.bySource("$identity/%").associateBy { it.origin }.toMutableMap()
            val mirrored = if (id in ctx.config.getSyncedCalendarIdsAsList())
                dao.getEventsFromCalDAVCalendar("$CALDAV-$id").associateBy { it.importId }
                else emptyMap()
            val cloud by lazy { dao.getAllEventsWithCalendarIds(listOf(target)).associateBy { it.id!! }.toMutableMap() }
            val uids by lazy {
                db.bindings().all(target).associate { binding ->
                    binding.original.lineSequence().firstOrNull { it.startsWith("UID:", true) }?.drop(4) to binding.eventId
                }
            }
            for ((row, event) in incoming) {
                if (event.isEventCanceled() || event.title.isBlank()) continue
                val phoneId = mirrored[event.importId]?.id ?: -row
                val uid = selected[row]
                // Some providers reinsert the same UID under a new row ID.
                val stable = uid?.let { "uid-" + UUID.nameUUIDFromBytes(it.toByteArray()) } ?: "row-$row"
                val origin = "$identity/$stable"
                val phoneHash = Icalendar.fingerprint(event)
                val link = known[origin] ?: known["$identity/row-$row"]
                    ?: known.values.firstOrNull { it.phoneId == phoneId }
                val copy = event.copy(id = null, source = SOURCE_SIMPLE_CALENDAR, calendarId = target,
                    attendees = emptyList(), color = 0, importId = "mo-voice-" + UUID.nameUUIDFromBytes(origin.toByteArray()))
                if (link != null) {
                    if (link.target != target) continue
                    if (link.phoneId != phoneId) {
                        links.store(link.copy(phoneId = phoneId))
                        linked = true
                    }
                    if (!link.owned || link.phoneHash == phoneHash) continue
                    val saved = cloud[link.cloudId] ?: continue
                    val current = Icalendar.fingerprint(saved)
                    if (current != link.cloudHash && current != phoneHash) {
                        stats.conflicts++
                        continue
                    }
                    copy.id = link.cloudId
                    copy.importId = saved.importId
                    if (current != phoneHash) {
                        dao.update(copy)
                        reminders.add(copy)
                    }
                    cloud[link.cloudId] = copy
                    links.store(link.copy(phoneId = phoneId, phoneHash = phoneHash, cloudHash = phoneHash))
                } else {
                    val existing = uid?.let { uids[it] }?.let { cloud[it] }
                        ?: cloud.values.firstOrNull { it.importId == copy.importId || same(it, copy) }
                    val cloudId = existing?.id ?: dao.insertOrUpdate(copy).also {
                        copy.id = it
                        cloud[it] = copy
                        reminders.add(copy)
                    }
                    val match = VoiceLink(target, origin, phoneId, cloudId, phoneHash,
                        Icalendar.fingerprint(existing ?: copy), existing == null)
                    known[origin] = match
                    links.store(match)
                    linked = true
                }
            }
        })
        val seen = incoming.maxOfOrNull { it.first }
        if (seen != null && source(ctx) == id) {
            val progress = ctx.account.edit().putLong(WATERMARK, maxOf(seen, ctx.account.getLong(WATERMARK, base)))
            if (after == base) progress.putLong(FULL, stamp)
            progress.apply()
        }
        if (reminders.isNotEmpty()) ctx.config.addDisplayCalendar(target.toString())
        reminders.forEach { event ->
            ctx.cancelPendingIntent(event.id!!)
            ctx.scheduleNextEventReminder(event, false)
        }
        if (linked || reminders.isNotEmpty()) ctx.updateWidgets()
        reminders.isNotEmpty()
    }

    fun hideCopies(ctx: Context, events: ArrayList<Event>) {
        val phones = events.filter { it.source.startsWith("$CALDAV-") }.mapNotNull { it.id }.distinct()
        if (phones.isEmpty()) return
        val ids = events.mapNotNull { it.id }.toHashSet()
        val links = EventsDatabase.getInstance(ctx).voiceLinks()
        val hidden = phones.chunked(500).flatMap { links.forPhones(it) }
            .filter { it.cloudId in ids }.mapTo(hashSetOf()) { it.phoneId }
        events.removeAll { it.id in hidden }
    }
}
