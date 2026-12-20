package org.fossify.calendar.mo

import android.content.Context
import androidx.room.*
import androidx.work.*
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.models.Event
import org.fossify.calendar.helpers.MANAGED_HOLIDAY_PREFIX
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

@Entity(tableName = "mo_bindings", primaryKeys = ["calendarId", "href"])
data class Binding(
    val href: String,
    val eventId: Long,
    val calendarId: Long,
    val etag: String,
    val fingerprint: String,
    val original: String
)

@Dao
interface BindingsDao {
    @Query("SELECT * FROM mo_bindings WHERE calendarId = :calendar")
    fun all(calendar: Long): List<Binding>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun store(binding: Binding)
    @Delete fun remove(binding: Binding)
}

internal data class Stats(var pulled: Int = 0, var pushed: Int = 0, var conflicts: Int = 0, var skipped: Int = 0) {
    val notes = linkedSetOf<String>()
    var retry = false
    fun issue(title: String, reason: String, conflict: Boolean = false) {
        if (conflict) conflicts++ else skipped++
        notes.add(title.replace('\n', ' ').take(80).ifBlank { "未命名日程" } + " · " + reason)
    }
    override fun toString() = "接收${pulled}项，发送${pushed}项，冲突${conflicts}项，跳过${skipped}项"
}

