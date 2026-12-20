package org.fossify.calendar.mo

import android.content.Context
import android.content.SharedPreferences
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.IOException

internal enum class Trigger { MANUAL, FOREGROUND, EDIT, PERIODIC, RETRY, OTHER }

internal class SyncRound(
    private val prefs: SharedPreferences,
    private val accounts: List<CloudAccount>,
    private val minutes: Int,
    val trigger: Trigger,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val down = hashSetOf<String>()
    private val busy = hashSetOf<String>()

    private fun origin(a: CloudAccount) = a.server.toHttpUrl().let { it.host + ":" + it.port }

    fun eligible(book: CloudBook): Boolean {
        val now = clock()
        val id = book.id
        if (trigger == Trigger.MANUAL) return true
        if (minutes == 0) return false
        val failed = prefs.getLong("failed:$id", 0)
        if (failed > 0) return now >= SyncPlan.due(failed, minutes, now)
        if (trigger == Trigger.RETRY) return false
        if (prefs.contains("edit:$id")) return true
        if (trigger == Trigger.EDIT) return false
        val elapsed = now - prefs.getLong("ok:$id", 0)
        return when (trigger) {
            Trigger.FOREGROUND -> elapsed !in 0L until 300_000L
            Trigger.PERIODIC -> elapsed !in 0L until 30_000L
            else -> true
        }
    }

    private fun defer(books: List<CloudBook>) {
        val now = clock()
        val editor = prefs.edit()
        for (book in books) editor.putLong("failed:${book.id}", now)
        editor.apply()
    }

    private fun failure(owner: CloudAccount, books: List<CloudBook>, error: Exception) {
        when {
            error is IOException && error !is HttpFailure && error !is StrongVersionUnavailable ||
                error is HttpFailure && error.code in listOf(408, 429, 502, 503, 504) -> {
                val server = origin(owner)
                down.add(server)
                defer(accounts.filter { origin(it) == server }.flatMap { it.books })
            }
            error is HttpFailure && error.code == 401 -> {
                busy.add(owner.server + "\n" + owner.user)
                defer(owner.books)
            }
            else -> defer(books)
        }
    }

    fun available(owner: CloudAccount) = origin(owner) !in down && owner.server + "\n" + owner.user !in busy

    fun <T> login(owner: CloudAccount, operation: () -> T): T {
        try { return operation() }
        catch (e: Exception) { failure(owner, owner.books, e); throw e }
    }

    fun run(owner: CloudAccount, book: CloudBook, operation: () -> Stats): Stats {
        val id = book.id
        val generation = prefs.getString("edit:$id", null)
        val result = try { operation() }
        catch (e: Exception) { failure(owner, listOf(book), e); throw e }
        if (result.retry) defer(listOf(book))
        else {
            val edit = prefs.edit().remove("failed:$id")
            edit.putLong("ok:$id", clock())
            SyncPlan.acknowledge(prefs, id, generation)
            edit.apply()
        }
        return result
    }
}
