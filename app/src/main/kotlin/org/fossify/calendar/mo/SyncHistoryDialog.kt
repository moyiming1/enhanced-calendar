package org.fossify.calendar.mo

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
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
            SyncOutcome.REQUESTED -> R.color.mo_hint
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