internal class Sync(
    private val context: Context, private val db: EventsDatabase, private val id: Long,
    private val collection: String, private val remote: Remote
) {
    private val events = db.EventsDao()
    private val bindings = db.bindings()
    private val stats = Stats()
    private val changed = mutableSetOf<Long>()
    private val real by lazy { db === EventsDatabase.getInstance(context) }
    private val prefs get() = context.account
    private var blocked = false
    private var restore = false
    private var missingAtStart = emptySet<Long>()

    private fun checkCalendar() = check(db.CalendarsDao().getCalendarWithId(id) != null)
    private fun local(key: Long): Series? = events.getEventWithId(key)?.takeIf { it.calendarId == id }
        ?.let { Series(it, events.seriesChildren(key, id)) }
    private fun title(body: String) = body.lineSequence().firstOrNull { it.startsWith("SUMMARY", true) }
        ?.let(Icalendar::valueOf).orEmpty()
    private fun candidates(rows: List<Event>, known: List<Binding>): List<Event> {
        val linked = known.mapTo(hashSetOf()) { it.eventId }
        return rows.filter {
            it.id !in linked && it.parentId == 0L && !it.importId.startsWith("mo-preview-") &&
                !it.importId.startsWith(MANAGED_HOLIDAY_PREFIX)
        }
    }

    fun pending(): Int {
        val known = bindings.all(id)
        return candidates(events.getAllEventsWithCalendarIds(listOf(id)), known).size +
            known.count { b -> b.etag.isBlank() || runCatching { local(b.eventId)?.hash() != b.fingerprint }.getOrDefault(true) }
    }

    private fun Binding.matches(resource: Resource?): Boolean {
        if (resource == null) return false
        if (!etag.startsWith("W/") && !resource.etag.startsWith("W/")) return etag == resource.etag
        // REPORT and PUT may pass through different proxies. Only a full
        // comparison can establish an unchanged body across weak validators.
        return resource.ics.sameCalendarBody(original)
    }

    private fun guard(known: List<Binding>, rows: List<Event>, server: Map<String, Resource>) {
        val present = rows.mapTo(hashSetOf()) { it.id }
        missingAtStart = known.filter { it.eventId !in present }.mapTo(hashSetOf()) { it.eventId }
        val deletes = known.filter { it.eventId in missingAtStart && server[it.href] != null &&
            (it.etag.isEmpty() || it.matches(server[it.href])) }
        val mass = deletes.size >= 20 || (deletes.size >= 3 && deletes.size * 100 >= known.size * 30)
        if (!real) { blocked = mass; return }
        // A pending confirmation from v7 still protects a shrinking deletion set after upgrade.
        if (prefs.contains("batch") && prefs.getLong("id", -1) == id) {
            prefs.edit().putString("batch:$id", prefs.getString("batch", null))
                .remove("batch").remove("batchCount").remove("approved").remove("restore").apply()
        }
        if (!mass && (deletes.isEmpty() || !prefs.contains("batch:$id"))) {
            prefs.edit().remove("batch:$id").remove("batchCount:$id").remove("approved:$id").remove("restore:$id").apply()
            return
        }
        val key = UUID.nameUUIDFromBytes(deletes.sortedBy { it.href }.joinToString { it.href + it.etag }.toByteArray()).toString()
        restore = prefs.getString("restore:$id", null) == key
        blocked = !restore && prefs.getString("approved:$id", null) != key
        prefs.edit().putString("batch:$id", key).putInt("batchCount:$id", deletes.size).remove("approved:$id").remove("restore:$id").apply()
    }

    private fun failure(name: String, e: HttpFailure) {
        stats.issue(name, if (e.code == 412) "版本已变化，下次重新比对" else "HTTP ${e.code}，未同步")
        if (e.code >= 500 || e.code in listOf(408, 412, 429)) stats.retry = true
    }

    private fun item(name: String, block: () -> Unit) {
        try { block() }
        catch (e: HttpFailure) { failure(name, e) }
        catch (_: StrongVersionUnavailable) { stats.issue(name, "服务器未提供强版本标记，暂缓上传或删除") }
        catch (e: IllegalArgumentException) { stats.issue(name, "无法表示该日程，已保留原件") }
        catch (e: java.time.DateTimeException) { stats.issue(name, "日期或时区不受支持") }
    }

    fun run(): Stats {
        checkCalendar()
        val known = bindings.all(id)
        val server = if (remote is Dav) remote.listCached(known) else remote.list()
        checkCalendar()
        val rows = events.getAllEventsWithCalendarIds(listOf(id))
        // A date-only event is a local date, not a fixed instant. Re-anchor the display
        // timestamps when travelling, without changing the canonical calendar dates.
        val zone = java.time.ZoneId.systemDefault()
        val toRebase = rows.filter { it.getIsAllDay() && it.timeZone != zone.id }
        if (toRebase.isNotEmpty()) db.runInTransaction(Runnable {
            for (snapshot in toRebase) {
                val e = events.getEventWithId(snapshot.id!!) ?: continue
                if (!e.getIsAllDay() || e.calendarId != id || e.timeZone == zone.id) continue
                val old = Icalendar.eventZone(e)
                fun move(ts: Long) = Icalendar.inZone(ts, old).toLocalDateTime().atZone(zone).toEpochSecond()
                events.update(e.copy(startTS = move(e.startTS), endTS = move(e.endTS), timeZone = zone.id))
                changed.add(e.id!!)
            }
        })
        guard(known, rows, server)
        val urls = known.mapTo(hashSetOf()) { it.href }
        val new = candidates(rows, known)
        try {
            for ((href, res) in server) if (href !in urls) {
                item(title(res.ics)) { replace(null, href, res, null, false) }
            }
            for (binding in known) {
                checkCalendar()
                val resource = server[binding.href]
                item(title(binding.original)) {
                    try { reconcile(binding, resource) }
                    catch (e: HttpFailure) {
                        if (e.code != 412) throw e
                        // One fresh comparison only. Never retry a stale PUT without If-Match.
                        val latest = remote.list()[binding.href]
                        if (latest == resource) throw e
                        reconcile(binding, latest)
                    }
                }
            }
            for (candidate in new) item(candidate.title) {
                checkCalendar()
                val series = local(candidate.id!!) ?: return@item
                val event = series.root
                if (event.importId.startsWith(MANAGED_HOLIDAY_PREFIX)) return@item
                if (event.importId.startsWith("mo-voice-") && adoptExistingVoiceEvent(event)) return@item
                val key = if (event.importId.startsWith("mo-voice-") &&
                    runCatching { UUID.fromString(event.importId.removePrefix("mo-voice-")) }.isSuccess)
                    event.importId else UUID.randomUUID().toString()
                val pending = Binding(collection + key + ".ics", event.id!!, id, "", series.hash(), series.write(key))
                bindings.store(pending)
                upload(pending, series)
            }
            if (real && !blocked) prefs.edit().remove("batch:$id").remove("batchCount:$id").apply()
        } finally {
            if (real) {
                for (eventId in changed) {
                    context.cancelPendingIntent(eventId)
                    context.cancelNotification(eventId)
                    events.getEventWithId(eventId)?.let { context.scheduleNextEventReminder(it, false) }
                }
                if (changed.isNotEmpty()) context.updateWidgets()
            }
        }
        return stats
    }

    // An event can arrive from another device while the local assistant was offline.
    // Bind to that copy before allocating a second server resource.
    private fun adoptExistingVoiceEvent(candidate: Event): Boolean {
        val links = db.voiceLinks()
        val link = links.links(id).firstOrNull { it.cloudId == candidate.id } ?: return false
        val existing = bindings.all(id).asSequence().filter { it.etag.isNotEmpty() }
            .mapNotNull { local(it.eventId)?.root }.firstOrNull { other ->
                other.id != candidate.id && VoiceUpload.same(other, candidate)
            } ?: return false
        var merged = false
        db.runInTransaction(Runnable {
            val current = local(candidate.id!!)?.root ?: return@Runnable
            val saved = local(existing.id!!)?.root ?: return@Runnable
            if (!VoiceUpload.same(current, saved)) return@Runnable
            links.store(link.copy(cloudId = saved.id!!, cloudHash = Icalendar.fingerprint(saved), owned = false))
            events.deleteEvents(listOf(current.id!!))
            changed.add(current.id!!)
            merged = true
        })
        return merged
    }

    private fun reconcile(b: Binding, res: Resource?) {
        val series = local(b.eventId)
        val hash = series?.hash()
        if (b.etag.isEmpty()) {
            if (res == null) {
                if (series == null) bindings.remove(b) else upload(b, series)
            } else if (res.ics.replace("\r", "").trimEnd() == b.original.replace("\r", "").trimEnd()) {
                val confirmed = b.copy(etag = res.etag, original = res.ics)
                bindings.store(confirmed)
                reconcile(confirmed, res)
            } else replace(b, b.href, res, hash, series != null)
            return
        }
        if (res == null) {
            if (!remote.gone(b.href)) stats.issue(title(b.original), "服务器清单不完整，暂不删除")
            else replace(b, b.href, null, hash, series != null && hash != b.fingerprint)
            return
        }
        if (b.etag != res.etag && b.matches(res)) {
            val current = b.copy(etag = res.etag, original = res.ics)
            bindings.store(current)
            reconcile(current, res)
        } else if (!b.matches(res)) {
            replace(b, b.href, res, hash, hash != b.fingerprint)
        } else if (series == null) {
            if (b.eventId !in missingAtStart) {
                stats.issue(title(b.original), "同步期间删除，下次再核对")
                stats.retry = true
            } else if (restore) replace(b, b.href, res, null, false)
            else if (blocked) stats.issue(title(b.original), "批量删除待确认")
            else if (runCatching { Series.read(b.original, id).preview }.getOrDefault(true))
                replace(b, b.href, res, null, false)
            else {
                checkCalendar()
                if (local(b.eventId) == null) {
                    remote.delete(b.href, b.etag)
                    bindings.remove(b)
                    stats.pushed++
                }
            }
        } else if (series.preview) {
            return // The initial download already reported the limitation.
        } else if (hash != b.fingerprint) {
            upload(b, series)
        } else if (needsRepair(series.root, b.original)) {
            replace(b, b.href, res, hash, false)
        }
    }

    private fun needsRepair(event: Event, original: String): Boolean {
        // Re-read formerly lost zero-minute reminders and imported TZIDs on upgrade.
        val oldZero = original.contains("TRIGGER:PT0M") && event.getReminders().none { it.minutes == 0 }
        val oldZone = event.timeZone.isNotBlank() && original.contains("DTSTART;TZID=") && !original.contains("DTSTART;TZID=" + event.timeZone + ":")
        if (!oldZero && !oldZone) return false
        val decoded = runCatching { Series.read(original, id).root }.getOrNull() ?: return false
        return (oldZone && decoded.timeZone != event.timeZone) || (oldZero && decoded.getReminders() != event.getReminders())
    }

    private fun upload(binding: Binding, series: Series) {
        val fingerprint = series.hash()
        val body = if (binding.etag.isEmpty() && binding.fingerprint == fingerprint) binding.original
            else series.write("", binding.original)
        if (binding.etag.isEmpty() && body != binding.original)
            bindings.store(binding.copy(fingerprint = fingerprint, original = body))
        val stored = remote.put(binding.href, body, binding.etag.ifEmpty { null })
        bindings.store(binding.copy(etag = stored.etag, fingerprint = fingerprint, original = stored.ics))
        stats.pushed++
    }

    private fun saveConflict(series: Series) {
        val name = "同步冲突（本机）"
        val dao = db.CalendarsDao()
        val calendar = dao.getCalendars().firstOrNull { it.id != id && it.title == name && it.caldavCalendarId == 0 }?.id
            ?: dao.insertOrUpdate(org.fossify.calendar.models.CalendarEntity(null, name, 0xffdf8518.toInt()))
        val original = series.root
        val parent = events.insertOrUpdate(original.copy(id = null, parentId = 0L, calendarId = calendar,
            title = original.title + "（冲突副本）", importId = "mo-conflict-" + UUID.randomUUID()))
        series.children.forEach {
            events.insertOrUpdate(it.copy(id = null, parentId = parent, calendarId = calendar, importId = it.importId + UUID.randomUUID()))
        }
        if (real) context.config.addDisplayCalendar(calendar.toString())
    }

    private fun replace(b: Binding?, href: String, res: Resource?, expected: String?, conflict: Boolean) {
        val decoded = res?.let {
            try { Series.read(it.ics, id) }
            catch (_: Exception) { stats.issue(title(it.ics), "格式不受支持，未覆盖原件"); return }
        }
        db.runInTransaction(Runnable {
            checkCalendar()
            val current = b?.let { local(it.eventId) }
            if (current?.hash() != expected) {
                stats.issue(current?.root?.title.orEmpty(), "同步期间发生编辑，将重新比对")
                stats.retry = true
                return@Runnable
            }
            if (conflict && current?.hash() != decoded?.hash()) {
                if (current != null) saveConflict(current)
                stats.issue(current?.root?.title ?: decoded?.root?.title.orEmpty(),
                    if (current == null) "已恢复服务器新版本" else "手机版本已保存至同步冲突（本机）", true)
            }
            val old = current?.children.orEmpty().mapNotNull { it.id }
            if (old.isNotEmpty()) {
                events.deleteEvents(old)
                changed.addAll(old)
            }
            if (decoded != null) {
                val event = decoded.root
                event.id = current?.root?.id
                if (current != null && !decoded.preview && !current.preview) event.importId = current.root.importId
                val key = events.insertOrUpdate(event)
                decoded.children.forEach { child ->
                    child.parentId = key
                    changed.add(events.insertOrUpdate(child))
                }
                bindings.store(Binding(href, key, id, res.etag, decoded.hash(), res.ics))
                if (decoded.preview) stats.issue(event.title, "不支持的重复规则，仅显示首项")
                changed.add(key)
            } else if (b != null) {
                if (current != null) {
                    events.deleteEvents(listOf(b.eventId))
                    changed.add(b.eventId)
                }
                bindings.remove(b)
            }
            stats.pulled++
        })
    }
}
internal val Context.account get() = getSharedPreferences("mo_account", Context.MODE_PRIVATE)

class SyncWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    companion object {
        private const val NOW = "mo_sync"
        private const val PERIODIC = "mo_periodic"
        private const val BUTTON = "mo_sync_all_now"

        // Keep a manual tap independent of automatic work waiting in retry backoff.
        // The same database lock still serializes writes across the two queues.
        @Synchronized
        internal fun syncNow(context: Context): UUID {
            val manager = WorkManager.getInstance(context)
            val existing = manager.getWorkInfosForUniqueWork(BUTTON).get(8, TimeUnit.SECONDS)
                .firstOrNull { !it.state.isFinished }
            if (existing != null && (existing.state == WorkInfo.State.RUNNING || existing.runAttemptCount == 0))
                return existing.id
            val work = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
                .setInputData(workDataOf(MANUAL to true)).build()
            manager.enqueueUniqueWork(BUTTON, ExistingWorkPolicy.REPLACE, work).result.get(8, TimeUnit.SECONDS)
            return work.id
        }

        internal val lock = Any()
        private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        private const val MANUAL = "explicit_request"

        fun request(context: Context, changed: Boolean = false, manual: Boolean = false, immediate: Boolean = false) {
            if (!context.account.hasCloudAccounts || (!manual && SyncFrequency.minutes(context) == 0)) return
            val work = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
                .setInputData(workDataOf(MANUAL to manual))
                .setInitialDelay(if (changed && !immediate) 2L else 0L, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork(NOW,
                if (changed || manual) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, work)
        }

        internal fun schedule(context: Context, minutes: Int): Operation {
            require(minutes in SyncFrequency.intervals)
            val manager = WorkManager.getInstance(context)
            if (minutes == 0) return manager.cancelUniqueWork(PERIODIC)
            val periodic = PeriodicWorkRequestBuilder<SyncWorker>(minutes.toLong(), TimeUnit.MINUTES)
                .setInitialDelay(minutes.toLong(), TimeUnit.MINUTES)
                .setConstraints(online).build()
            return manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, periodic)
        }

