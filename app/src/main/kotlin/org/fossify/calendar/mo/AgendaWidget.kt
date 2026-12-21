package org.fossify.calendar.mo

import android.app.AlarmManager
import android.app.PendingIntent
import org.fossify.calendar.extensions.setExactAlarm
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.os.Build
import android.content.Context
import android.content.Intent
import android.view.View
import android.content.res.Configuration
import android.util.TypedValue
import android.widget.RemoteViews
import org.fossify.calendar.R
import org.fossify.calendar.activities.EventActivity
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.activities.SplashActivity
import org.fossify.calendar.extensions.eventsHelper
import org.fossify.calendar.extensions.config
import org.fossify.calendar.extensions.getNewEventTimestampFromCode
import org.fossify.calendar.helpers.*
import org.fossify.calendar.models.Event
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

internal fun monthCells(day: LocalDate): List<LocalDate> {
    val first = day.withDayOfMonth(1)
    val monday = first.minusDays(first.dayOfWeek.value - 1L)
    return List(42) { monday.plusDays(it.toLong()) }
}

// A revoked provider permission or a disappearing widget must not prevent the
// other instances from drawing the data already available in the local store.
internal fun refreshAgendaWidgets(ids: IntArray, refresh: () -> Unit, render: (Int) -> Unit) {
    try { refresh() } catch (e: Exception) {
        android.util.Log.w("AgendaWidget", "Calendar provider refresh failed: " + e.javaClass.simpleName)
    }
    for (id in ids) {
        try { render(id) } catch (e: Exception) {
            android.util.Log.w("AgendaWidget", "Could not redraw widget: " + e.javaClass.simpleName)
        }
    }
}

class CompactAgendaWidget : AgendaWidget()

open class AgendaWidget : AppWidgetProvider() {
    companion object {
        private val executor = Executors.newSingleThreadExecutor()
        private val refreshQueued = java.util.concurrent.atomic.AtomicBoolean()
        private val invalidation = java.util.concurrent.atomic.AtomicBoolean()
        private var midnightAt = 0L
        private const val SELECT = "mo.select."
        private const val SYNC = "mo.sync"
        private val weekdays = "一二三四五六日"
        private val cellIds = intArrayOf(R.id.mo_cell0, R.id.mo_cell1, R.id.mo_cell2, R.id.mo_cell3,
            R.id.mo_cell4, R.id.mo_cell5, R.id.mo_cell6)
        private val clock get() = DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.ROOT)
        private val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        internal fun nextMidnight(now: ZonedDateTime) =
            now.toLocalDate().plusDays(1).atStartOfDay(now.zone).toInstant().toEpochMilli()

        internal fun scheduleMidnight(ctx: Context, enabled: Boolean) {
            val at = if (enabled) nextMidnight(ZonedDateTime.now()) else 0L
            if (enabled && at == midnightAt) return
            val intent = Intent(ctx, AgendaWidget::class.java).setAction("mo.midnight")
            val op = PendingIntent.getBroadcast(ctx, 0, intent, flags)
            if (enabled) ctx.setExactAlarm(at, op)
            else ctx.getSystemService(AlarmManager::class.java).cancel(op)
            midnightAt = at
        }

        // Share one midnight alarm between all desktop widgets and the optional
        // launcher date. Keep it armed even when the last widget is removed.
        internal fun armMidnight(ctx: Context) {
            scheduleMidnight(ctx, LauncherIcons.dynamic(ctx) || ids(ctx).isNotEmpty())
        }

        private fun ids(context: Context): IntArray {
            val manager = AppWidgetManager.getInstance(context)
            return manager.getAppWidgetIds(ComponentName(context, AgendaWidget::class.java)) +
                manager.getAppWidgetIds(ComponentName(context, CompactAgendaWidget::class.java))
        }

