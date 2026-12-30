package org.fossify.calendar.mo

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import org.fossify.calendar.extensions.calendarsDB
import org.fossify.calendar.extensions.config
import org.fossify.calendar.extensions.updateWidgets
import org.fossify.calendar.models.CalendarEntity
import org.json.JSONArray
import org.json.JSONObject

internal data class CloudBook(val id: Long, val url: String, val name: String)
internal data class CloudAccount(
    val server: String, val user: String, val token: String,
    val books: List<CloudBook>, val syncAll: Boolean
) {
    val label get() = user + " · " + Uri.parse(server).authority.orEmpty()
    fun matches(endpoint: String, login: String) = server == endpoint && user == login
    override fun toString() = "CloudAccount(" + books.size + " calendars)"
}

internal const val CLOUD_ACCOUNTS = "cloud_accounts"
internal val SharedPreferences.hasCloudAccounts get() = contains(CLOUD_ACCOUNTS) || contains("password")

private fun decodeBooks(data: JSONArray) = List(data.length()) {
    val entry = data.getJSONObject(it)
    CloudBook(entry.getLong("id"), entry.getString("url"), entry.getString("name"))
}

private fun encodeBooks(books: List<CloudBook>): JSONArray {
    require(books.isNotEmpty() && books.all { it.id > 0 } &&
        books.distinctBy { it.id }.size == books.size && books.distinctBy { it.url }.size == books.size)
    return JSONArray().apply {
        for (book in books) put(JSONObject().put("id", book.id).put("url", book.url).put("name", book.name))
    }
}

// The old flat format remains readable until the user changes the account list.
// Never turn a legacy selection into a subscription to newly created calendars.
private fun SharedPreferences.legacyBooks(): List<CloudBook> {
    getString("books", null)?.let { return decodeBooks(JSONArray(it)) }
    val url = getString("url", null) ?: return emptyList()
    return listOf(CloudBook(getLong("id", -1L), url, getString("name", "")!!))
}

internal fun SharedPreferences.cloudAccounts(): List<CloudAccount> {
    val json = getString(CLOUD_ACCOUNTS, null)
    if (json == null) {
        val token = getString("password", null) ?: return emptyList()
        return listOf(CloudAccount(getString("server", null).orEmpty(), getString("user", "")!!, token, legacyBooks(), false))
    }
    val data = JSONArray(json)
    return List(data.length()) {
        val entry = data.getJSONObject(it)
        CloudAccount(entry.getString("server"), entry.getString("user"), entry.getString("token"),
            decodeBooks(entry.getJSONArray("books")), entry.getBoolean("all"))
    }
}

internal fun SharedPreferences.cloudBooks(): List<CloudBook> =
    if (contains(CLOUD_ACCOUNTS)) cloudAccounts().flatMap { it.books } else legacyBooks()

internal fun SharedPreferences.Editor.books(books: List<CloudBook>, primary: CloudBook): SharedPreferences.Editor {
    require(primary in books)
    return putString("books", encodeBooks(books).toString()).putLong("id", primary.id)
        .putString("name", primary.name).putString("url", primary.url)
}

internal fun Context.cloudOwner(id: Long?): CloudAccount? = account.cloudAccounts().find { a -> a.books.any { it.id == id } }
internal fun Context.isCloudCalendar(id: Long?) = id != null && account.cloudBooks().any { it.id == id }

internal fun Context.calendarLabel(calendar: CalendarEntity, compact: Boolean = false): String {
    val name = calendar.getDisplayTitle()
    if (calendar.caldavCalendarId != 0) return name
    val accounts = account.cloudAccounts()
    val owner = accounts.find { a -> a.books.any { it.id == calendar.id } } ?: return name
    val book = owner.books.first { it.id == calendar.id }
    val collision = accounts.sumOf { a -> a.books.count { it.name == book.name } } > 1
    if ((accounts.size == 1 || compact) && !collision) return name
    if (compact && collision && accounts.count { it.user == owner.user } == 1 &&
        owner.books.count { it.name == book.name } == 1) return owner.user + " · " + name
    return owner.bookLabel(book, accounts)
}

internal fun CloudAccount.bookLabel(book: CloudBook, accounts: List<CloudAccount>): String {
    val who = if (accounts.count { it.user == user } > 1) label else user
    val which = if (books.count { it.name == book.name } > 1)
        book.name + " · " + Uri.parse(book.url).lastPathSegment else book.name
    return if (accounts.size == 1) which else "$which · $who"
}

internal fun Context.chooseDefault(id: Long) {
    if (isCloudCalendar(id)) account.edit().putLong("id", id).apply()
    config.defaultCalendarId = id
}

