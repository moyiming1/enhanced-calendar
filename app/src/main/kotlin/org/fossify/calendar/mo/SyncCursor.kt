package org.fossify.calendar.mo

import androidx.room.*
import androidx.sqlite.db.SupportSQLiteDatabase
import org.fossify.calendar.databases.EventsDatabase
import org.w3c.dom.Element
import java.time.ZoneId
import java.util.concurrent.TimeUnit

@Entity(tableName = "mo_sync_cursor")
data class SyncCursor(
    @PrimaryKey val calendarId: Long, val identity: String, val revision: Long = 0,
    val verified: Long = -1, val token: String = "", val lastFull: Long = 0, val zone: String = ""
)

@Dao
interface CursorDao {
    @Query("SELECT * FROM mo_sync_cursor WHERE calendarId=:id")
    fun read(id: Long): SyncCursor?
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun reset(row: SyncCursor)
    @Query("UPDATE mo_sync_cursor SET token=:token, verified=:seen, lastFull=:full, zone=:zone WHERE calendarId=:id AND identity=:identity")
    fun accept(id: Long, identity: String, token: String, seen: Long, full: Long, zone: String)
    @Query("DELETE FROM mo_sync_cursor WHERE calendarId=:id")
    fun forget(id: Long)
}

// Changes to the master, a recurrence exception, or either side of a calendar
// move invalidate the fast path in the same SQLite transaction as the edit.
internal fun trackCalendarChanges(db: SupportSQLiteDatabase) {
    for ((table, column) in listOf("events" to "event_type", "mo_bindings" to "calendarId")) {
        for ((action, affected) in listOf("INSERT" to "NEW.$column", "DELETE" to "OLD.$column",
                "UPDATE" to "OLD.$column, NEW.$column")) {
            db.execSQL("""CREATE TRIGGER IF NOT EXISTS mo_track_${table}_$action AFTER $action ON $table
                BEGIN UPDATE mo_sync_cursor SET revision=revision+1 WHERE calendarId IN ($affected); END""")
        }
    }
    // Room's INSERT OR REPLACE can remove the old row without firing
    // DELETE triggers. Capture its old calendar before an event moves.
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS mo_before_event_move BEFORE INSERT ON events
        WHEN NEW.id > 0
        BEGIN UPDATE mo_sync_cursor SET revision=revision+1
        WHERE calendarId=(SELECT event_type FROM events WHERE id=NEW.id)
          AND calendarId<>NEW.event_type; END""")
    db.execSQL("""CREATE TRIGGER IF NOT EXISTS mo_forget_cursor AFTER DELETE ON event_types
        BEGIN DELETE FROM mo_sync_cursor WHERE calendarId=OLD.id; END""")
}

internal data class Delta(val token: String, val touched: Set<String>, val removed: Set<String>)

private const val DAV = "DAV:"
private fun xmlText(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
private fun Element.direct(name: String) = tags(name).filter { it.namespaceURI == DAV && it.parentNode === this }
private fun Element.token() = direct("sync-token").singleOrNull()?.textContent?.trim()
    ?.takeIf { it.isNotEmpty() && it.length <= 4096 }

// Read a baseline BEFORE listing the collection. An edit concurrent with the
// listing will also be delivered by the next incremental REPORT.
internal fun Dav.baseline(): String = try {
    val body = """<d:propfind xmlns:d="DAV:"><d:prop><d:sync-token/></d:prop></d:propfind>"""
    val root = davRoot(call(collection, "PROPFIND", body, 0).ics)
    root.direct("response").singleOrNull()?.direct("propstat")?.firstOrNull {
        it.direct("status").singleOrNull()?.textContent?.contains(" 200 ") == true
    }?.direct("prop")?.singleOrNull()?.token().orEmpty()
} catch (e: HttpFailure) {
    if (e.code in listOf(400, 403, 405, 501)) "" else throw e
} catch (_: IllegalArgumentException) { "" }
  catch (_: org.xml.sax.SAXException) { "" }

internal fun Dav.changes(previous: String): Delta? {
    require(previous.isNotEmpty())
    val query = """<d:sync-collection xmlns:d="DAV:"><d:sync-token>${xmlText(previous)}</d:sync-token>
        <d:sync-level>1</d:sync-level><d:prop><d:getetag/></d:prop></d:sync-collection>"""
    val root = try {
        davRoot(call(collection, "REPORT", query, 0).ics)
    } catch (e: HttpFailure) {
        if (e.code in listOf(400, 403, 405, 409, 410, 501, 507)) return null else throw e
    } catch (_: IllegalArgumentException) { return null }
      catch (_: org.xml.sax.SAXException) { return null }
    val next = root.token() ?: return null
    val touched = linkedSetOf<String>()
    val removed = linkedSetOf<String>()
    if (root.tags("error").isNotEmpty() || root.tags("response").size != root.direct("response").size) return null
    for (entry in root.direct("response")) {
        val path = entry.direct("href").singleOrNull()?.textContent?.trim() ?: return null
        val href = runCatching { member(path) }.getOrNull() ?: return null
        if (href in touched || href in removed) return null
        val status = entry.direct("status").singleOrNull()?.textContent
        if (status?.contains(" 404 ") == true) {
            removed.add(href)
        } else {
            if (status != null) return null
            val tag = entry.direct("propstat").firstOrNull {
                it.direct("status").singleOrNull()?.textContent?.contains(" 200 ") == true
            }?.direct("prop")?.singleOrNull()?.direct("getetag")?.singleOrNull()?.textContent?.trim()
            if (tag.isNullOrBlank() || tag.startsWith("W/")) return null
            touched.add(href)
        }
    }
    return Delta(next, touched, removed)
}

internal class SyncIndex(private val db: EventsDatabase, private val id: Long, private val dav: Dav) {
    private val zone = ZoneId.systemDefault().id
    private val dao = db.cursors()
    private val now = System.currentTimeMillis()
    private val row = dao.read(id)?.takeIf { it.identity == dav.collection }
        ?: SyncCursor(id, dav.collection).also(dao::reset)
    private val due = now - row.lastFull !in 0L until TimeUnit.DAYS.toMillis(1)
    private val delta = if (!due && row.token.isNotEmpty()) dav.changes(row.token) else null
    private val baseline = due || row.token.isNotEmpty() && delta == null
    private val next = delta?.token ?: if (baseline) dav.baseline() else ""
    private var canAdvance = true

    fun clean() = delta != null && delta.touched.isEmpty() && delta.removed.isEmpty() &&
        row.zone == zone && row.revision == row.verified

    fun list(known: List<Binding>): Map<String, Resource> {
        if (delta == null) return dav.listCached(known)
        if (known.any { it.etag.isBlank() || it.etag.startsWith("W/") }) return dav.listCached(known)
        val current = known.filter { it.href !in delta.removed && it.href !in delta.touched }
            .associateTo(linkedMapOf()) { it.href to Resource(it.etag, it.original) }
        val result = dav.fetchBodies(current, delta.touched.toList())
        if (delta.touched.any { result[it]?.ics?.contains("BEGIN:VEVENT", true) != true }) {
            // A mixed VEVENT/VTODO collection may contain resources that
            // calendar-query intentionally excludes. Do not loop on that token.
            canAdvance = false
            dao.accept(id, row.identity, "", -1L, now, zone)
            return dav.listCached(known)
        }
        return result
    }

    fun accept() {
        // A concurrent edit (including our own applied downloads) leaves revision
        // ahead of verified. Never mark a newer snapshot clean by accident.
        if (canAdvance && (next != row.token || baseline || row.revision != row.verified || row.zone != zone))
            dao.accept(id, row.identity, next, row.revision, if (baseline) now else row.lastFull, zone)
    }
}
