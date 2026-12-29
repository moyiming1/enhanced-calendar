package org.fossify.calendar.views

import android.content.Context
import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import org.fossify.calendar.R
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.COLUMN_COUNT
import org.fossify.calendar.helpers.Formatter
import org.fossify.calendar.helpers.ROW_COUNT
import org.fossify.calendar.mo.ChineseDates
import org.fossify.calendar.models.DayMonthly
import org.fossify.calendar.models.Event
import org.fossify.calendar.models.MonthViewEvent
import org.fossify.commons.extensions.*
import org.fossify.commons.helpers.FontHelper
import org.fossify.commons.helpers.HIGHER_ALPHA
import org.fossify.commons.helpers.LOWER_ALPHA
import org.fossify.commons.helpers.MEDIUM_ALPHA
import org.joda.time.DateTime
import org.joda.time.Days
import kotlin.math.max
import kotlin.math.min

// used in the Monthly view fragment, 1 view per screen
class MonthView(context: Context, attrs: AttributeSet, defStyle: Int) : View(context, attrs, defStyle) {
    companion object {
        private const val BG_CORNER_RADIUS = 8f
        private const val EVENT_DOT_COLUMN_COUNT = 3
        private const val EVENT_DOT_ROW_COUNT = 1
    }

    private var textPaint: Paint
    private var eventTitlePaint: TextPaint
    private var gridPaint: Paint
    private var circleStrokePaint: Paint
    private var plusTextPaint: Paint
    private var eventDotPaint: Paint
    private var config = context.config
    private var dayWidth = 0f
    private var dayHeight = 0f
    private var primaryColor = 0
    private var textColor = 0
    private var weekendsTextColor = 0
    private var weekDaysLetterHeight = 0
    private val eventTextSize: Float
    private var currDayOfWeek = 0
    private var smallPadding = 0
    private var horizontalOffset = 0
    private var showWeekNumbers = false
    private var dimPastEvents = true
    private var dimCompletedTasks = true
    private var highlightWeekends = false
    private var isPrintVersion = false
    private var isMonthDayView = false
    private var allEvents = ArrayList<MonthViewEvent>()
    private var bgRectF = RectF()
    private var dayTextRect = Rect()
    private var dayLetters = ArrayList<String>()
    private var days = ArrayList<DayMonthly>()
    private data class Segment(val event: MonthViewEvent, val cells: IntRange, val line: Int)
    private val segments = ArrayList<Segment>()
    private val lines = IntArray(ROW_COUNT * COLUMN_COUNT)
    private var selectedDayCoords = Point(-1, -1)

    constructor(context: Context, attrs: AttributeSet) : this(context, attrs, 0)

    init {
        primaryColor = context.getProperPrimaryColor()
        textColor = context.getProperTextColor()
        weekendsTextColor = config.highlightWeekendsColor
        showWeekNumbers = config.showWeekNumbers
        dimPastEvents = config.dimPastEvents
        dimCompletedTasks = config.dimCompletedTasks
        highlightWeekends = config.highlightWeekends

        smallPadding = resources.displayMetrics.density.toInt()
        val normalTextSize = resources.getDimensionPixelSize(org.fossify.commons.R.dimen.normal_text_size)
        weekDaysLetterHeight = normalTextSize * 2

        textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = normalTextSize.toFloat()
            textAlign = Paint.Align.CENTER
            typeface = FontHelper.getTypeface(context)
        }

        eventDotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        plusTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            alpha = 175
            textSize = normalTextSize.toFloat()
            textAlign = Paint.Align.CENTER
            typeface = FontHelper.getTypeface(context)
        }

        gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor.adjustAlpha(LOWER_ALPHA)
        }

        circleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = resources.getDimension(R.dimen.circle_stroke_width)
            color = primaryColor
        }

        val smallerTextSize = resources.getDimensionPixelSize(org.fossify.commons.R.dimen.smaller_text_size)
        eventTextSize = smallerTextSize.toFloat()
        eventTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = textColor
            textSize = smallerTextSize.toFloat()
            textAlign = Paint.Align.LEFT
            typeface = FontHelper.getTypeface(context)
        }

        initWeekDayLetters()
        setupCurrentDayOfWeekIndex()
    }

    fun updateDays(newDays: ArrayList<DayMonthly>, isMonthDayView: Boolean, selected: String = "") {
        val index = newDays.indexOfFirst { it.code == selected }
        if (index >= 0) selectedDayCoords = Point(index % 7, index / 7)
        allEvents.clear()
        this.isMonthDayView = isMonthDayView
        days = newDays
        showWeekNumbers = config.showWeekNumbers
        horizontalOffset = context.getWeekNumberWidth()
        initWeekDayLetters()
        setupCurrentDayOfWeekIndex()
        groupAllEvents()
        invalidate()
    }

    private fun groupAllEvents() {
        days.forEach { day ->
            val dayIndexOnMonthView = day.indexOnMonthView

            day.dayEvents.forEach { event ->
                // make sure we properly handle events lasting multiple days and repeating ones
                val validDayEvent = isDayValid(event, day.code)
                val lastEvent = allEvents.lastOrNull { it.id == event.id }
                val notYetAddedOrIsRepeatingEvent = lastEvent == null || lastEvent.endTS <= event.startTS

                // handle overlapping repeating events e.g. an event that lasts 3 days, but repeats every 2 days has a one day overlap
                val canOverlap = event.endTS - event.startTS > event.repeatInterval
                val shouldAddEvent = notYetAddedOrIsRepeatingEvent || canOverlap && (lastEvent.startTS < event.startTS)

                if (shouldAddEvent && !validDayEvent) {
                    val daysCnt = getEventLastingDaysCount(event)

                    val monthViewEvent = MonthViewEvent(
                        id = event.id!!,
                        title = event.title,
                        startTS = event.startTS,
                        endTS = event.endTS,
                        color = event.color,
                        startDayIndex = dayIndexOnMonthView,
                        daysCnt = daysCnt,
                        originalStartDayIndex = dayIndexOnMonthView,
                        isAllDay = event.getIsAllDay(),
                        isPastEvent = event.isPastEvent,
                        isTask = event.isTask(),
                        isTaskCompleted = event.isTaskCompleted(),
                        isAttendeeInviteDeclined = event.isAttendeeInviteDeclined(),
                        isEventCanceled = event.isEventCanceled()
                    )
                    allEvents.add(monthViewEvent)
                }
            }
        }

        allEvents = allEvents.asSequence().sortedWith(
            compareBy({ -it.daysCnt }, { !it.isAllDay }, { it.startTS }, { it.endTS }, { it.startDayIndex }, { it.title })
        ).toMutableList() as ArrayList<MonthViewEvent>

        // Split at week boundaries first. A spanning event must occupy the same
        // line in every cell, even when one day has more events than the rest.
        segments.clear()
        lines.fill(0)
        for (event in allEvents) {
            var start = event.startDayIndex
            val end = min(start + event.daysCnt, lines.size)
            while (start < end) {
                val weekEnd = min(end, (start / COLUMN_COUNT + 1) * COLUMN_COUNT)
                val cells = start until weekEnd
                val line = cells.maxOf { lines[it] }
                segments.add(Segment(event, cells, line))
                for (cell in cells) lines[cell] = line + 1
                start = weekEnd
            }
        }
    }

    private fun drawAgendaMonth(canvas: Canvas) {
        val density = resources.displayMetrics.density
        val weekDaysLetterHeight = minOf(this.weekDaysLetterHeight, height / 8)
        val rows = if (days.getOrNull(35)?.isThisMonth == false) 5 else ROW_COUNT
        dayHeight = (height - weekDaysLetterHeight).coerceAtLeast(0) / rows.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
        val muted = context.getColor(R.color.mo_hint)
        val red = context.getColor(R.color.mo_red)
        val rule = context.getColor(R.color.mo_rule)
        val showLunar = org.fossify.calendar.mo.ChineseDates.showLunar(context)
        val ink = context.getColor(R.color.mo_main)
        p.textSize = 12f * density
        for (i in 0..6) {
            p.color = if (context.isWeekendIndex(i)) muted else ink
            val label = dayLetters[i].removePrefix("周").removePrefix("星期")
            canvas.drawText(label, horizontalOffset + (i + .5f) * dayWidth, weekDaysLetterHeight * .65f, p)
        }
        if (dayHeight <= 0) return
        for (row in 0 until rows) {
            val y = weekDaysLetterHeight + row * dayHeight
            p.color = rule
            p.strokeWidth = max(1f, .38f * density)
            canvas.drawLine(horizontalOffset.toFloat(), y, width.toFloat(), y, p)
            if (showWeekNumbers) {
                p.textSize = 11 * density
                p.color = muted
                days.getOrNull(row * 7 + 3)?.let { canvas.drawText(it.weekOfYear.toString(), horizontalOffset / 2f, y + dayHeight / 2, p) }
            }
            for (col in 0..6) {
                val d = days.getOrNull(row * 7 + col) ?: continue
                val x = horizontalOffset + dayWidth * (col + .5f)
                val chinese = org.fossify.calendar.mo.ChineseDates.get(context, d.code)
                val expanded = showLunar && dayHeight >= 36 * density
                val cy = y + dayHeight * if (expanded) .32f else .43f
                val selected = selectedDayCoords.x == col && selectedDayCoords.y == row
                val radius = min(min(dayWidth * .34f, dayHeight * if (expanded) .26f else .35f), 18 * density)
                if (selected) {
                    p.color = if (d.isToday) red else ink
                    canvas.drawCircle(x, cy, radius, p)
                }
                p.textSize = min(19 * density, radius * 1.23f)
                p.typeface = if (selected || d.isToday) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                p.color = when {
                    selected -> if (d.isToday) Color.WHITE else context.getColor(R.color.mo_background)
                    d.isToday -> red
                    !d.isThisMonth -> muted.adjustAlpha(.48f)
                    d.isWeekend -> if (highlightWeekends) weekendsTextColor else muted
                    else -> ink
                }
                canvas.drawText(d.value.toString(), x, cy - (p.ascent() + p.descent()) / 2, p)
                p.typeface = Typeface.DEFAULT
                if (expanded) {
                    p.textSize = min(11f * density, dayHeight * .215f)
                    p.color = when {
                        !d.isThisMonth -> muted.adjustAlpha(.48f)
                        chinese.festive -> red
                        else -> muted
                    }
                    canvas.drawText(chinese.short, x, y + dayHeight * .705f - (p.ascent() + p.descent()) / 2, p)
                }
                if (chinese.badge.isNotEmpty() && d.isThisMonth && dayWidth > 32f * density) {
                    p.textSize = min(9.5f * density, dayWidth * .18f)
                    p.color = if (chinese.badge == "班") context.getColor(R.color.mo_work) else red
                    canvas.drawText(chinese.badge, x + dayWidth * .372f, y + p.textSize * 1.14f, p)
                }
                val dots = d.dayEvents.filterNot { it.isTaskCompleted() || it.isEventCanceled() }.map { it.color }.distinct().take(3)
                val dotRadius = min(2.35f * density, dayHeight * .055f)
                dots.forEachIndexed { i, color ->
                    p.color = if (color == 0) muted else color
                    canvas.drawCircle(x + (i - (dots.size - 1) / 2f) * dotRadius * 2.8f, y + dayHeight * (if (expanded) .915f else .86f), dotRadius, p)
                }
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        measureDaySize(canvas)
        if (isMonthDayView && !isPrintVersion) return drawAgendaMonth(canvas)

        if (config.showGrid && !isMonthDayView) {
            drawGrid(canvas)
        }

        addWeekDayLetters(canvas)
        if (showWeekNumbers && days.isNotEmpty()) {
            addWeekNumbers(canvas)
        }

        if (dayHeight <= 0f || dayWidth <= 0f) return
        val density = resources.displayMetrics.density
        val numberSize = minOf(textPaint.textSize, dayWidth * .42f, dayHeight * .39f)
        val numberHeight = numberSize * 1.55f
        val lunar = !isMonthDayView && !isPrintVersion && ChineseDates.showLunar(context) &&
            dayHeight >= numberHeight + 29 * density
        val label = Paint(textPaint).apply {
            textSize = min(numberSize * .64f, dayWidth * .207f)
        }
        val labelHeight = if (lunar) max(label.fontSpacing, label.textSize * 1.25f) else 0f
        val headerHeight = numberHeight + labelHeight + density * 2
        var curId = 0
        for (y in 0 until ROW_COUNT) {
            for (x in 0 until COLUMN_COUNT) {
                val day = days.getOrNull(curId)
                if (day != null) {
                    val dayNumber = day.value.toString()
                    val textPaint = getTextPaint(day).apply { textSize = numberSize }
                    textPaint.getTextBounds(dayNumber, 0, dayNumber.length, dayTextRect)
                    val xPos = x * dayWidth + horizontalOffset
                    val yPos = y * dayHeight + weekDaysLetterHeight
                    val centerY = yPos + numberHeight / 2
                    val textY = centerY - (textPaint.ascent() + textPaint.descent()) / 2
                    val xPosCenter = xPos + dayWidth / 2

                    val isDaySelected = selectedDayCoords.x != -1 && x == selectedDayCoords.x && y == selectedDayCoords.y
                    if (isDaySelected) {
                        canvas.drawCircle(
                            xPosCenter,
                            centerY,
                            numberHeight * .47f,
                            circleStrokePaint
                        )
                        if (day.isToday) {
                            textPaint.color = textColor
                        }
                    } else if (day.isToday && !isPrintVersion) {
                        canvas.drawCircle(
                            xPosCenter,
                            centerY,
                            numberHeight * .47f,
                            getCirclePaint(day)
                        )
                    }

                    // mark days with a dot for each event
                    if (isMonthDayView && !isDaySelected && !day.isToday && day.dayEvents.isNotEmpty()) {
                        val height = dayTextRect.height() * 1.25f
                        val eventCount = day.dayEvents.size
                        val dotRadius = textPaint.textSize * 0.2f
                        val stepSize = dotRadius * 2.5f
                        val columnCount = EVENT_DOT_COLUMN_COUNT

                        val dayEventsSorted = day.dayEvents
                            .asSequence()
                            .sortedWith(
                                comparator = compareBy({ it.startTS }, { it.endTS }, { it.title })
                            )
                            .distinctBy { it.color }

                        var xDot: Float
                        var yDot = yPos + height + textPaint.textSize / 2
                        var indexInRow: Int

                        val dotCount = dayEventsSorted.count()
                        for ((index, event) in dayEventsSorted.withIndex()) {
                            indexInRow = index % columnCount
                            xDot = xPosCenter + stepSize * (indexInRow - (min(dotCount, columnCount)) / 2)
                            if (dotCount % 2 == 0) { // center even number of dots
                                xDot += stepSize / 2
                            }

                            if (index > 0 && indexInRow == 0) { // next row of dots
                                yDot += stepSize
                            }

                            // Always show a + sign if the event count exceeds columnCount.
                            if (eventCount - 1 != index && index >= columnCount * EVENT_DOT_ROW_COUNT - 1) {
                                plusTextPaint.textSize = stepSize * 1.5f
                                canvas.drawText("+", xDot, yDot + dotRadius * 1.2f, plusTextPaint)
                                break
                            } else {
                                val paint = eventDotPaint.apply { color = event.color }
                                canvas.drawCircle(xDot, yDot, dotRadius, paint)
                            }
                        }
                    }

                    canvas.drawText(dayNumber, xPosCenter, textY, textPaint)
                    if (!isMonthDayView && !isPrintVersion) {
                        val info = ChineseDates.get(context, day.code)
                        val caption = if (lunar) info.short + info.badge else info.badge
                        if (caption.isNotEmpty()) {
                            label.color = when {
                                info.badge == "班" -> context.getColor(R.color.mo_work)
                                info.festive || info.badge == "休" -> context.getColor(R.color.mo_red)
                                else -> context.getColor(R.color.mo_hint)
                            }
                            if (!day.isThisMonth) label.alpha = 120
                            // With lunar dates disabled, keep the work/rest marker beside the number.
                            val cx = if (lunar) xPosCenter else xPos + dayWidth * .87f
                            val cy = if (lunar) yPos + numberHeight + labelHeight / 2 else centerY
                            canvas.drawText(caption, cx, cy - (label.ascent() + label.descent()) / 2, label)
                        }
                    }
                }
                curId++
            }
        }
        if (!isMonthDayView) drawEvents(canvas, headerHeight)
    }

    private fun drawGrid(canvas: Canvas) {
        // vertical lines
        for (i in 0 until COLUMN_COUNT) {
            var lineX = i * dayWidth
            if (showWeekNumbers) {
                lineX += horizontalOffset
            }
            canvas.drawLine(lineX, 0f, lineX, canvas.height.toFloat(), gridPaint)
        }

        // horizontal lines
        canvas.drawLine(0f, 0f, canvas.width.toFloat(), 0f, gridPaint)
        for (i in 0 until ROW_COUNT) {
            canvas.drawLine(0f, i * dayHeight + weekDaysLetterHeight, canvas.width.toFloat(), i * dayHeight + weekDaysLetterHeight, gridPaint)
        }
        canvas.drawLine(0f, canvas.height.toFloat(), canvas.width.toFloat(), canvas.height.toFloat(), gridPaint)
    }

    private fun addWeekDayLetters(canvas: Canvas) {
        for (i in 0 until COLUMN_COUNT) {
            val xPos = horizontalOffset + (i + 1) * dayWidth - dayWidth / 2
            var weekDayLetterPaint = textPaint
            if (i == currDayOfWeek && !isPrintVersion) {
                weekDayLetterPaint = getColoredPaint(primaryColor)
            } else if (highlightWeekends && context.isWeekendIndex(i)) {
                weekDayLetterPaint = getColoredPaint(weekendsTextColor)
            }
            canvas.drawText(dayLetters[i], xPos, weekDaysLetterHeight * 0.7f, weekDayLetterPaint)
        }
    }

    private fun addWeekNumbers(canvas: Canvas) {
        val weekNumberPaint = Paint(textPaint)

        for (i in 0 until ROW_COUNT) {
            val weekDays = days.subList(i * 7, i * 7 + 7)
            weekNumberPaint.color = if (weekDays.any { it.isToday && !isPrintVersion }) primaryColor else textColor

            // fourth day of the week determines the week of the year number
            val weekOfYear = days.getOrNull(i * 7 + 3)?.weekOfYear ?: 1
            val id = "$weekOfYear:"
            val horizontalMarginFactor = 0.5f
            val xPos = horizontalOffset * horizontalMarginFactor
            val yPos = i * dayHeight + weekDaysLetterHeight
            canvas.drawText(id, xPos, yPos + textPaint.textSize, weekNumberPaint)
        }
    }

    private fun measureDaySize(canvas: Canvas) {
        dayWidth = (canvas.width - horizontalOffset) / 7f
        dayHeight = (canvas.height - weekDaysLetterHeight) / ROW_COUNT.toFloat()
    }

    private fun drawEvents(canvas: Canvas, header: Float) {
        if (segments.isEmpty()) return
        val density = resources.displayMetrics.density
        val available = dayHeight - header - density
        if (available <= 0) return
        val gap = max(1f, density)
        eventTitlePaint.textSize = minOf(eventTextSize, dayWidth * .265f, 14 * density)
        val lineHeight = max(eventTitlePaint.fontSpacing, eventTitlePaint.textSize * 1.16f) + gap
        val capacity = ((available + gap) / lineHeight).toInt()
        val hidden = IntArray(lines.size)
        for ((event, cells, line) in segments) {
            // Reserve the last visible slot for the count only on overflowing days.
            if (line >= capacity || (line == capacity - 1 && cells.any { lines[it] > capacity })) {
                for (cell in cells) hidden[cell]++
                continue
            }
            val left = horizontalOffset + cells.first % COLUMN_COUNT * dayWidth + smallPadding
            val right = horizontalOffset + (cells.last % COLUMN_COUNT + 1) * dayWidth - smallPadding
            val top = weekDaysLetterHeight + cells.first / COLUMN_COUNT * dayHeight + header + line * lineHeight
            bgRectF.set(left, top, right, top + lineHeight - gap)
            canvas.drawRoundRect(bgRectF, BG_CORNER_RADIUS, BG_CORNER_RADIUS, getEventBackgroundColor(event))

            val paint = getEventTitlePaint(event)
            val saved = canvas.save()
            canvas.clipRect(bgRectF)
            var x = left + smallPadding
            if (event.isTask) {
                val icon = resources.getColoredDrawableWithColor(R.drawable.ic_task_vector, paint.color).mutate()
                val size = paint.textSize.toInt()
                val y = (bgRectF.centerY() - size / 2f).toInt()
                icon.setBounds(x.toInt(), y, x.toInt() + size, y + size)
                icon.draw(canvas)
                x += size + smallPadding
            }
            val title = TextUtils.ellipsize(event.title, paint, max(0f, right - x - smallPadding), TextUtils.TruncateAt.END)
            canvas.drawText(title, 0, title.length, x, bgRectF.centerY() - (paint.ascent() + paint.descent()) / 2, paint)
            canvas.restoreToCount(saved)
        }
        val countPaint = Paint(eventTitlePaint).apply {
            color = textColor
            textAlign = Paint.Align.CENTER
            textSize = min(textSize * .88f, available * .75f)
        }
        for ((index, count) in hidden.withIndex()) {
            if (count == 0) continue
            val cx = horizontalOffset + (index % COLUMN_COUNT + .5f) * dayWidth
            val top = weekDaysLetterHeight + index / COLUMN_COUNT * dayHeight + header
            val cy = top + if (capacity == 0) available / 2 else (capacity - .5f) * lineHeight - gap / 2
            canvas.drawText("+$count", cx, cy - (countPaint.ascent() + countPaint.descent()) / 2, countPaint)
        }
    }

    private fun getTextPaint(startDay: DayMonthly): Paint {
        var paintColor = when {
            !isPrintVersion && startDay.isToday -> primaryColor.getContrastColor()
            highlightWeekends && startDay.isWeekend -> weekendsTextColor
            else -> textColor
        }

        if (!startDay.isThisMonth) {
            paintColor = paintColor.adjustAlpha(MEDIUM_ALPHA)
        }

        return getColoredPaint(paintColor)
    }

    private fun getColoredPaint(color: Int): Paint {
        val curPaint = Paint(textPaint)
        curPaint.color = color
        return curPaint
    }

    private fun getEventBackgroundColor(event: MonthViewEvent): Paint {
        var paintColor = event.color

        val adjustAlpha = when {
            event.isTask -> dimCompletedTasks && event.isTaskCompleted
            else -> dimPastEvents && event.isPastEvent && !isPrintVersion
        }

        if (adjustAlpha) {
            paintColor = paintColor.adjustAlpha(MEDIUM_ALPHA)
        }

        return getColoredPaint(paintColor)
    }

    private fun getEventTitlePaint(event: MonthViewEvent): TextPaint {
        var paintColor = event.color.getContrastColor()
        val adjustAlpha = when {
            event.isTask -> dimCompletedTasks && event.isTaskCompleted
            else -> dimPastEvents && event.isPastEvent && !isPrintVersion
        }

        if (adjustAlpha) {
            paintColor = paintColor.adjustAlpha(HIGHER_ALPHA)
        }

        val curPaint = TextPaint(eventTitlePaint)
        curPaint.color = paintColor
        curPaint.isStrikeThruText = event.shouldStrikeThrough()
        return curPaint
    }

    private fun getCirclePaint(day: DayMonthly): Paint {
        val curPaint = Paint(textPaint)
        var paintColor = primaryColor
        if (!day.isThisMonth) {
            paintColor = paintColor.adjustAlpha(MEDIUM_ALPHA)
        }
        curPaint.color = paintColor
        return curPaint
    }

    private fun initWeekDayLetters() {
        dayLetters = context.withFirstDayOfWeekToFront(
            context.resources.getStringArray(org.fossify.commons.R.array.week_days_short).toList()
        )
    }

    private fun setupCurrentDayOfWeekIndex() {
        if (days.firstOrNull { it.isToday && it.isThisMonth } == null) {
            currDayOfWeek = -1
            return
        }

        currDayOfWeek = context.getProperDayIndexInWeek(DateTime())
    }

    // take into account cases when an event starts on the previous screen, subtract those days
    private fun getEventLastingDaysCount(event: Event): Int {
        val startDateTime = Formatter.getDateTimeFromTS(event.startTS)
        val endDateTime = Formatter.getDateTimeFromTS(event.endTS)
        val code = days.first().code
        val screenStartDateTime = Formatter.getDateTimeFromCode(code).toLocalDate()
        var eventStartDateTime = Formatter.getDateTimeFromTS(startDateTime.seconds()).toLocalDate()
        val eventEndDateTime = Formatter.getDateTimeFromTS(endDateTime.seconds()).toLocalDate()
        val diff = Days.daysBetween(screenStartDateTime, eventStartDateTime).days
        if (diff < 0) {
            eventStartDateTime = screenStartDateTime
        }

        val isMidnight = Formatter.getDateTimeFromTS(endDateTime.seconds()) == Formatter.getDateTimeFromTS(endDateTime.seconds()).withTimeAtStartOfDay()
        val numDays = Days.daysBetween(eventStartDateTime, eventEndDateTime).days
        val daysCnt = if (numDays == 1 && isMidnight) 0 else numDays
        return daysCnt + 1
    }

    private fun isDayValid(event: Event, code: String): Boolean {
        val date = Formatter.getDateTimeFromCode(code)
        return event.startTS != event.endTS && Formatter.getDateTimeFromTS(event.endTS) == Formatter.getDateTimeFromTS(date.seconds()).withTimeAtStartOfDay()
    }

    fun togglePrintMode() {
        isPrintVersion = !isPrintVersion
        textColor = if (isPrintVersion) {
            resources.getColor(org.fossify.commons.R.color.theme_light_text_color, null)
        } else {
            context.getProperTextColor()
        }

        textPaint.color = textColor
        gridPaint.color = textColor.adjustAlpha(LOWER_ALPHA)
        invalidate()
        initWeekDayLetters()
    }

    fun updateCurrentlySelectedDay(x: Int, y: Int) {
        selectedDayCoords = Point(x, y)
        invalidate()
    }
}
