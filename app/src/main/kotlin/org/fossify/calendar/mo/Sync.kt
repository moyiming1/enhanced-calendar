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
    val reasons = linkedSetOf<String>()
    val breakdown = mutableListOf<String>()
    var formatSkipped = 0
    val pendingItems = mutableListOf<SyncIssue>()
    fun format(title: String, reason: String, localId: Long? = null) {
        issue(title, reason)
        formatSkipped++
        remember(SyncIssue(title, reason, localId))
    }
    fun remember(item: SyncIssue) {
        if (pendingItems.size < SyncIssues.LIMIT) pendingItems.add(item)
    }
    var completedBooks = 0
    var retry = false
    fun issue(title: String, reason: String, conflict: Boolean = false) {
        if (conflict) conflicts++ else skipped++
        reasons.add(reason)
        notes.add(title.replace('\n', ' ').take(80).ifBlank { "未命名日程" } + " · " + reason)
    }
    override fun toString() = "接收${pulled}项，发送${pushed}项，冲突${conflicts}项，跳过${skipped}项"
}

internal class Sync(
    private val context: Context, private val db: EventsDatabase, private val id: Long,
    private val collection: String, private val remote: Remote,
    private val incremental: Boolean = db === EventsDatabase.getInstance(context)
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
        val rows = events.getAllEventsWithCalendarIds(listOf(id))
        val roots = rows.associateBy { it.id }
        val linked = known.mapTo(hashSetOf()) { it.eventId }
        val children = rows.filter { it.parentId != 0L && it.id !in linked }.groupBy { it.parentId }
        return candidates(rows, known).size + known.count { b ->
            b.etag.isBlank() || runCatching {
                val root = roots[b.eventId] ?: return@runCatching true
                Series(root, children[b.eventId].orEmpty()).hash() != b.fingerprint
            }.getOrDefault(true)
        }
    }

    private fun Binding.matches(resource: Resource?): Boolean {
        if (resource == null || resource.incomplete) return false
        if (!etag.startsWith("W/") && !resource.etag.startsWith("W/")) return etag == resource.etag
        // REPORT and PUT may pass through different proxies. Only a full
        // comparison can establish an unchanged body across weak validators.
        return resource.ics.sameCalendarBody(original)
    }

    private fun guard(known: List<Binding>, rows: List<Event>, server: Map<String, Resource>) {
        val present = rows.mapTo(hashSetOf()) { it.id }
        missingAtStart = known.filter { it.eventId !in present }.mapTo(hashSetOf()) { it.eventId }
        val deletes = known.filter { it.eventId in missingAtStart && server[it.href]?.incomplete == false &&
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

    private fun item(name: String, localId: Long? = null, block: () -> Unit) {
        try { block() }
        catch (e: HttpFailure) {
            if (e.code >= 500 || e.code in listOf(401, 408, 429)) throw e
            failure(name, e)
        }
        catch (_: StrongVersionUnavailable) { stats.issue(name, "服务器未提供强版本标记，暂缓上传或删除") }
        catch (e: Exception) {
            val reason = e.eventReason() ?: throw e
            val event = localId?.let { local(it)?.root }
            stats.format(event?.title ?: name, reason, event?.id)
        }
    }

    fun run(): Stats {
        checkCalendar()
        val index = if (incremental && remote is Dav) SyncIndex(db, id, remote) else null
        if (index?.clean() == true && !prefs.contains(SyncIssues.key(id)) && !prefs.contains("edit:$id") && !prefs.contains("batch:$id")) {
            index.accept()
            return stats
        }
        val known = bindings.all(id)
        val server = index?.list(known) ?: if (remote is Dav) remote.listCached(known) else remote.list()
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
                val rebased = try {
                    val old = Icalendar.eventZone(e)
                    fun move(ts: Long) = Icalendar.inZone(ts, old).toLocalDateTime().atZone(zone).toEpochSecond()
                    e.copy(startTS = move(e.startTS), endTS = move(e.endTS), timeZone = zone.id)
                } catch (_: java.time.DateTimeException) {
                    continue // The per-item comparison below will report the invalid date.
                }
                events.update(rebased)
                changed.add(e.id!!)
            }
        })
        guard(known, rows, server)
        val urls = known.mapTo(hashSetOf()) { it.href }
        val new = candidates(rows, known)
        val unchanged = unchangedBindings(known, rows, server)
        try {
            for ((href, res) in server) if (href !in urls) {
                item(title(res.ics)) { replace(null, href, res, null, false) }
            }
            for (binding in known) {
                if (binding.eventId in unchanged) continue
                checkCalendar()
                val resource = server[binding.href]
                item(title(binding.original), binding.eventId) {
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
            for (candidate in new) item(candidate.title, candidate.id) {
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
                    val event = events.getEventWithId(eventId) ?: continue
                    item(event.title, eventId) { context.scheduleNextEventReminder(event, false) }
                }
                if (changed.isNotEmpty()) context.updateWidgets()
            }
        }
        if (real && !stats.retry) SyncIssues.save(prefs, id, stats.pendingItems)
        if (stats.skipped == 0 && !stats.retry && !blocked) index?.accept()
        return stats
    }

    // Compare already loaded rows in bulk. Writes, removals and conflicts still
    // go through reconcile(), which re-reads the current series before acting.
    private fun unchangedBindings(known: List<Binding>, rows: List<Event>, server: Map<String, Resource>): Set<Long> {
        val roots = rows.associateBy { it.id }
        val linked = known.mapTo(hashSetOf()) { it.eventId }
        val children = rows.filter { it.parentId != 0L && it.id !in linked }.groupBy { it.parentId }
        val result = hashSetOf<Long>()
        for (b in known) {
            if (b.etag.isEmpty() || b.etag.startsWith("W/") || server[b.href]?.takeUnless { it.incomplete }?.etag != b.etag) continue
            val event = roots[b.eventId] ?: continue
            if (event.getIsAllDay() && event.timeZone != java.time.ZoneId.systemDefault().id) continue
            val series = Series(event, children[b.eventId].orEmpty())
            try {
                if (!series.preview && !needsRepair(event, b.original) && series.hash() == b.fingerprint) result.add(b.eventId)
            } catch (e: Exception) {
                // A malformed local recurrence must fall through to the isolated item handler.
                if (e.eventReason() == null) throw e
            }
        }
        return result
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
        if (res?.incomplete == true) {
            stats.format(title(b.original), "服务器未返回完整日程或版本信息")
            return
        }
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
            // Keep the original actionable until fixed, without reporting a new failure each time.
            stats.remember(SyncIssue(series.root.title, "不支持的重复规则，仅显示首项"))
            return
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
        val stored = try {
            remote.put(binding.href, body, binding.etag.ifEmpty { null })
        } catch (e: HttpFailure) {
            if (e.code != 400 && e.code != 422 && !e.calendarDataRejected) throw e
            stats.format(series.root.title, "服务器拒收该日程（HTTP ${e.code}），请检查时间和重复规则", series.root.id)
            return
        }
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
        val decoded: Series?
        val fingerprint: String?
        try {
            if (res?.incomplete == true) throw InvalidEvent("服务器未返回完整日程或版本信息")
            decoded = res?.let { Series.read(it.ics, id) }
            // Validate the whole series before touching a previous copy or creating a conflict.
            fingerprint = decoded?.hash()
        } catch (e: Exception) {
            stats.format(title(res?.ics.orEmpty()).ifBlank { title(b?.original.orEmpty()) },
                e.eventReason() ?: "日程内容无法解析")
            return
        }
        db.runInTransaction(Runnable {
            checkCalendar()
            val current = b?.let { local(it.eventId) }
            if (current?.hash() != expected) {
                stats.issue(current?.root?.title.orEmpty(), "同步期间发生编辑，将重新比对")
                stats.retry = true
                return@Runnable
            }
            if (conflict && expected != fingerprint) {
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
                bindings.store(Binding(href, key, id, res!!.etag, fingerprint!!, res.ics))
                if (decoded.preview) stats.format(event.title, "不支持的重复规则，仅显示首项")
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
        private const val BUTTON = "mo_sync_all_now"

        // Explicit sync bypasses the automatic cooldown.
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
        private val online = SyncPlan.online
        private const val MANUAL = "explicit_request"
        private const val CHECK_BOOK = "check_book"

        fun request(context: Context, changed: Boolean = false, manual: Boolean = false, calendarId: Long? = null,
                    foreground: Boolean = false) {
            val ctx = context.applicationContext
            if (!ctx.account.hasCloudAccounts || (!manual && SyncFrequency.minutes(ctx) == 0)) return
            if (changed && !manual) {
                SyncPlan.mark(ctx, calendarId)
                return
            }
            if (foreground) {
                val accounts = ctx.account.cloudAccounts()
                val round = SyncRound(ctx.account, accounts, SyncFrequency.minutes(ctx), Trigger.FOREGROUND)
                if (accounts.none { it.books.any(round::eligible) }) return
            }
            val work = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
                .setInputData(workDataOf(MANUAL to manual, SyncPlan.RESUME to foreground,
                    CHECK_BOOK to (if (manual) calendarId ?: -1L else -1L))).build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(NOW,
                if (manual) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, work)
        }

        internal fun schedule(context: Context, minutes: Int): Operation = SyncPlan.regular(context, minutes)

        fun enable(context: Context) {
            SyncPlan.verify(context)
            request(context, manual = true)
        }

        fun disable(context: Context) {
            SyncPlan.cancel(context)
            WorkManager.getInstance(context).apply { cancelUniqueWork(NOW); cancelUniqueWork(BUTTON) }
        }
    }

    override fun doWork(): Result = synchronized(lock) {
        val ctx = applicationContext
        val prefs = ctx.account
        val interval = SyncFrequency.minutes(ctx)
        val deadline = inputData.getLong(SyncPlan.RETRY_AT, 0L)
        val trigger = when {
            inputData.getBoolean(MANUAL, false) -> Trigger.MANUAL
            inputData.getBoolean(SyncPlan.EDIT, false) -> Trigger.EDIT
            inputData.getBoolean(SyncPlan.RESUME, false) -> Trigger.FOREGROUND
            deadline > 0 -> Trigger.RETRY
            SyncPlan.VERSION in tags -> Trigger.PERIODIC
            else -> Trigger.OTHER
        }
        if (!prefs.hasCloudAccounts || interval == 0 && trigger != Trigger.MANUAL)
            return@synchronized Result.success()

        val started = android.os.SystemClock.elapsedRealtime()
        fun finish(stats: Stats, waiting: Boolean): Result {
            val now = System.currentTimeMillis()
            val elapsed = android.os.SystemClock.elapsedRealtime() - started
            val entry = SyncRecord.cloud(now, elapsed, trigger, stats, waiting)
            val ok = entry.outcome == SyncOutcome.SUCCESS
            val message = entry.outcome.message
            SyncHistory.record(ctx, entry)
            val edit = prefs.edit().putLong("last", now).putLong("durationMs", elapsed)
                .putLong("attemptCount", prefs.getLong("attemptCount", 0) + 1)
                .putString("details", if (ok) "" else stats.notes.take(100).joinToString("\n"))
                .putString("status", message)
            if (ok) edit.putLong("lastSuccess", now)
            edit.apply()
            return Result.success(workDataOf("summary" to message, "ok" to ok,
                "pending" to (entry.outcome == SyncOutcome.PENDING)))
        }
        try {
            val target = inputData.getLong(CHECK_BOOK, -1L).takeIf { it > 0 && trigger == Trigger.MANUAL }
            val accounts = prefs.cloudAccounts().filter { account -> target == null || account.books.any { it.id == target } }
            if (target != null && accounts.isEmpty()) return@synchronized Result.success()
            check(accounts.isNotEmpty())
            val voice = Stats()
            if (target == null) try { VoiceUpload.scan(ctx, requestUpload = trigger == Trigger.RETRY, stats = voice, quick = trigger != Trigger.MANUAL) }
            catch (_: Exception) { voice.issue("小布", "系统日历暂不可用，请检查权限") }
            val round = SyncRound(prefs, accounts, interval, trigger)
            if (accounts.none { it.books.any(round::eligible) }) return@synchronized Result.success()
            prefs.edit().putString("status", "正在同步…").apply()
            val stats = ctx.syncCloudAccounts(accounts, EventsDatabase.getInstance(ctx), round = round, target = target)
            stats.skipped += voice.skipped
            stats.conflicts += voice.conflicts
            stats.notes.addAll(voice.notes)
            stats.reasons.addAll(voice.reasons)
            if (voice.conflicts > 0) stats.reasons.add("小布日程与本机修改冲突")
            finish(stats, SyncPlan.nextFailure(ctx, System.currentTimeMillis()) != null)
        } catch (e: Exception) {
            finish(Stats().apply { issue("CalDAV", errorText(e)) }, false)
        } finally {
            // WorkManager's default retry starts at 30 seconds. Only our
            // interval-based, per-calendar deadlines may reattempt a failure.
            SyncPlan.arm(ctx, deadline)
        }
    }
}

internal fun Context.syncCloudAccounts(
    accounts: List<CloudAccount>, db: EventsDatabase, remote: (CloudBook, Dav) -> Remote = { _, dav -> dav },
    round: SyncRound? = null, target: Long? = null
): Stats = syncAccounts(accounts) { login ->
    if (round != null && (!round.available(login) || login.books.none(round::eligible))) return@syncAccounts Stats()
    fun prepare(): Pair<String, List<CollectionRef>?> {
        val password = Vault.open(login.token)
        // A local save can immediately use the already selected endpoint.
        // Discover new calendars on regular and explicit refreshes.
        val discover = login.syncAll && round?.trigger != Trigger.EDIT
        return password to if (discover) Dav(login.user, password, server = login.server).discover() else null
    }
    val (password, discovered) = round?.login(login, ::prepare) ?: prepare()
    val owner = if (discovered != null && target == null) includeNewBooks(login, discovered) else login
    syncBooks(owner.books.filter { target == null || it.id == target }) { book ->
        if (round != null && (!round.available(owner) || !round.eligible(book))) return@syncBooks Stats()
        fun transfer(): Stats {
            if (discovered != null && discovered.none { it.url == book.url && it.writable })
                return Stats().apply { issue(book.name, "日历已不可用或变为只读，保留本机副本") }
            check(db.CalendarsDao().getCalendarWithId(book.id) != null)
            val client = Dav(owner.user, password, book.url, server = owner.server)
            return Sync(this, db, book.id, book.url, remote(book, client)).run()
        }
        val name = book.name.replace('\n', ' ').take(48).ifBlank { "日历" }
        val result = round?.run(owner, book, ::transfer) ?: transfer()
        if (result.skipped == 0 && result.conflicts == 0 && !result.retry) result.completedBooks++
        result.breakdown.add("$name · 下载${result.pulled}项，上传${result.pushed}项" +
            if (result.skipped + result.conflicts > 0) "，有未完成项" else "")
        result
    }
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
            total.formatSkipped += result.formatSkipped
            total.conflicts += result.conflicts
            total.retry = total.retry || result.retry
            total.completedBooks += result.completedBooks
            total.reasons.addAll(result.reasons)
            total.breakdown.addAll(result.breakdown)
            if (items.size > 1) total.notes.add(name + " · " + result)
            result.notes.forEach { total.notes.add(name + " · " + it) }
        } catch (e: Exception) {
            total.issue(name, errorText(e))
            if (item is CloudBook) total.breakdown.add(name.replace('\n', ' ').take(48) + " · 失败")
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
