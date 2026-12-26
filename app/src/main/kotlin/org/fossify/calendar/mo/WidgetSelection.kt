package org.fossify.calendar.mo

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import java.time.LocalDate

// One snapshot per broadcast. Only the receiver thread changes selections, so an
// older render or an alarm already in transit cannot undo a more recent tap.
internal class WidgetSelection(
    private val context: Context,
    private val today: LocalDate = LocalDate.now(),
    private val now: Long = SystemClock.elapsedRealtime()
) {
    companion object {
        const val EXPIRE = "mo.widget.expire"
        const val TIMEOUT_MS = 10 * 60_000L
    }

    private val state = context.getSharedPreferences("mo_widget", Context.MODE_PRIVATE)
    private val alarms = context.getSystemService(AlarmManager::class.java)

    private fun operation(id: Int) = PendingIntent.getBroadcast(
        context, id, Intent(context, AgendaWidget::class.java).setAction(EXPIRE).putExtra("id", id),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun schedule(id: Int, deadline: Long) {
        // Reuse the same operation for this widget. No polling, network request
        // or wakeup from deep sleep just to change a page on the home screen.
        val op = operation(id)
        try {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME, deadline, op)
        } catch (_: SecurityException) {
            alarms.set(AlarmManager.ELAPSED_REALTIME, deadline, op)
        }
    }

    fun clear(id: Int) {
        if (state.contains("until$id")) alarms.cancel(operation(id))
        state.edit().remove("day$id").remove("today$id").remove("until$id").apply()
    }

    fun select(id: Int, day: LocalDate) {
        if (day == today) return clear(id)
        val deadline = now + TIMEOUT_MS
        state.edit().putString("day$id", day.toString()).putString("today$id", today.toString())
            .putLong("until$id", deadline).apply()
        schedule(id, deadline)
    }

    fun current(id: Int, action: String): LocalDate {
        val saved = state.getString("day$id", null) ?: return today
        val deadline = state.getLong("until$id", 0L)
        val day = runCatching { LocalDate.parse(saved) }.getOrNull()
        // Old versions have no deadline. Elapsed time has a new origin after boot.
        if (day == null || day == today || state.getString("today$id", null) != today.toString() ||
            action == Intent.ACTION_BOOT_COMPLETED || deadline - now !in 1L..TIMEOUT_MS) {
            clear(id)
            return today
        }
        if (action == Intent.ACTION_MY_PACKAGE_REPLACED) schedule(id, deadline)
        return day
    }
}