        fun refresh(context: Context) {
            if (!invalidation.compareAndSet(false, true)) return
            val app = context.applicationContext
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                invalidation.set(false)
                if (ids(app).isNotEmpty()) app.sendBroadcast(Intent(app, AgendaWidget::class.java).setAction("mo.refresh"))
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        val ids = ids(app)
        val state = app.getSharedPreferences("mo_widget", Context.MODE_PRIVATE)
        val action = intent.action.orEmpty()
        val reset = action == "mo.midnight" || action == Intent.ACTION_TIME_CHANGED ||
            action == Intent.ACTION_TIMEZONE_CHANGED || action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            action == Intent.ACTION_BOOT_COMPLETED
        if (reset) midnightAt = 0L
        scheduleMidnight(app, ids.isNotEmpty() || LauncherIcons.dynamic(app))
        LauncherIcons.reconcile(app, verify = reset)
        if (action.startsWith(SELECT)) {
            val id = intent.getIntExtra("id", 0)
            if (id !in ids) return
            state.edit().putString("day$id", action.removePrefix(SELECT)).putString("today$id", LocalDate.now().toString()).apply()
        } else if (action == SYNC) {
            try { SyncWorker.request(app, manual = true) } catch (e: Exception) {
                android.util.Log.w("AgendaWidget", "Could not enqueue sync: " + e.javaClass.simpleName)
            }
        } else if (action == AppWidgetManager.ACTION_APPWIDGET_DELETED) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0)
            state.edit().remove("day$id").remove("today$id").apply()
            return
        }
        if (ids.isEmpty()) return
        // Coalesce only queued data invalidations. The first is immediate;
        // an edit during rendering queues a fresh pass. Never merge button taps.
        val redraw = action == "mo.refresh"
        if (redraw && !refreshQueued.compareAndSet(false, true)) return
        val token = goAsync()
        executor.execute {
            if (redraw) refreshQueued.set(false)
            try {
                val targets = when {
                    action.startsWith(SELECT) -> intArrayOf(intent.getIntExtra("id", 0))
                    action == AppWidgetManager.ACTION_APPWIDGET_UPDATE ->
                        intent.getIntArrayExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS)
                            ?.filter { it in ids }?.toIntArray()?.takeIf { it.isNotEmpty() } ?: ids
                    else -> ids(app)
                }
                refreshAgendaWidgets(targets, {
                    if (action == SYNC) org.fossify.calendar.jobs.PhoneChanges.refresh(app, true)
                }) { id ->
                    val today = LocalDate.now()
                    val saved = state.getString("day$id", null)
                    val selected = if (state.getString("today$id", "") == today.toString() && saved != null) {
                        runCatching { LocalDate.parse(saved) }.getOrDefault(today)
                    } else {
                        if (saved != null) state.edit().remove("day$id").remove("today$id").apply()
                        today
                    }
                    val options = manager.getAppWidgetOptions(id)
                    val landscape = app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    val width = options.getInt(if (landscape) AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH
                        else AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: 300
                    val height = options.getInt(if (landscape) AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT
                        else AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).takeIf { it > 0 } ?: 180
                    val compact = manager.getAppWidgetInfo(id)?.provider?.className == CompactAgendaWidget::class.java.name
                    manager.updateAppWidget(id, render(app, id, selected, height, width, compact))
                }
            } finally { token.finish() }
        }
    }

    internal fun render(host: Context, id: Int, date: LocalDate, height: Int, width: Int = 364, compact: Boolean = false): RemoteViews {
        val ctx = Appearance.resolved(host)
        val dark = Appearance.dark(ctx)
        val small = compact || width < 325 || height < 188
        val fontScale = ctx.resources.configuration.fontScale.coerceIn(1f, 1.4f)
        val scale = minOf(fontScale, (width / 305f).coerceIn(.9f, 1.25f), (height / 184f).coerceIn(.88f, 1.25f))
        val tiny = compact || height < 166
        val daySize = minOf(12f * scale, (width - 43f) / 18f,
            (height - (if (tiny) 40f else 52f)) / 8.8f).coerceAtLeast(8f)
        fun RemoteViews.size(view: Int, dp: Float) = setTextViewTextSize(view, TypedValue.COMPLEX_UNIT_DIP, dp)
        fun agendaRow(scroll: Boolean = false) = RemoteViews(ctx.packageName, if (scroll) R.layout.mo_scroll_event else R.layout.mo_event).apply {
            size(R.id.mo_title, 14 * scale)
            size(R.id.mo_time, 11 * scale)
            setTextColor(R.id.mo_title, ctx.getColor(R.color.mo_main))
            setTextColor(R.id.mo_time, ctx.getColor(R.color.mo_hint))
        }
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now()
        val cells = monthCells(date)
        val root = RemoteViews(ctx.packageName, if (tiny) R.layout.mo_widget_compact else R.layout.mo_widget)
        val inset = if (tiny) 10 else 12
        val vertical = if (tiny) 4 else 10
        root.setViewPadding(R.id.mo_root, ctx.dp(inset), ctx.dp(vertical), ctx.dp(inset), ctx.dp(vertical))
        root.setInt(R.id.mo_root, "setBackgroundResource", when {
            ctx.getSharedPreferences("mo_widget", Context.MODE_PRIVATE).getBoolean("transparent", false) -> 0
            dark -> R.drawable.mo_card_dark
            else -> R.drawable.mo_card_light
        })
        root.setInt(R.id.mo_divider, "setBackgroundColor", ctx.getColor(R.color.mo_rule))
        root.setTextColor(R.id.mo_day, ctx.getColor(R.color.mo_main))
        root.setTextColor(R.id.mo_month, ctx.getColor(R.color.mo_main))
        root.setTextColor(R.id.mo_add, ctx.getColor(R.color.mo_red))
        listOf(R.id.mo_prev, R.id.mo_next, R.id.mo_refresh, R.id.mo_more).forEach { root.setTextColor(it, ctx.getColor(R.color.mo_hint)) }
        // Header shares 0.9 / 1.9 of the content width with two 28dp arrows.
        val available = (width - 2 * inset - if (tiny) 15 else 19) * .9f / 1.9f - 62f
        val fullMonth = date.year.toString() + "年" + date.monthValue + "月"
        val paint = android.graphics.Paint().apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; textSize = 100f }
        fun fit(text: String) = available * 100f / paint.measureText(text)
        val monthTitle = if (fit(fullMonth) >= 10.5f) fullMonth else date.format(DateTimeFormatter.ofPattern("yyyy.MM", java.util.Locale.ROOT))
        root.size(R.id.mo_month, fit(monthTitle).coerceIn(9f, 15f))
        root.size(R.id.mo_day, if (small) 14f else 15f)
        root.size(R.id.mo_more, 11f * scale)
        root.size(R.id.mo_refresh, 19f)
        root.size(R.id.mo_add, 24f)
        root.size(R.id.mo_prev, 23f)
        root.size(R.id.mo_next, 23f)
        fun start(d: LocalDate) = d.atStartOfDay(zone).toEpochSecond()
        fun code(d: LocalDate) = d.format(DateTimeFormatter.BASIC_ISO_DATE)
        fun time(ts: Long) = clock.format(Instant.ofEpochSecond(ts).atZone(zone))
        fun choose(day: LocalDate) = PendingIntent.getBroadcast(ctx, id,
            Intent(ctx, AgendaWidget::class.java).setAction(SELECT + day).putExtra("id", id), flags)
        fun activity(target: Intent, key: String) = PendingIntent.getActivity(ctx, key.hashCode(), target, flags)
        val open = activity(Intent(ctx, SplashActivity::class.java)
            .putExtra(DAY_CODE, code(date)).putExtra(VIEW_TO_OPEN, MONTHLY_DAILY_VIEW), "day$date")
        val create = activity(Intent(ctx, EventActivity::class.java)
            .putExtra(NEW_EVENT_START_TS, ctx.getNewEventTimestampFromCode(code(date))), "add$date")
        root.setTextViewText(R.id.mo_month, monthTitle)
        root.setContentDescription(R.id.mo_month, "$fullMonth，回到今天")
        root.setOnClickPendingIntent(R.id.mo_month, choose(today))
        root.setTextColor(R.id.mo_back_today, ctx.getColor(R.color.mo_red))
        root.size(R.id.mo_back_today, 12f)
        root.setViewVisibility(R.id.mo_back_today, if (date == today) View.GONE else View.VISIBLE)
        root.setOnClickPendingIntent(R.id.mo_back_today, choose(today))
        root.setOnClickPendingIntent(R.id.mo_prev, choose(date.minusMonths(1)))
        root.setOnClickPendingIntent(R.id.mo_next, choose(date.plusMonths(1)))
        root.setOnClickPendingIntent(R.id.mo_add, create)
        root.setOnClickPendingIntent(R.id.mo_refresh,
            PendingIntent.getBroadcast(ctx, id, Intent(ctx, AgendaWidget::class.java).setAction(SYNC), flags))
        val label = if (date == today) "今天" else date.dayOfMonth.toString() + "日"
        val fullLabel = label + " 周" + weekdays[date.dayOfWeek.value - 1]
        root.setTextViewText(R.id.mo_day, if (small) label else fullLabel)
        val holiday = ChineseDates.get(ctx, date).holiday
        root.setContentDescription(R.id.mo_day, "$fullLabel $holiday".trim())
        root.setOnClickPendingIntent(R.id.mo_day, open)
        val muted = ctx.getColor(R.color.mo_hint)
        root.removeAllViews(R.id.mo_grid)
        val weeks = if (cells[35].month == date.month) 6 else 5
        // Launchers can allocate very different pixel heights to a two-row provider.
        val cellHeight = (height - if (tiny) 34 else 52).toFloat() / (weeks + 1)
        val cellWidth = (width - 2 * inset - if (tiny) 15 else 19) * .47f / 7
        val diameter = minOf(cellWidth, cellHeight)
        val tinyCircle = diameter < 16f
        val compactCircle = diameter < 20f
        val markedSize = minOf(daySize, when {
            tinyCircle -> 8.6f
            compactCircle -> 11f
            else -> 13f
        })
        fun marker(regular: Int, compact: Int, tiny: Int) = when {
            tinyCircle -> tiny
            compactCircle -> compact
            else -> regular
        }
        val todayMarker = marker(R.drawable.mo_today, R.drawable.mo_today_compact, R.drawable.mo_today_tiny)
        val selectedMarker = if (dark)
            marker(R.drawable.mo_selected_dark, R.drawable.mo_selected_dark_compact, R.drawable.mo_selected_dark_tiny)
        else marker(R.drawable.mo_selected_light, R.drawable.mo_selected_light_compact, R.drawable.mo_selected_light_tiny)
        for (week in -1 until weeks) {
            val row = RemoteViews(ctx.packageName, R.layout.mo_week)
            for ((i, cell) in cellIds.withIndex()) {
                if (week == -1) {
                    row.setTextViewText(cell, weekdays[i].toString())
                    row.setTextColor(cell, muted)
                    row.size(cell, minOf(daySize, 10f * scale))
                    continue
                }
                val d = cells[week * 7 + i]
                row.size(cell, if (d == today || d == date) markedSize else daySize)
                val info = ChineseDates.get(ctx, d)
                row.setTextViewText(cell, d.dayOfMonth.toString())
                row.setInt(cell, "setBackgroundResource", when {
                    d == today -> todayMarker
                    d == date -> selectedMarker
                    else -> 0
                })
                row.setTextColor(cell, when {
                    d == today -> android.graphics.Color.WHITE
                    d == date -> ctx.getColor(R.color.mo_background)
                    d.month != date.month -> (muted and 0xffffff) or 0x77000000
                    info.badge == "班" -> ctx.getColor(R.color.mo_work)
                    info.badge == "休" -> ctx.getColor(R.color.mo_red)
                    i >= 5 -> muted
                    else -> ctx.getColor(R.color.mo_main)
                })
                row.setOnClickPendingIntent(cell, choose(d))
                row.setContentDescription(cell, (d.toString() + " " + info.holiday).trim())
            }
            root.addView(R.id.mo_grid, row)
        }

        val dayStart = start(date)
        val dayEnd = start(date.plusDays(1))
        val agenda = mutableListOf<Event>()
        ctx.eventsHelper.getEventsSync(dayStart, dayEnd - 1, applyTypeFilter = true) { events ->
            events.filterTo(agenda) {
                !it.isTaskCompleted() && !it.isEventCanceled() && it.startTS < dayEnd &&
                    (it.startTS >= dayStart || it.endTS > dayStart)
            }
        }
        agenda.sortWith(compareBy({ !it.getIsAllDay() }, { it.startTS }, { it.title }))
        val rowHeight = maxOf(30f, 30f * scale) + 6f
        val count = ((height - if (tiny) 50 else 73) / rowHeight).toInt().coerceIn(1, 6)
        root.removeAllViews(R.id.mo_items)
        val scrolling = Build.VERSION.SDK_INT >= 31 && agenda.size > count
        val scrollRows = arrayListOf<RemoteViews>()
        root.setViewVisibility(R.id.mo_items, if (scrolling) View.GONE else View.VISIBLE)
        root.setViewVisibility(R.id.mo_scroll, if (scrolling) View.VISIBLE else View.GONE)
        // Bound the RemoteViews parcel even for pathological imported calendars.
        for (e in agenda.take(if (scrolling) 60 else count)) {
            val row = agendaRow(scrolling)
            row.setTextViewText(R.id.mo_title, e.title.ifBlank { "未命名日程" }.take(120))
            val subtitle = when {
                e.getIsAllDay() -> "全天"
                e.isTask() || e.endTS <= e.startTS -> time(e.startTS)
                else -> (if (e.startTS < dayStart) "前一天" else time(e.startTS)) + " – " +
                    (if (e.endTS > dayEnd) "次日" else time(e.endTS))
            }
            row.setTextViewText(R.id.mo_time, subtitle)
            row.setInt(R.id.mo_bar, "setBackgroundColor", e.color)
            if (scrolling) {
                row.setOnClickFillInIntent(R.id.mo_row, Intent()
                    .putExtra(EVENT_OCCURRENCE_TS, e.startTS).putExtra(EVENT_ID, e.id!!))
                scrollRows.add(row)
            } else {
                row.setOnClickPendingIntent(R.id.mo_row, ctx.monthAgendaTap(e.id, e.startTS))
                root.addView(R.id.mo_items, row)
            }
        }
        if (Build.VERSION.SDK_INT >= 31 && scrolling) {
            val template = PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java)
                .setAction(OPEN_MONTH_AGENDA).setData(android.net.Uri.parse("calendar-widget://agenda/$id")),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            root.setPendingIntentTemplate(R.id.mo_scroll, template)
            val data = RemoteViews.RemoteCollectionItems.Builder().setViewTypeCount(1)
            scrollRows.forEachIndexed { index, row -> data.addItem(index.toLong(), row) }
            root.setRemoteAdapter(R.id.mo_scroll, data.build())
        }
        if (agenda.isEmpty()) {
            val row = agendaRow()
            row.setViewVisibility(R.id.mo_bar, View.GONE)
            row.setTextViewText(R.id.mo_title, "暂无日程")
            row.setTextViewText(R.id.mo_time, "轻点添加日程")
            row.setOnClickPendingIntent(R.id.mo_row, create)
            root.addView(R.id.mo_items, row)
        }
        root.setTextViewText(R.id.mo_more, when {
            scrolling -> "全部" + agenda.size + "项  ›"
            agenda.size > count -> "另有" + (agenda.size - count) + "项  ›"
            holiday.isNotEmpty() -> holiday.replace(" · 法定节假日", "休假").replace("调休补班", "补班")
            else -> "查看全天  ›"
        })
        root.setOnClickPendingIntent(R.id.mo_more, open)
        return root
    }
}
