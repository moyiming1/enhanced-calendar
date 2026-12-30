package org.fossify.calendar.mo

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

internal enum class SyncOutcome(val label: String, val message: String) {
    SUCCESS("成功", "已完成同步"),
    PENDING("有待处理日程", "同步完成，有日程待处理"),
    FAILED("失败", "同步失败，请查看同步记录"),
    PARTIAL("未全部完成", "同步未全部完成，请查看同步记录"),
    REQUESTED("已请求", "已请求系统同步")
}

internal data class SyncRecord(
    val time: Long,
    val durationMs: Long,
    val source: String,
    val outcome: SyncOutcome,
    val detail: String
) {
    companion object {
        fun cloud(time: Long, durationMs: Long, trigger: Trigger, stats: Stats, waiting: Boolean): SyncRecord {
            val source = when (trigger) {
                Trigger.MANUAL -> "手动同步"
                Trigger.FOREGROUND -> "打开日历"
                Trigger.EDIT -> "日程变更"
                Trigger.PERIODIC -> "定时同步"
                Trigger.RETRY -> "失败重试"
                Trigger.OTHER -> "后台同步"
            }
            // A cooldown belonging to an unrelated calendar is not a failure of this transfer.
            val outcome = when {
                stats.skipped == 0 && stats.conflicts == 0 && !stats.retry -> SyncOutcome.SUCCESS
                stats.formatSkipped > 0 && stats.formatSkipped == stats.skipped &&
                    stats.conflicts == 0 && !stats.retry -> SyncOutcome.PENDING
                stats.pulled + stats.pushed > 0 || stats.conflicts > 0 || stats.completedBooks > 0 -> SyncOutcome.PARTIAL
                else -> SyncOutcome.FAILED
            }
            val detail = buildString {
                append("下载${stats.pulled}项　上传${stats.pushed}项")
                if (stats.conflicts > 0) append("　冲突${stats.conflicts}项")
                if (stats.skipped > 0) append("　跳过${stats.skipped}项")
                if (waiting && outcome in listOf(SyncOutcome.FAILED, SyncOutcome.PARTIAL)) append("\n失败的日历将按同步间隔重试")
                // Stats.notes can contain event titles, logins and server addresses.
                // Only keep controlled reason strings and per-calendar counters here.
                stats.reasons.take(12).forEach { append("\n").append(it) }
                stats.breakdown.take(16).forEach { append("\n").append(it) }
                if (stats.breakdown.size > 16) append("\n另有${stats.breakdown.size - 16}个日历")
            }
            return SyncRecord(time, durationMs, source, outcome, detail)
        }
    }
}

// A private, bounded ring independent of account credentials and scheduling state.
// Read the full history only when requested. A broken slot cannot block future syncs.
internal object SyncHistory {
    const val LIMIT = 30
    private const val HEAD = "head"
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mo_sync_history", Context.MODE_PRIVATE)

    fun record(ctx: Context, entry: SyncRecord) {
        runCatching { append(prefs(ctx), entry) }
            .onFailure { android.util.Log.w("SyncHistory", "Cannot save sync record") }
    }

    @Synchronized
    internal fun append(store: SharedPreferences, entry: SyncRecord) {
        val slot = store.getInt(HEAD, 0).coerceIn(0, LIMIT - 1)
        val json = JSONObject().put("time", entry.time).put("ms", entry.durationMs)
            .put("source", entry.source).put("outcome", entry.outcome.name)
            .put("detail", entry.detail.take(2048))
        store.edit().putString(slot.toString(), json.toString()).putInt(HEAD, (slot + 1) % LIMIT).apply()
    }

    fun recent(ctx: Context) = read(prefs(ctx))

    @Synchronized
    internal fun read(store: SharedPreferences): List<SyncRecord> {
        val head = store.getInt(HEAD, 0).coerceIn(0, LIMIT - 1)
        return (1..LIMIT).mapNotNull { offset ->
            runCatching {
                val json = JSONObject(store.getString(((head - offset + LIMIT) % LIMIT).toString(), null)
                    ?: return@mapNotNull null)
                SyncRecord(json.getLong("time"), json.getLong("ms"), json.getString("source"),
                    SyncOutcome.valueOf(json.getString("outcome")), json.getString("detail"))
            }.getOrNull()
        }
    }
}
