package org.fossify.calendar.integration

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.mo.*
import org.fossify.calendar.models.CalendarEntity
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Opt-in on the dedicated debug emulator. Work only on UUID-marked test events. */
@RunWith(AndroidJUnit4::class)
class MultiAccountLiveTest {
    @Test fun twoAccountsAndThreeCollections() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val serverArg = InstrumentationRegistry.getArguments().getString("caldavServer")
        assumeTrue(!serverArg.isNullOrBlank())
        val server = serverUrl(checkNotNull(serverArg))
        val input = File(ctx.cacheDir, "mo-multi-input")
        assumeTrue(ctx.packageName.endsWith(".debug") && input.isFile)
        val logins = try { input.readLines().map { it.split(' ', limit = 2) } }
            finally { check(input.delete()) }
        val groups = logins.map { (name, pass) -> Dav(name, pass, server = server).discover().filter { it.writable } }
        assertEquals(listOf(2, 1), groups.map { it.size })
        val clients = groups.flatMapIndexed { i, refs -> refs.map { ref ->
            ref.url to Dav(logins[i][0], logins[i][1], ref.url, server = server)
        } }.toMap()
        assertEquals(3, clients.size)
        val marker = "MoMulti-" + UUID.randomUUID()
        val initial = clients.mapValues { (_, client) -> client.list().mapValues { it.value.etag } }
        val fresh = mutableSetOf<String>()
        fun marked(client: Dav) = client.list().filterValues { marker in it.ics }
        fun scoped(book: CloudBook, client: Dav) = object : Remote {
            override fun list() = marked(client)
            override fun gone(url: String): Boolean { check(url in fresh); return client.gone(url) }
            override fun put(url: String, ics: String, etag: String?): Resource {
                check(url.startsWith(book.url) && marker in ics)
                if (etag == null) check(url !in initial.getValue(book.url)) else check(url in fresh)
                fresh.add(url)
                return client.put(url, ics, etag)
            }
            override fun delete(url: String, etag: String) {
                check(url in fresh && marked(client)[url]?.etag == etag)
                client.delete(url, etag)
            }
        }
        synchronized(SyncWorker.lock) {
            check(ctx.account.all.isEmpty() && OfflineCalendars.ids(ctx).isEmpty())
            val display = ctx.config.displayCalendars.toSet()
            val quick = ctx.config.quickFilterCalendars.toSet()
            val oldDefault = ctx.config.defaultCalendarId
            val db = Room.inMemoryDatabaseBuilder(ctx, EventsDatabase::class.java).build()
            try {
                fun select(i: Int, selected: List<CollectionRef>, all: Boolean, primary: CollectionRef? = null): CloudAccount {
                    val (user, pass) = logins[i]
                    return ctx.configureBooks(user, server, Vault.seal(pass), selected, primary, 0, all)
                }
                val a = select(0, groups[0], true, groups[0].first())
                val b = select(1, groups[1], false)
                val books = a.books + b.books
                assertEquals(a.books.first().id, VoiceUpload.destination(ctx))
                ctx.chooseDefault(b.books.single().id)
                fun sync(): Stats {
                    val stats = ctx.syncCloudAccounts(ctx.account.cloudAccounts(), db, ::scoped)
                    check(stats.skipped == 0 && stats.conflicts == 0 && !stats.retry) { stats.toString() }
                    return stats
                }
                fun rows(book: CloudBook) = db.EventsDao().getAllEventsWithCalendarIds(listOf(book.id))
                books.forEachIndexed { i, book ->
                    db.CalendarsDao().insertOrUpdate(CalendarEntity(book.id, book.name, 0))
                    db.EventsDao().insertOrUpdate(Event(null, 1600000000L, 1600003600L, "$marker-$i", calendarId = book.id))
                }
                assertEquals(3, sync().pushed)
                assertEquals(Stats(), sync())
                books.forEachIndexed { i, book ->
                    val client = clients.getValue(book.url)
                    val (href, item) = marked(client).entries.single()
                    val event = Icalendar.read(item.ics, book.id)
                    assertEquals("$marker-$i", event.title)
                    val uid = item.ics.lineSequence().first { it.startsWith("UID:") }.drop(4)
                    client.put(href, Icalendar.write(event.copy(location = "Test-$i"), uid, item.ics), item.etag)
                }
                select(0, groups[0].take(1), false)
                assertEquals(2, sync().pulled)
                assertTrue(rows(books[1]).single().location.isBlank())
                assertEquals("Test-2", rows(books[2]).single().location)
                val restored = select(0, groups[0], true)
                assertEquals(a.books, restored.books)
                assertEquals(1, sync().pulled)
                assertEquals("Test-1", rows(books[1]).single().location)
                assertEquals(b.books.single().id, VoiceUpload.destination(ctx))
                assertEquals(Stats(), sync())
                db.EventsDao().deleteEvents(books.map { rows(it).single().id!! })
                assertEquals(3, sync().pushed)
                assertEquals(Stats(), sync())
            } finally {
                db.close()
                ctx.account.edit().clear().commit()
                for (id in OfflineCalendars.ids(ctx)) {
                    ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
                    OfflineCalendars.forget(ctx, id)
                }
                ctx.config.defaultCalendarId = oldDefault
                ctx.config.displayCalendars = display
                ctx.config.quickFilterCalendars = quick
                ctx.updateWidgets()
                clients.values.forEach { client ->
                    marked(client).forEach { (href, item) ->
                        check(href in fresh)
                        client.delete(href, item.etag)
                    }
                }
                check(clients.all { (url, client) -> client.list().mapValues { it.value.etag } == initial[url] })
            }
        }
    }
}
