package org.fossify.calendar.mo

import android.content.Context
import android.content.SharedPreferences
import androidx.work.*
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** JobScheduler submission and inspection run off the UI thread. */
internal object SyncPlan {
    const val PERIODIC = "mo_periodic"
    const val VERSION = "mo_regular_17"
    const val CHANGES = "mo_local_changes"
    const val RETRY_AT = "retry_deadline"
    const val RESUME = "on_resume"
    const val EDIT = "local_edit"
    private const val RETRIES = "mo_failed_books"
    private val queue = Executors.newSingleThreadExecutor()
    val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
    private val marks = Any()

    fun period(minutes: Int) = TimeUnit.MINUTES.toMillis(minutes.toLong())
    fun due(failed: Long, minutes: Int, now: Long): Long {
        if (minutes == 0 || failed <= 0) return 0
        return minOf(failed, now) + period(minutes)
    }

    // Preserve an ordinary enqueue time. Replace inherited, missing or
    // implausibly distant jobs; updating them can retain the bad time base.
    fun invalid(work: WorkInfo?, minutes: Int, now: Long): Boolean {
        if (work == null) return minutes != 0
        if (minutes == 0) return true
        if (work.state == WorkInfo.State.RUNNING) return false
        return VERSION !in work.tags || work.periodicityInfo?.repeatIntervalMillis != period(minutes) ||
            work.nextScheduleTimeMillis > now + period(minutes) + 30_000
    }

