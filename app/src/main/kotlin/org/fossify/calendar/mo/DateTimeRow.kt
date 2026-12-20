package org.fossify.calendar.mo

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/** Keep the user's font size. Wrap date/time controls together when the label no longer fits. */
class DateTimeRow(context: Context, attrs: AttributeSet) : ViewGroup(context, attrs) {
    private var stacked = false
    private var split = false
    private val gap = context.dp(7)
    private val label get() = getChildAt(0)
    private val date get() = getChildAt(1)
    private val time get() = getChildAt(2).takeUnless { it.visibility == View.GONE }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val available = (width - paddingLeft - paddingRight).coerceAtLeast(0)
        val widthLimit = MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST)
        val free = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        listOfNotNull(label, date, time).forEach { it.measure(widthLimit, free) }
        val controls = date.measuredWidth + (time?.let { gap + it.measuredWidth } ?: 0)
        stacked = controls + label.measuredWidth > available
        split = controls > available
        val timesHeight = if (split) date.measuredHeight + gap + (time?.measuredHeight ?: 0)
            else maxOf(date.measuredHeight, time?.measuredHeight ?: 0)
        val height = if (stacked) label.measuredHeight + gap + timesHeight
            else maxOf(label.measuredHeight, timesHeight)
        setMeasuredDimension(width, resolveSize(maxOf(suggestedMinimumHeight, height + paddingTop + paddingBottom), heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        fun place(child: View, x: Int, y: Int) = child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
        val end = width - paddingRight
        val bottom = height - paddingBottom
        val line = maxOf(date.measuredHeight, time?.measuredHeight ?: 0)
        fun top(v: View) = (if (stacked) bottom - line else (height - line) / 2) + (line - v.measuredHeight) / 2
        place(label, paddingLeft, if (stacked) paddingTop else (height - label.measuredHeight) / 2)
        val offset = if (split) 0 else time?.let { gap + it.measuredWidth } ?: 0
        place(date, end - date.measuredWidth - offset, if (split) paddingTop + label.measuredHeight + gap else top(date))
        time?.let { place(it, end - it.measuredWidth, if (split) bottom - it.measuredHeight else top(it)) }
    }
}
