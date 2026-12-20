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
            if (!replace && scheduler.getPendingJob(CONTENT_JOB) != null) return
            // Providers may notify the authority root, /events, /reminders or individual rows.
            val uri = JobInfo.TriggerContentUri(CalendarContract.CONTENT_URI,
                JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS)
            scheduler.schedule(JobInfo.Builder(CONTENT_JOB, component)
                .addTriggerContentUri(uri)
                .setTriggerContentUpdateDelay(400)
                .setTriggerContentMaxDelay(1500)
                .build())
        }
    }

    override fun onStartJob(params: JobParameters): Boolean {
        // Content jobs are one-shot. Re-arm before reading so edits during a scan are retained.
        ensureScheduled(this, replace = true)
        if (PhoneChanges.enabled(this)) {
            PhoneChanges.signal(this)
            WorkManager.getInstance(this).enqueueUniqueWork("mo.phone.events",
                ExistingWorkPolicy.APPEND_OR_REPLACE, OneTimeWorkRequestBuilder<PhoneRefreshWorker>().build())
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
    private var lastRefresh = 0L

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
    fun signal(context: Context) {
        val app = context.applicationContext
        scheduled?.cancel(false)
        scheduled = executor.schedule({
            try { refresh(app, true) } catch (_: Exception) { /* JobScheduler retries provider reads. */ }
        }, 240, TimeUnit.MILLISECONDS)
    }

    fun refresh(ctx: Context, immediate: Boolean = false) = synchronized(PhoneCalendars) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!enabled(ctx) || (!immediate && now - lastRefresh in 0..350L)) return@synchronized
        VoiceUpload.scan(ctx)
        if (ctx.config.caldavSync) ctx.calDAVHelper.refreshCalendars(false, false, notifyCloud = false) {}
        lastRefresh = now
    }
}
