package org.fossify.calendar.jobs

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.provider.CalendarContract
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.extensions.config
import org.fossify.calendar.mo.PhoneCalendars
import org.fossify.calendar.mo.VoiceUpload
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class CalDAVUpdateListener : JobService() {
    companion object {
        // Separate from WorkManager's allocated job IDs.
        private const val CONTENT_JOB = 0x4d4f4341

        fun ensureScheduled(context: Context, replace: Boolean = false) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            val component = ComponentName(context, CalDAVUpdateListener::class.java)
            // Migrate the older calendars-only subscription if still present.
            if (scheduler.getPendingJob(1)?.service == component) scheduler.cancel(1)
            val enabled = PhoneChanges.enabled(context)
            PhoneChanges.watch(context, enabled)
            if (!enabled) {
                scheduler.cancel(CONTENT_JOB)
                return
            }
            val existing = scheduler.getPendingJob(CONTENT_JOB)
            val assistant = VoiceUpload.source(context) >= 0
            if (!replace && existing != null && (android.os.Build.VERSION.SDK_INT < 33 ||
                    existing.priority == (if (assistant) JobInfo.PRIORITY_HIGH else JobInfo.PRIORITY_DEFAULT))) return
            // Providers may notify the authority root, /events, /reminders or individual rows.
            val uri = JobInfo.TriggerContentUri(CalendarContract.CONTENT_URI,
                JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)
            val job = JobInfo.Builder(CONTENT_JOB, component)
                .addTriggerContentUri(uri)
                .setTriggerContentUpdateDelay(400)
                .setTriggerContentMaxDelay(1500)
            // New assistant events affect the visible agenda and reminders.
            // Ordinary system-calendar mirroring keeps the default priority.
            if (android.os.Build.VERSION.SDK_INT >= 33 && assistant)
                job.setPriority(JobInfo.PRIORITY_HIGH)
            scheduler.schedule(job.build())
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        // Content jobs are one-shot. Re-arm before reading so edits during a scan are retained.
        ensureScheduled(this, replace = true)
        if (PhoneChanges.enabled(this)) {
            PhoneChanges.signal(this)
            // The live observer often completes before this same provider
            // notification reaches JobScheduler. Do not spend another job
            // slot on a worker that would immediately exit. The direct
            // signal above remains armed even for closely spaced edits.
            if (!PhoneChanges.recentlyScanned()) {
                WorkManager.getInstance(this).enqueueUniqueWork("mo.phone.events",
                    ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<PhoneRefreshWorker>().build())
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters) = false
}

class PhoneRefreshWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val ctx = applicationContext
        return try {
            PhoneChanges.refresh(ctx)
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}

/** A live process handles changes directly. The content job also wakes a cold process. */
internal object PhoneChanges {
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var observer: ContentObserver? = null
    private var scheduled: ScheduledFuture<*>? = null
    @Volatile private var lastRefresh = 0L
    fun recentlyScanned(): Boolean {
        val last = lastRefresh
        return last > 0 && android.os.SystemClock.elapsedRealtime() - last in 0..350L
    }
    private var fullScanPending = false

    fun enabled(ctx: Context) = (VoiceUpload.source(ctx) >= 0 || ctx.config.caldavSync) && PhoneCalendars.allowed(ctx)

    @Synchronized
    fun watch(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        if (enabled && observer == null) {
            val listener = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) = signal(app)
            }
            try {
                app.contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, listener)
                observer = listener
            } catch (_: SecurityException) { /* Permission changed during registration. */ }
        } else if (!enabled) {
            observer?.let { app.contentResolver.unregisterContentObserver(it) }
            observer = null
            scheduled?.cancel(false)
            lastRefresh = 0L
        }
    }

    @Synchronized
    fun signal(context: Context, quick: Boolean = false) {
        val app = context.applicationContext
        if (!quick) fullScanPending = true
        scheduled?.cancel(false)
        scheduled = executor.schedule({
            val incremental = synchronized(this) {
                val onlyNew = !fullScanPending
                fullScanPending = false
                onlyNew
            }
            try { refresh(app, true, incremental) } catch (_: Exception) { /* JobScheduler retries provider reads. */ }
        }, 240, TimeUnit.MILLISECONDS)
    }

    fun refresh(ctx: Context, immediate: Boolean = false, quick: Boolean = false) = synchronized(PhoneCalendars) {
        if (!enabled(ctx) || (!immediate && recentlyScanned())) return@synchronized
        VoiceUpload.scan(ctx, quick = quick)
        if (ctx.config.caldavSync) ctx.calDAVHelper.refreshCalendars(false, false, notifyCloud = false) {}
        lastRefresh = android.os.SystemClock.elapsedRealtime()
    }
}