        fun enable(context: Context) {
            schedule(context, SyncFrequency.minutes(context))
            // The first download also runs when a user connects in manual mode.
            request(context, manual = true)
        }

        fun disable(context: Context) {
            WorkManager.getInstance(context).apply { cancelUniqueWork(NOW); cancelUniqueWork(PERIODIC); cancelUniqueWork(BUTTON) }
        }
    }

    override fun doWork(): Result = synchronized(lock) {
        val ctx = applicationContext
        if (SyncFrequency.minutes(ctx) == 0 && !inputData.getBoolean(MANUAL, false)) {
            return@synchronized Result.success()
        }
        val prefs = ctx.account
        if (!prefs.hasCloudAccounts) return@synchronized Result.success()
        val db = EventsDatabase.getInstance(ctx)
        prefs.edit().putString("status", "正在同步…").apply()
        try {
            val accounts = prefs.cloudAccounts()
            check(accounts.isNotEmpty())
            val voice = Stats()
            try { VoiceUpload.scan(ctx, requestUpload = false, stats = voice) }
            catch (_: Exception) { voice.issue("小布", "系统日历暂不可用，请检查权限") }
            val stats = ctx.syncCloudAccounts(accounts, db)
            stats.skipped += voice.skipped
            stats.conflicts += voice.conflicts
            stats.notes.addAll(voice.notes)
            val retry = stats.retry && runAttemptCount < 5
            prefs.edit().putLong("last", System.currentTimeMillis())
                .putString("details", stats.notes.take(100).joinToString("\n"))
                .putString("status", stats.toString() + if (retry) "，稍后重试" else "").apply()
            val message = syncSummary(prefs.cloudBooks().size, stats)
            if (retry) Result.retry() else Result.success(workDataOf("summary" to message,
                "ok" to (stats.skipped == 0 && stats.conflicts == 0)))
        } catch (e: Exception) {
            val retry = runAttemptCount < 5 && e is IOException && (e !is HttpFailure || e.code >= 500 || e.code == 429)
            prefs.edit().putString("status", errorText(e) + if (retry) "，稍后重试" else "").apply()
            if (retry) Result.retry() else Result.success(workDataOf("summary" to errorText(e), "ok" to false))
        }
    }
}

