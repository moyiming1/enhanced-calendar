package org.fossify.calendar.views

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.RelativeLayout
import kotlin.math.abs

/** Receive the two pointers before a pager, event card or day column can split them. */
class WeekTimelineLayout(context: Context, attrs: AttributeSet) : RelativeLayout(context, attrs) {
    var beginZoom: ((Float) -> Boolean)? = null
    var zoom: ((Float, Float) -> Unit)? = null
    var finishZoom: (() -> Unit)? = null

    private var captured = false
    private var initialSpan = 0f
    private val minimumSpan = 32f * resources.displayMetrics.density

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) captured = false
        if (action == MotionEvent.ACTION_POINTER_DOWN && event.pointerCount == 2 && !captured) {
            val center = (event.getY(0) + event.getY(1)) / 2
            if (beginZoom?.invoke(center) == true) {
                val cancel = MotionEvent.obtain(event)
                cancel.action = MotionEvent.ACTION_CANCEL
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                parent?.requestDisallowInterceptTouchEvent(true)
                captured = true
                initialSpan = abs(event.getY(1) - event.getY(0)).takeIf { it >= minimumSpan } ?: 0f
            }
        }
        if (!captured) return super.dispatchTouchEvent(event)
        // Swallow the remaining finger too, so ending a pinch never creates an event.
        if (action == MotionEvent.ACTION_MOVE && event.pointerCount == 2 && initialSpan >= 0) {
            val span = abs(event.getY(1) - event.getY(0))
            // Two fingers starting side by side should not immediately compress the grid.
            if (initialSpan == 0f && span >= minimumSpan) initialSpan = span
            if (initialSpan > 0f) zoom?.invoke(span / initialSpan, (event.getY(0) + event.getY(1)) / 2)
        }
        if (action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL ||
            action == MotionEvent.ACTION_UP || event.pointerCount > 2) {
            if (initialSpan > 0) finishZoom?.invoke()
            initialSpan = -1f
            if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_UP) {
                captured = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }
}
