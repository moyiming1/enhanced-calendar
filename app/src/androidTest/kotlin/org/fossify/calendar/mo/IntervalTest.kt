package org.fossify.calendar.mo

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.*
import org.fossify.calendar.extensions.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class IntervalTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val manager = WorkManager.getInstance(ctx)
    private val a = CloudBook(101, "https://calendar.example/work/", "工作")
    private val b = CloudBook(102, "https://calendar.example/home/", "家庭")
    private val primary = CloudAccount("https://calendar.example/", "fixture", "", listOf(a, b), false)
    private val secondary = CloudAccount("https://second.example/", "other", "",
        listOf(CloudBook(103, "https://second.example/work/", "工作")), false)
    private val prefs = ctx.getSharedPreferences("interval_fixtures", 0)
    private var now = 1_800_000_000_000L

    private fun round(trigger: Trigger, minutes: Int = 15) =
        SyncRound(prefs, listOf(primary, secondary), minutes, trigger) { now }

    @Test fun intervalIsAnActualFloorAcrossRestartsAndOverlappingRequests() {
        for (interval in listOf(15, 30, 60, 120, 360, 720, 1440)) {
            prefs.edit().clear().commit()
            val first = round(Trigger.PERIODIC, interval)
            assertTrue(runCatching { first.run(primary, a) { throw IOException("offline") } }.isFailure)
            assertFalse(first.available(primary))
            assertTrue(first.available(secondary))
            assertTrue(round(Trigger.MANUAL, interval).eligible(a))
            prefs.edit().putString("edit:101", "kept").apply()
            now += interval * 60_000L - 1
            for (trigger in Trigger.values().filterNot { it == Trigger.MANUAL }) {
                assertFalse(round(trigger, interval).eligible(a))
                assertFalse(round(trigger, interval).eligible(b))
            }
            now++
            val retry = round(Trigger.RETRY, interval)
            assertTrue(retry.eligible(a))
            assertFalse(retry.eligible(secondary.books.single()))
            retry.run(primary, a) { Stats(pushed = 1) }
            assertFalse(round(Trigger.RETRY, interval).eligible(a))
            assertFalse(prefs.contains("edit:101"))
            assertTrue(round(Trigger.RETRY, interval).eligible(b))
        }
        prefs.edit().clear().commit()
    }

    @Test fun loginAndCollectionErrorsRemainIsolated() {
        prefs.edit().clear().commit()
        val r = round(Trigger.OTHER)
        assertTrue(runCatching { r.run(primary, a) { throw HttpFailure(500) } }.isFailure)
        assertFalse(r.eligible(a))
        assertTrue(r.eligible(b))
        assertTrue(r.eligible(secondary.books.single()))
        now += 900_000L
        assertTrue(round(Trigger.RETRY).eligible(a))
        assertFalse(round(Trigger.RETRY).eligible(b))
        assertTrue(runCatching { r.run(primary, b) { throw HttpFailure(401) } }.isFailure)
        assertFalse(r.available(primary))
        assertTrue(r.available(secondary))
        prefs.edit().clear().commit()
    }

    @Test fun editsBypassResumeCooldownAndAnInFlightChangeSurvives() {
        prefs.edit().clear().commit()
        round(Trigger.MANUAL).run(primary, a) { Stats() }
        now += 20_000
        assertFalse(round(Trigger.FOREGROUND).eligible(a))
        assertFalse(round(Trigger.PERIODIC).eligible(a))
        assertTrue(round(Trigger.MANUAL).eligible(a))
        prefs.edit().putString("edit:101", "first").apply()
        val r = round(Trigger.EDIT)
        assertTrue(r.eligible(a))
        assertFalse(r.eligible(b))
        r.run(primary, a) {
            prefs.edit().putString("edit:101", "second").apply()
            Stats(pushed = 1)
        }
        assertTrue(round(Trigger.EDIT).eligible(a))
        assertFalse(round(Trigger.EDIT, 0).eligible(a))
        round(Trigger.EDIT).run(primary, a) { Stats(pushed = 1) }
        assertFalse(round(Trigger.EDIT).eligible(a))
        assertFalse(round(Trigger.FOREGROUND).eligible(a))
        now += 300_000L
        assertTrue(round(Trigger.FOREGROUND).eligible(a))
        prefs.edit().clear().commit()
    }

    private fun await(label: String, test: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 15_000
        while (!test()) {
            if (SystemClock.elapsedRealtime() > until) fail(label)
            SystemClock.sleep(100)
        }
    }

    @Test fun repairStalePeriodWithoutPostponingHealthyJobs() {
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty() && SyncPlan.current(ctx) == null)
        val settings = ctx.getSharedPreferences("mo_sync_settings", 0)
        val original = settings.all["minutes"] as? Int
        try {
            settings.edit().putInt("minutes", 15).commit()
            val legacy = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
                .setInitialDelay(12, TimeUnit.HOURS).addTag(SyncPlan.VERSION).setConstraints(SyncPlan.online).build()
            manager.enqueueUniquePeriodicWork(SyncPlan.PERIODIC, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, legacy)
                .result.get(10, TimeUnit.SECONDS)
            val before = SyncPlan.current(ctx)!!
            assertTrue(SyncPlan.invalid(before,15,System.currentTimeMillis()))
            ctx.account.edit().putString(CLOUD_ACCOUNTS, "[]").commit()
            SyncPlan.verify(ctx)
            await("schedule not repaired") { SyncPlan.current(ctx)?.let { it.id != before.id } == true }
            val repaired = SyncPlan.current(ctx)!!
            assertTrue(repaired.nextScheduleTimeMillis - System.currentTimeMillis() in 870_000..901_000L)
            repeat(4) { SyncPlan.verify(ctx) }
            SystemClock.sleep(550)
            assertEquals(repaired.id, SyncPlan.current(ctx)?.id)
            assertFalse(SyncPlan.excessiveLatency(ctx, repaired, 15))
            settings.edit().putInt("minutes", 0).commit()
            SyncPlan.verify(ctx)
            await("manual mode left a periodic job") { SyncPlan.current(ctx) == null }
        } finally {
            ctx.account.edit().clear().commit()
            SyncWorker.schedule(ctx, 0).result.get(10,TimeUnit.SECONDS)
            if (original == null) settings.edit().remove("minutes").commit()
            else settings.edit().putInt("minutes", original).commit()
        }
    }

    @Test fun unreachableEndpointHasOneDelayedRetryEvenAfterManyEdits() {
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty())
        val settings = ctx.getSharedPreferences("mo_sync_settings", 0)
        val original = settings.all["minutes"] as? Int
        val old = ctx.config.displayCalendars.toSet()
        val quick = ctx.config.quickFilterCalendars.toSet()
        val default = ctx.config.defaultCalendarId
        val known = OfflineCalendars.ids(ctx)
        val contacts = AtomicInteger()
        val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        val server = "https://127.0.0.1:" + socket.localPort + "/"
        val listener = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val connection = try { socket.accept() } catch (_: IOException) { break }
                contacts.incrementAndGet()
                connection.close()
            }
        }
        try {
            settings.edit().putInt("minutes", 15).commit()
            val ref = CollectionRef(server+"one/","临时A")
            val owner = ctx.configureBooks("demo",server,Vault.seal("unused"),listOf(ref,CollectionRef(server+"two/","临时B")),ref,0)
            val id = owner.books.first().id
            SyncWorker.request(ctx, changed = true, calendarId = id)
            fun retries() = manager.getWorkInfosByTag("mo_failed_books").get(10,TimeUnit.SECONDS).filterNot { it.state.isFinished }
            await("no cooldown job") { retries().size == 1 }
            assertEquals(1, contacts.get())
            val retry = retries().single()
            assertTrue(retry.nextScheduleTimeMillis - System.currentTimeMillis() in 870_000..902_000L)
            assertEquals(0, retry.runAttemptCount)
            repeat(12) {
                SyncWorker.request(ctx, changed = true, calendarId = id)
                SyncWorker.request(ctx, foreground = true)
            }
            SystemClock.sleep(750)
            assertEquals(1, contacts.get())
            assertTrue(ctx.account.contains("edit:$id"))
            assertEquals(retry.id, retries().single().id)
            assertTrue(manager.getWorkInfosForUniqueWork(SyncPlan.CHANGES).get().none { it.runAttemptCount > 0 && !it.state.isFinished })
            SyncWorker.request(ctx, manual = true)
            await("manual override") { contacts.get() >= 2 }
            synchronized(SyncWorker.lock) {}
            await("old deadline not replaced") { retries().singleOrNull()?.id?.let { it != retry.id } == true }
            assertEquals(2, contacts.get())
            settings.edit().putInt("minutes", 60).commit()
            SyncPlan.arm(ctx)
            await("updated interval") { retries().singleOrNull()?.initialDelayMillis?.let { it > 3_560_000 } == true }
        } finally {
            socket.close()
            listener.join(1000)
            synchronized(SyncWorker.lock) {
                SyncWorker.disable(ctx)
                ctx.account.edit().clear().commit()
                for (id in OfflineCalendars.ids(ctx) - known) {
                    ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
                    OfflineCalendars.forget(ctx,id)
                }
                ctx.config.defaultCalendarId = default
                ctx.config.displayCalendars = old
                ctx.config.quickFilterCalendars = quick
                if (original == null) settings.edit().remove("minutes").commit()
                else settings.edit().putInt("minutes", original).commit()
                ctx.updateWidgets()
            }
        }
    }
}