internal fun Context.syncCloudAccounts(
    accounts: List<CloudAccount>, db: EventsDatabase, remote: (CloudBook, Dav) -> Remote = { _, dav -> dav }
): Stats = syncAccounts(accounts) { login ->
    val password = Vault.open(login.token)
    val discovered = if (login.syncAll) Dav(login.user, password, server = login.server).discover() else null
    val owner = if (discovered != null) includeNewBooks(login, discovered) else login
    syncBooks(owner.books) { book ->
        if (discovered != null && discovered.none { it.url == book.url && it.writable }) {
            return@syncBooks Stats().apply { issue(book.name, "日历已不可用或变为只读，保留本机副本") }
        }
        check(db.CalendarsDao().getCalendarWithId(book.id) != null)
        val client = Dav(owner.user, password, book.url, server = owner.server)
        Sync(this, db, book.id, book.url, remote(book, client)).run()
    }
}

internal fun syncSummary(count: Int, stats: Stats): String = when {
    stats.skipped > 0 || stats.conflicts > 0 -> stats.toString() + "。请在设置中查看详情"
    stats.pulled + stats.pushed == 0 -> if (count == 1) "云日历已是最新" else "${count}个云日历均已是最新"
    else -> "已同步${count}个日历，下载${stats.pulled}项，上传${stats.pushed}项"
}

internal fun syncBooks(books: List<CloudBook>, sync: (CloudBook) -> Stats) =
    syncEach(books, { it.name }, sync)

// Authentication, discovery and transfer failures are scoped to their owning login.
internal fun syncAccounts(accounts: List<CloudAccount>, sync: (CloudAccount) -> Stats) =
    syncEach(accounts, { it.label }, sync)

private fun <T> syncEach(items: List<T>, label: (T) -> String, sync: (T) -> Stats): Stats {
    val total = Stats()
    for (item in items) {
        val name = label(item)
        try {
            val result = sync(item)
            total.pushed += result.pushed
            total.pulled += result.pulled
            total.skipped += result.skipped
            total.conflicts += result.conflicts
            total.retry = total.retry || result.retry
            if (items.size > 1) total.notes.add(name + " · " + result)
            result.notes.forEach { total.notes.add(name + " · " + it) }
        } catch (e: Exception) {
            total.issue(name, errorText(e))
            if (e is IOException && (e !is HttpFailure || e.code >= 500 || e.code in listOf(408, 429))) total.retry = true
        }
    }
    return total
}

internal fun errorText(e: Exception) = when (e) {
    is HttpFailure -> when (e.code) {
        401 -> "登录失败，请检查用户名和密码"
        403 -> "当前账号没有所需权限"
        412 -> "服务器版本已变化，已停止覆盖"
        else -> "服务器返回HTTP " + e.code
    }
    is IOException -> "网络连接或证书检查失败"
    else -> "无法处理日历数据，请检查账号或重新连接"
}
