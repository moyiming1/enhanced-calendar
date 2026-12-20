package org.fossify.calendar.mo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.NetworkType
import androidx.work.WorkManager
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class ScheduleTest {
    @Test fun manualResultsIncludeBothDirectionsAndNeverHidePartialErrors() {
        assertEquals("2个云日历均已是最新", syncSummary(2, Stats()))
        assertEquals("已同步2个日历，下载3项，上传1项", syncSummary(2, Stats(pulled = 3, pushed = 1)))
        assertTrue(syncSummary(2, Stats(pulled = 1, skipped = 1)).contains("跳过1项"))
        assertTrue(syncSummary(2, Stats(conflicts = 1)).contains("冲突1项"))
    }

    @Test fun repeatedManualTapsShareOneJobEvenInManualOnlyMode() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = WorkManager.getInstance(ctx)
        val settings = ctx.getSharedPreferences("mo_sync_settings", 0)
        val before = settings.all["minutes"] as? Int
        assumeTrue(!ctx.account.hasCloudAccounts)
        try {
            settings.edit().putInt("minutes", 0).apply()
            synchronized(SyncWorker.lock) {
                val id = SyncWorker.syncNow(ctx)
                assertEquals(id, SyncWorker.syncNow(ctx))
                val job = manager.getWorkInfoById(id).get(10, TimeUnit.SECONDS)!!
                assertEquals(NetworkType.CONNECTED, job.constraints.requiredNetworkType)
                assertEquals(0L, job.initialDelayMillis)
                manager.cancelWorkById(id).result.get(10, TimeUnit.SECONDS)
            }
        } finally {
            if (before == null) settings.edit().remove("minutes").apply()
            else settings.edit().putInt("minutes", before).apply()
        }
    }

    @Test fun changeIntervalWithoutDuplicateJobs() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val manager = WorkManager.getInstance(ctx)
        fun active() = manager.getWorkInfosForUniqueWork("mo_periodic").get(10, TimeUnit.SECONDS)
            .filterNot { it.state.isFinished }
        assumeTrue(!ctx.account.hasCloudAccounts && active().isEmpty())
        try {
            assertEquals(listOf(15, 30, 60, 120, 360, 720, 1440, 0), SyncFrequency.intervals)
            for (minutes in SyncFrequency.intervals) {
                SyncWorker.schedule(ctx, minutes).result.get(10, TimeUnit.SECONDS)
                if (minutes == 0) assertTrue(active().isEmpty()) else {
                    val job = active().single()
                    assertEquals(TimeUnit.MINUTES.toMillis(minutes.toLong()), job.periodicityInfo!!.repeatIntervalMillis)
                    assertEquals(NetworkType.CONNECTED, job.constraints.requiredNetworkType)
                    assertTrue(job.nextScheduleTimeMillis > System.currentTimeMillis())
                }
            }
            assertTrue(runCatching { SyncWorker.schedule(ctx, 1) }.isFailure)
        } finally {
            SyncWorker.schedule(ctx, 0).result.get(10, TimeUnit.SECONDS)
        }
    }
}