    fun regular(ctx: Context, minutes: Int): Operation {
        require(minutes in SyncFrequency.intervals)
        val manager = WorkManager.getInstance(ctx)
        if (minutes == 0) {
            manager.cancelUniqueWork(CHANGES)
            manager.cancelAllWorkByTag(RETRIES)
            return manager.cancelUniqueWork(PERIODIC)
        }
        val job = PeriodicWorkRequestBuilder<SyncWorker>(minutes.toLong(), TimeUnit.MINUTES)
            .setInitialDelay(minutes.toLong(), TimeUnit.MINUTES).setConstraints(online).addTag(VERSION).build()
        return manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, job)
    }

    fun current(ctx: Context): WorkInfo? = WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(PERIODIC)
        .get(10, TimeUnit.SECONDS).firstOrNull { !it.state.isFinished }

    // WorkManager can retain an apparently correct spec while the Android
    // job has a much longer minimum latency. Inspect only this exact work ID.
    internal fun excessiveLatency(ctx: Context, work: WorkInfo?, minutes: Int): Boolean {
        if (minutes == 0 || work == null || work.state != WorkInfo.State.ENQUEUED) return false
        return runCatching {
            val scheduler = ctx.getSystemService(android.app.job.JobScheduler::class.java)
            val jobs = if (android.os.Build.VERSION.SDK_INT >= 34) scheduler.pendingJobsInAllNamespaces.values.flatten()
                else scheduler.allPendingJobs
            jobs.any { job ->
                job.service.packageName == ctx.packageName &&
                    job.extras.getString("EXTRA_WORK_SPEC_ID") == work.id.toString() &&
                    job.minLatencyMillis > period(minutes) + 30_000
            }
        }.getOrDefault(false)
    }

    fun verify(context: Context, resetClock: Boolean = false) {
        val ctx = context.applicationContext
        if (!ctx.account.hasCloudAccounts) return
        queue.execute {
            try {
                val prefs = ctx.account
                if (!prefs.hasCloudAccounts) return@execute
                val minutes = SyncFrequency.minutes(ctx)
                val work = current(ctx)
                val now = System.currentTimeMillis()
                if (minutes != SyncFrequency.minutes(ctx) || !prefs.hasCloudAccounts) return@execute
                if (invalid(work, minutes, now) || excessiveLatency(ctx, work, minutes) || resetClock && minutes != 0 && work?.state != WorkInfo.State.RUNNING) {
                    regular(ctx, minutes).result.get(10, TimeUnit.SECONDS)
                    prefs.edit().putLong("scheduleRepair", now).apply()
                }
                if (minutes != 0) {
                    val ids = prefs.cloudBooks().map { it.id }
                    for (id in ids) if (prefs.getLong("failed:$id", 0) > now)
                        prefs.edit().putLong("failed:$id", now).apply()
                    arm(ctx)
                    if (ids.any { prefs.contains("edit:$it") && !prefs.contains("failed:$it") }) submitEdits(ctx)
                }
            } catch (e: Exception) {
                android.util.Log.w("SyncPlan", "Schedule check: " + e.javaClass.simpleName)
            }
        }
    }

    fun mark(context: Context, calendarId: Long?, enqueue: Boolean = true) {
        val ctx = context.applicationContext
        val prefs = ctx.account
        val ids = prefs.cloudBooks().filter { calendarId == null || it.id == calendarId }.map { it.id }
        if (ids.isEmpty()) return
        synchronized(marks) {
            val edit = prefs.edit()
            val generation = UUID.randomUUID().toString()
            ids.forEach { edit.putString("edit:$it", generation) }
            edit.apply()
        }
        if (!enqueue) return
        if (ids.any { !prefs.contains("failed:$it") }) queue.execute {
            try { submitEdits(ctx) } catch (e: Exception) {
                android.util.Log.w("SyncPlan", "Upload scheduling: " + e.javaClass.simpleName)
            }
        } else arm(ctx)
    }

    fun acknowledge(prefs: SharedPreferences, id: Long, generation: String?) = synchronized(marks) {
        if (generation != null && generation == prefs.getString("edit:$id", null)) prefs.edit().remove("edit:$id").apply()
    }

    private fun submitEdits(ctx: Context) {
        val manager = WorkManager.getInstance(ctx)
        val prefs = ctx.account
        if (SyncFrequency.minutes(ctx) == 0 || !prefs.hasCloudAccounts) return
        if (prefs.cloudBooks().none { prefs.contains("edit:${it.id}") && !prefs.contains("failed:${it.id}") }) return
        // At most one queued successor. A change arriving during a running
        // upload must not disappear when that upload finishes.
        val active = manager.getWorkInfosForUniqueWork(CHANGES).get(10, TimeUnit.SECONDS).filterNot { it.state.isFinished }
        if (active.any { it.state != WorkInfo.State.RUNNING }) return
        val job = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
            .setInputData(workDataOf(EDIT to true))
        // Only user changes get priority. Avoid starting a foreground service
        // for expedited compatibility on older Android versions.
        if (android.os.Build.VERSION.SDK_INT >= 31)
            job.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        val policy = if (active.isEmpty()) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.APPEND_OR_REPLACE
        manager.enqueueUniqueWork(CHANGES, policy, job.build()).result.get(10, TimeUnit.SECONDS)
    }

    fun nextFailure(ctx: Context, now: Long): Long? {
        val prefs = ctx.account
        val interval = SyncFrequency.minutes(ctx)
        return prefs.cloudBooks().map { due(prefs.getLong("failed:${it.id}", 0L), interval, now) }
            .filter { it > 0 }.minOrNull()
    }

    // One catch-up for the earliest failed calendar. The worker checks each
    // deadline again, so old jobs, restarts and delayed periodic runs cannot
    // cause a second network attempt.
    @Synchronized
    fun arm(ctx: Context, executing: Long = 0) {
        val now = System.currentTimeMillis()
        val prefs = ctx.account
        val old = prefs.getLong(RETRY_AT, 0L)
        val at = nextFailure(ctx, now) ?: 0L
        if (old == 0L && at == 0L) return
        val wm = WorkManager.getInstance(ctx)
        if (old > 0 && old != at && old != executing) wm.cancelUniqueWork("$RETRIES:$old")
        if (at == 0L) {
            prefs.edit().remove(RETRY_AT).apply()
            return
        }
        val job = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(online)
            .setInitialDelay((at - now).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(RETRY_AT to at)).addTag(RETRIES).build()
        prefs.edit().putLong(RETRY_AT, at).apply()
        wm.enqueueUniqueWork("$RETRIES:$at", ExistingWorkPolicy.KEEP, job)
    }

    fun cancel(ctx: Context) {
        WorkManager.getInstance(ctx).apply {
            cancelUniqueWork(PERIODIC)
            cancelUniqueWork(CHANGES)
            cancelAllWorkByTag(RETRIES)
        }
    }
}
