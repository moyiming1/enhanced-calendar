package org.fossify.calendar.mo

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.time.DateTimeException

internal class InvalidEvent(val reason: String) : IllegalArgumentException(reason)

// Only conversion errors belong to an individual event. Database, transport and
// authentication failures must reach the calendar/account error handlers.
internal fun Exception.eventReason(): String? = when (this) {
    is InvalidEvent -> reason
    is DateTimeException -> "日期、时间或时区无效"
    is ArithmeticException, is NumberFormatException -> "时间或重复次数超出范围"
    is IllegalArgumentException, is IndexOutOfBoundsException, is NoSuchElementException -> "日程格式或重复规则不受支持"
    else -> null
}

internal data class SyncIssue(val title: String, val reason: String, val localId: Long? = null)

// Current actionable items live separately from the history. Replace the snapshot
// only after finishing a calendar scan. Never persist ICS bodies, URLs or exception text.
internal object SyncIssues {
    const val LIMIT = 100
    fun key(id: Long) = "pendingItems:$id"

    fun save(prefs: SharedPreferences, id: Long, items: List<SyncIssue>) {
        val key = key(id)
        if (items.isEmpty()) {
            if (prefs.contains(key)) prefs.edit().remove(key).apply()
            return
        }
        val data = JSONArray()
        for (item in items.take(LIMIT)) {
            data.put(JSONObject().put("title", item.title.replace(Regex("[\\p{Cntrl}]"), " ").take(80).ifBlank { "未命名日程" })
                .put("reason", item.reason).put("id", item.localId))
        }
        val encoded = data.toString()
        if (prefs.getString(key, null) != encoded) prefs.edit().putString(key, encoded).apply()
    }

    fun read(prefs: SharedPreferences, id: Long): List<SyncIssue> {
        val raw = prefs.getString(key(id), null) ?: return emptyList()
        val data = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until minOf(data.length(), LIMIT)).mapNotNull { index ->
            val row = data.optJSONObject(index) ?: return@mapNotNull null
            SyncIssue(row.optString("title"), row.optString("reason"), row.optLong("id").takeIf { it > 0 })
        }
    }
}
