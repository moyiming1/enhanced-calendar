package org.fossify.calendar.mo

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class MultiAccountTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val server = "https://fixture.invalid/" + UUID.randomUUID() + "/"
    private val shared = CollectionRef(server + "shared/", "工作")
    private val second = CollectionRef(server + "second/", "家庭")

    @Test fun sameHrefIsScopedToItsLocalCalendar() {
        val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
        try {
            val a = Binding(shared.url + "one.ics", 5L, 8L, "v1", "hash", "body")
            val b = a.copy(eventId = 6L, calendarId = 9L, etag = "v2")
            db.bindings().store(a)
            db.bindings().store(b)
            assertEquals(a, db.bindings().all(8L).single())
            db.bindings().remove(a)
            assertEquals(b, db.bindings().all(9L).single())
        } finally { db.close() }
    }

    @Test fun oneAccountFailureDoesNotSkipTheOthers() {
        val a = CloudAccount(server, "alpha", "unused", listOf(CloudBook(1L,shared.url,shared.name)), false)
        val b = a.copy(user = "beta")
        val result = syncAccounts(listOf(a, b)) {
            if (it == a) throw HttpFailure(401)
            Stats(pulled = 2, pushed = 1)
        }
        assertEquals(1, result.skipped)
        assertEquals(2, result.pulled)
        assertEquals(1, result.pushed)
        assertTrue(result.notes.any { "alpha" in it && "登录失败" in it })
        assertTrue(result.notes.any { "beta" in it })
        assertFalse(result.retry)
    }

    @Test fun legacySelectionDefaultAndOfflineIdsSurviveTheSecondLogin() {
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty())
        val before = OfflineCalendars.ids(ctx)
        val display = ctx.config.displayCalendars.toSet()
        val quick = ctx.config.quickFilterCalendars.toSet()
        val initial = ctx.config.defaultCalendarId
        try {
            val oldId = OfflineCalendars.connect(ctx, "alpha", shared, 0)
            ctx.config.defaultCalendarId = oldId
            val book = CloudBook(oldId, shared.url, shared.name)
            ctx.account.edit().books(listOf(book), book).putString("server", server)
                .putString("user", "alpha").putString("password", "old-token").putInt("voice_source", 5).commit()
            val old = ctx.account.cloudAccounts().single()
            assertFalse(old.syncAll)
            assertEquals(old, ctx.includeNewBooks(old, listOf(shared, second)))
            val other = ctx.configureBooks("beta", server, "other-token", listOf(shared), null, 0)
            val otherId = other.books.single().id
            assertNotEquals(oldId, otherId)
            assertEquals(oldId, VoiceUpload.destination(ctx))
            assertEquals(2, ctx.account.cloudAccounts().size)
            assertFalse(ctx.account.contains("password"))
            assertEquals("old-token", ctx.cloudOwner(oldId)!!.token)
            assertTrue(ctx.calendarLabel(ctx.calendarsDB.getCalendarWithId(otherId)!!, true).contains("beta"))
            val all = ctx.configureBooks("alpha", server, "new-token", listOf(shared), null, 0, syncAll = true)
            val extended = ctx.includeNewBooks(all, listOf(shared, second, CollectionRef(server + "hidden/", "只读", false)))
            assertEquals(2, extended.books.size)
            assertEquals(extended, ctx.includeNewBooks(extended, listOf(second)))
            assertEquals(3, ctx.account.cloudBooks().size)
            assertEquals(oldId, ctx.config.defaultCalendarId)
            assertEquals(2, ctx.account.cloudAccounts().size)
            ctx.chooseDefault(otherId)
            ctx.configureBooks("alpha", server, "new-token", listOf(second), null, 0)
            assertFalse(ctx.isCloudCalendar(oldId))
            assertEquals(otherId, VoiceUpload.destination(ctx))
            assertEquals("other-token", ctx.cloudOwner(otherId)!!.token)
            val back = ctx.configureBooks("alpha", server, "new-token", listOf(shared), null, 0)
            assertEquals(oldId, back.books.single().id)
            assertTrue(runCatching { ctx.disconnectCloud(other) }.isFailure)
            ctx.disconnectCloud(other, oldId)
            assertEquals(listOf(back), ctx.account.cloudAccounts())
            assertEquals(oldId, VoiceUpload.destination(ctx))
            assertEquals(5, VoiceUpload.source(ctx))
            assertFalse(ctx.isCloudCalendar(otherId))
            assertEquals(otherId, ctx.configureBooks("beta", server, "other-token", listOf(shared), null, 0).books.single().id)
        } finally {
            ctx.account.edit().clear().commit()
            for (id in OfflineCalendars.ids(ctx) - before) {
                ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
                OfflineCalendars.forget(ctx, id)
            }
            ctx.config.defaultCalendarId = initial
            ctx.config.displayCalendars = display
            ctx.config.quickFilterCalendars = quick
            ctx.updateWidgets()
        }
    }
}
