package org.fossify.calendar.mo

import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.widget.Toast
import org.fossify.calendar.activities.EventActivity
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.helpers.EVENT_ID
import org.fossify.commons.helpers.ensureBackgroundThread
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ArrayAdapter
import androidx.core.text.bold
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import androidx.core.text.scale
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import org.fossify.calendar.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun Activity.showSyncHistory() {
    val ctx = this
    val entries = SyncHistory.recent(ctx)
    val dialog = AlertDialog.Builder(ctx, R.style.MoPhoneDialog).setPositiveButton("完成", null)
    if (account.cloudBooks().any { account.contains(SyncIssues.key(it.id)) }) {
        dialog.setNeutralButton("待处理日程") { _, _ -> showSyncIssues() }
    }
    if (entries.isEmpty()) {
        dialog.setMessage("暂无同步记录。同步后会在这里保留最近30次结果。").showPhoneDialog("同步记录")
        return
    }
    fun label(value: String, size: Float, color: Int) = TextView(ctx).apply {
        text = value
        textSize = size
        setTextColor(getColor(color))
    }
    val list = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), 0, dp(16), dp(4))
    }
    val format = SimpleDateFormat("yyyy年M月d日  HH:mm:ss", Locale.CHINA)
    list.addView(label("最近30次 · 点按查看详情", 13f, R.color.mo_hint).apply {
        setPadding(dp(4), 0, 0, dp(4))
    })
    for (entry in entries) {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.mo_group)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isFocusable = true
        }
        val top = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        val color = when (entry.outcome) {
            SyncOutcome.SUCCESS -> R.color.mo_notification_blue
            SyncOutcome.REQUESTED, SyncOutcome.PENDING -> R.color.mo_hint
            else -> R.color.mo_red
        }
        val state = label(entry.outcome.label, 15f, color).apply { setTypeface(null, Typeface.BOLD) }
        val arrow = label("›", 20f, R.color.mo_hint).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            gravity = Gravity.CENTER
        }
        top.addView(label(entry.source, 16f, R.color.mo_main), LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(state)
        top.addView(arrow, LinearLayout.LayoutParams(dp(22), dp(26)))
        card.addView(top)
        card.addView(label(format.format(Date(entry.time)), 13f, R.color.mo_hint))
        val duration = if (entry.durationMs < 1000) "${entry.durationMs}毫秒"
            else String.format(Locale.CHINA, "%.1f秒", entry.durationMs / 1000.0)
        val details = label("耗时 $duration\n${entry.detail}", 14f, R.color.mo_main).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
            visibility = View.GONE
        }
        card.addView(details)
        card.setOnClickListener {
            val expand = details.visibility == View.GONE
            details.visibility = if (expand) View.VISIBLE else View.GONE
            arrow.rotation = if (expand) 90f else 0f
            if (expand) details.post {
                details.requestRectangleOnScreen(android.graphics.Rect(0, 0, details.width, minOf(details.height, dp(150))))
            }
        }
        list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
    }
    dialog.setView(ScrollView(ctx).apply { addView(list) }).showPhoneDialog("同步记录")
}

internal fun Activity.showSyncIssues() {
    val ctx = this
    val items = account.cloudAccounts().flatMap { owner ->
        owner.books.flatMap { book ->
            SyncIssues.read(account, book.id).map { item -> Triple(owner, book, item) }
        }
    }
    if (items.isEmpty()) {
        Toast.makeText(ctx, "当前没有待处理日程", Toast.LENGTH_SHORT).show()
        return
    }
    val choices = items.map { (_, book, item) ->
        val source = if (item.localId == null) "服务器" else "本机"
        buildSpannedString {
            bold { append(item.title) }
            scale(0.86f) {
                color(ctx.getColor(R.color.mo_hint)) { append("\n${book.name} · $source") }
                append("\n").append(item.reason)
            }
        }
    }
    val adapter = object : ArrayAdapter<CharSequence>(ctx, android.R.layout.simple_list_item_1, choices) {
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (convertView as? TextView ?: TextView(ctx).apply {
                setPadding(ctx.dp(22), ctx.dp(10), ctx.dp(22), ctx.dp(10))
                setLineSpacing(ctx.dp(2).toFloat(), 1f)
                setTextColor(ctx.getColor(R.color.mo_main))
                textSize = 16f
            }).apply { text = choices[position] }
    }
    AlertDialog.Builder(ctx, R.style.MoPhoneDialog)
        .setAdapter(adapter) { _, index ->
            val (owner, book, item) = items[index]
            val localId = item.localId
            val hint = if (localId != null) "请编辑本机日程，保存后按同步设置上传。"
                else "请在服务器端核对原日程，修正后重新同步该日历。"
            val detail = AlertDialog.Builder(ctx, R.style.MoPhoneDialog)
                .setMessage("${owner.label}\n${book.name}\n\n${item.reason}\n\n$hint")
                .setNegativeButton("返回") { _, _ -> showSyncIssues() }
                .setPositiveButton("重新同步该日历") { _, _ ->
                    SyncWorker.request(ctx, manual = true, calendarId = book.id)
                    Toast.makeText(ctx, "已加入同步队列，可在同步记录查看结果", Toast.LENGTH_SHORT).show()
                }
            if (localId != null) detail.setNeutralButton("编辑日程") { _, _ ->
                ensureBackgroundThread {
                    val event = EventsDatabase.getInstance(ctx).EventsDao().getEventWithId(localId)
                    ctx.runOnUiThread {
                        if (ctx.isFinishing || ctx.isDestroyed) return@runOnUiThread
                        if (event != null && event.calendarId == book.id && ctx.isCloudCalendar(book.id)) {
                            ctx.startActivity(Intent(ctx, EventActivity::class.java).putExtra(EVENT_ID, localId))
                        } else Toast.makeText(ctx, "日程已变动，请重新同步", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            detail.showPhoneDialog(item.title)
        }
        .setPositiveButton("完成", null)
        .showPhoneDialog("待处理日程")
}