private fun Context.saveAccounts(accounts: List<CloudAccount>, defaultId: Long?, removed: List<CloudBook>) {
    val ids = accounts.flatMap { a -> a.books.map { it.id } }
    check(ids.toSet().size == ids.size)
    val data = JSONArray()
    for (a in accounts) data.put(JSONObject().put("server", a.server).put("user", a.user)
        .put("token", a.token).put("all", a.syncAll).put("books", encodeBooks(a.books)))
    val edit = account.edit()
    for (key in listOf("user", "password", "server", "url", "name", "books", "last", "details", "status")) edit.remove(key)
    if (accounts.isEmpty()) edit.remove(CLOUD_ACCOUNTS)
    else edit.putString(CLOUD_ACCOUNTS, data.toString()).putString("status", "等待同步…")
    val fallback = defaultId ?: account.getLong("id", -1L)
    if (fallback in ids) edit.putLong("id", fallback) else edit.remove("id")
    for (book in removed) {
        edit.remove(SyncIssues.key(book.id))
        edit.remove("approved:" + book.id).remove("restore:" + book.id)
        edit.remove("failed:${book.id}").remove("edit:${book.id}").remove("ok:${book.id}")
    }
    check(edit.commit())
    if (defaultId != null) config.defaultCalendarId = defaultId
    // Offline copies keep their IDs and the user's display and quick-filter choices.
    updateWidgets()
}

// An explicit default applies only when requested. Adding another login must not
// silently reroute newly created events or the assistant's inbox.
internal fun Context.configureBooks(user: String, server: String, encrypted: String, selected: List<CollectionRef>,
                                    default: CollectionRef?, color: Int, syncAll: Boolean = false) = synchronized(SyncWorker.lock) {
    require(selected.isNotEmpty() && selected.all { it.writable } && selected.distinctBy { it.url }.size == selected.size)
    require(default == null || default in selected)
    val accounts = account.cloudAccounts().toMutableList()
    val index = accounts.indexOfFirst { it.matches(server, user) }
    val previous = accounts.getOrNull(index)?.books.orEmpty()
    val currentDefault = previous.find { it.id == config.defaultCalendarId }
    require(default != null || currentDefault == null || selected.any { it.url == currentDefault.url })
    val other = accounts.filterIndexed { i, _ -> i != index }
    // Different endpoint aliases may resolve to the same physical collection.
    require(other.none { a -> a.user == user && a.books.any { b -> selected.any { it.url == b.url } } })
    val palette = listOf(color, 0xff007aff.toInt(), 0xff248a3d.toInt(), 0xffaf52de.toInt(), 0xffff9500.toInt())
    var nextColor = other.sumOf { it.books.size } + previous.size
    val books = selected.map { ref ->
        val existing = previous.find { it.url == ref.url }?.takeIf { calendarsDB.getCalendarWithId(it.id) != null }
        val id = existing?.id ?: OfflineCalendars.connect(this, user, ref, palette[nextColor++ % palette.size])
        if (existing != null && existing.name != ref.name) {
            calendarsDB.getCalendarWithId(id)?.takeIf { it.localLabel() == existing.name }?.let {
                calendarsDB.insertOrUpdate(it.copy(title = ref.name))
            }
        }
        CloudBook(id, ref.url, ref.name)
    }
    val disabled = previous.filter { old -> books.none { it.id == old.id } }
    val primary = default?.let { chosen -> books.first { it.url == chosen.url }.id }
    require(primary != null || disabled.none { it.id == config.defaultCalendarId })
    disabled.forEach { OfflineCalendars.keep(this, user, it.url, it.id) }
    val updated = CloudAccount(server, user, encrypted, books, syncAll)
    if (index < 0) accounts.add(updated) else accounts[index] = updated
    // New rows enter the quick filter in insertOrUpdateCalendarSync. Reused
    // offline rows retain the user's existing filter, even if explicitly hidden.
    saveAccounts(accounts, primary, disabled)
    updated
}

internal fun Context.disconnectCloud(owner: CloudAccount, replacement: Long? = null) = synchronized(SyncWorker.lock) {
    val accounts = account.cloudAccounts()
    check(owner in accounts)
    val remaining = accounts - owner
    val removingDefault = owner.books.any { it.id == config.defaultCalendarId }
    if (removingDefault && remaining.isNotEmpty()) require(remaining.any { a -> a.books.any { it.id == replacement } })
    owner.books.forEach { OfflineCalendars.keep(this, owner.user, it.url, it.id) }
    saveAccounts(remaining, if (removingDefault) replacement ?: -1L else null, owner.books)
    if (remaining.isEmpty()) SyncWorker.disable(this) else SyncPlan.arm(this)
    org.fossify.calendar.jobs.CalDAVUpdateListener.ensureScheduled(this)
}

// All is a continuing subscription. Missing entries on a partial listing must
// never be interpreted as a request to delete data or disconnect a calendar.
internal fun Context.includeNewBooks(owner: CloudAccount, discovered: List<CollectionRef>): CloudAccount =
    synchronized(SyncWorker.lock) {
        check(owner in account.cloudAccounts())
        if (!owner.syncAll) return@synchronized owner
        val available = discovered.filter { it.writable }.associateBy { it.url }
        val existing = owner.books.map { available[it.url] ?: CollectionRef(it.url, it.name) }
        val added = available.values.filter { ref -> owner.books.none { it.url == ref.url } }
        if (added.isEmpty() && existing.map { it.name } == owner.books.map { it.name }) return@synchronized owner
        configureBooks(owner.user, owner.server, owner.token, existing + added, null, 0xffe92a34.toInt(), true)
    }
