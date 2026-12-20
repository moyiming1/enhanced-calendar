package org.fossify.calendar.fragments

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.DatePicker
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.viewpager.widget.ViewPager
import androidx.core.view.doOnLayout
import org.fossify.calendar.R
import kotlin.math.ceil
import kotlin.math.roundToInt
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.adapters.MyWeekPagerAdapter
import org.fossify.calendar.databinding.FragmentWeekHolderBinding
import org.fossify.calendar.databinding.WeeklyViewHourTextviewBinding
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.Formatter
import org.fossify.calendar.helpers.WEEKLY_VIEW
import org.fossify.calendar.helpers.WEEK_START_DATE_TIME
import org.fossify.calendar.interfaces.WeekFragmentListener
import org.fossify.calendar.views.MyScrollView
import org.fossify.commons.extensions.*
import org.fossify.commons.helpers.WEEK_SECONDS
import org.fossify.commons.views.MyViewPager
import org.joda.time.DateTime

class WeekFragmentsHolder : MyFragmentHolder(), WeekFragmentListener {
    private val PREFILLED_WEEKS = 151
    private val MAX_SEEKBAR_VALUE = 14

    private lateinit var binding: FragmentWeekHolderBinding
    private lateinit var viewPager: MyViewPager
    private var defaultWeeklyPage = 0
    private var thisWeekTS = 0L
    private var currentWeekTS = 0L
    private var isGoToTodayVisible = false
    private var weekScrollY = 0
    private var rowHeight = 0
    private var defaultHeight = 0
    private var startHeight = 0
    private var anchorHour = 0f
    private var zoomTop = 0
    private var zoomViewport = 0
    private var zoomChanged = false

    override val viewType = WEEKLY_VIEW

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dateTimeString = arguments?.getString(WEEK_START_DATE_TIME) ?: return
        currentWeekTS = (DateTime.parse(dateTimeString) ?: DateTime()).seconds()
        updateThisWeekTS()
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val textColor = requireContext().getProperTextColor()
        binding = FragmentWeekHolderBinding.inflate(inflater, container, false)
        binding.root.background = ColorDrawable(requireContext().getProperBackgroundColor())
        binding.weekViewMonthLabel.setTextColor(textColor)
        binding.weekViewWeekNumber.setTextColor(textColor)

        // Scope the density to this visit. Paging through weeks reuses this holder.
        defaultHeight = resources.getDimensionPixelSize(R.dimen.weekly_view_row_height)
        rowHeight = defaultHeight
        weekScrollY = rowHeight * requireContext().config.startWeeklyAt
        binding.weekViewHoursHolder.setPadding(0, 0, 0, rowHeight)
        binding.root.beginZoom = ::beginZoom
        binding.root.zoom = ::zoom
        binding.root.finishZoom = ::finishZoom

        viewPager = binding.weekViewViewPager
        setupFragment()
        return binding.root
    }

    override fun onResume() {
        super.onResume()
        if (rowHeight != defaultHeight) {
            val top = (weekScrollY.toFloat() / rowHeight * defaultHeight).roundToInt()
            resizeHours(defaultHeight, top)
            finishZoom()
        }
        context?.config?.allowCustomizeDayCount?.let { allow ->
            binding.weekViewDaysCount.beVisibleIf(allow)
            binding.weekViewSeekbar.beVisibleIf(allow)
        }
        setupSeekbar()
    }

    private fun setupFragment() {
        addHours()
        setupWeeklyViewPager()

        binding.weekViewHoursScrollview.setOnTouchListener { _, _ -> true }

        binding.weekViewSeekbar.apply {
            progress = context?.config?.weeklyViewDays ?: 7
            max = MAX_SEEKBAR_VALUE

            onSeekBarChangeListener {
                if (it == 0) {
                    progress = 1
                }

                updateWeeklyViewDays(progress)
            }
        }

        setupWeeklyActionbarTitle(currentWeekTS)
    }

    private fun setupWeeklyViewPager() {
        val weekTSs = getWeekTimestamps(currentWeekTS)
        val weeklyAdapter = MyWeekPagerAdapter(childFragmentManager, weekTSs, this)

        defaultWeeklyPage = weekTSs.size / 2

        viewPager.apply {
            clearOnPageChangeListeners()
            adapter = weeklyAdapter
            addOnPageChangeListener(object : ViewPager.OnPageChangeListener {
                override fun onPageScrollStateChanged(state: Int) {}

                override fun onPageScrolled(position: Int, positionOffset: Float, positionOffsetPixels: Int) {}

                override fun onPageSelected(position: Int) {
                    currentWeekTS = weekTSs[position]
                    val shouldGoToTodayBeVisible = shouldGoToTodayBeVisible()
                    if (isGoToTodayVisible != shouldGoToTodayBeVisible) {
                        (activity as? MainActivity)?.toggleGoToTodayVisibility(shouldGoToTodayBeVisible)
                        isGoToTodayVisible = shouldGoToTodayBeVisible
                    }

                    setupWeeklyActionbarTitle(weekTSs[position])
                }
            })
            currentItem = defaultWeeklyPage
        }

        binding.weekViewHoursScrollview.setOnScrollviewListener(object : MyScrollView.ScrollViewListener {
            override fun onScrollChanged(scrollView: MyScrollView, x: Int, y: Int, oldx: Int, oldy: Int) {
                weekScrollY = y
                weeklyAdapter.updateScrollY(viewPager.currentItem, y)
            }
        })
    }

    private fun addHours(textColor: Int = requireContext().getProperTextColor()) {
        val itemHeight = rowHeight
        binding.weekViewHoursHolder.removeAllViews()
        val hourDateTime = DateTime().withDate(2000, 1, 1).withTime(0, 0, 0, 0)
        for (i in 1..23) {
            val formattedHours = Formatter.getTime(requireContext(), hourDateTime.withHourOfDay(i))
            WeeklyViewHourTextviewBinding.inflate(layoutInflater).root.apply {
                text = formattedHours
                setTextColor(textColor)
                height = itemHeight
                binding.weekViewHoursHolder.addView(this)
            }
        }
    }

    private fun getWeekTimestamps(targetSeconds: Long): List<Long> {
        val weekTSs = ArrayList<Long>(PREFILLED_WEEKS)
        val dateTime = Formatter.getDateTimeFromTS(targetSeconds)
        val shownWeekDays = requireContext().config.weeklyViewDays
        var currentWeek = dateTime.minusDays(PREFILLED_WEEKS / 2 * shownWeekDays)
        for (i in 0 until PREFILLED_WEEKS) {
            weekTSs.add(currentWeek.seconds())
            currentWeek = currentWeek.plusDays(shownWeekDays)
        }
        return weekTSs
    }

    private fun setupWeeklyActionbarTitle(timestamp: Long) {
        val startDateTime = Formatter.getDateTimeFromTS(timestamp)
        val month = Formatter.getShortMonthName(requireContext(), startDateTime.monthOfYear)
        binding.weekViewMonthLabel.text = month
        val weekNumber = startDateTime.plusDays(3).weekOfWeekyear
        binding.weekViewWeekNumber.text = "${getString(org.fossify.commons.R.string.week_number_short)} $weekNumber"
    }

    override fun goToToday() {
        currentWeekTS = thisWeekTS
        setupFragment()
    }

    override fun showGoToDateDialog() {
        if (activity == null) {
            return
        }

        val datePicker = getDatePickerView()
        val dateTime = getCurrentDate()!!
        datePicker.init(dateTime.year, dateTime.monthOfYear - 1, dateTime.dayOfMonth, null)

        activity?.getAlertDialogBuilder()!!
            .setNegativeButton(org.fossify.commons.R.string.cancel, null)
            .setPositiveButton(org.fossify.commons.R.string.ok) { _, _ -> dateSelected(dateTime, datePicker) }
            .apply {
                activity?.setupDialogStuff(datePicker, this)
            }
    }

    private fun dateSelected(dateTime: DateTime, datePicker: DatePicker) {
        val month = datePicker.month + 1
        val year = datePicker.year
        val day = datePicker.dayOfMonth
        val newDateTime = dateTime.withDate(year, month, day)
        currentWeekTS = requireContext().getFirstDayOfWeekDt(newDateTime).seconds()
        setupFragment()
    }

    private fun setupSeekbar() {
        if (context?.config?.allowCustomizeDayCount != true) {
            return
        }

        // avoid seekbar width changing if the days count changes to 1, 10 etc
        binding.weekViewDaysCount.onGlobalLayout {
            if (binding.weekViewSeekbar.width != 0) {
                binding.weekViewSeekbar.layoutParams.width = binding.weekViewSeekbar.width
            }
            (binding.weekViewSeekbar.layoutParams as RelativeLayout.LayoutParams).removeRule(RelativeLayout.START_OF)
        }

        updateDaysCount(context?.config?.weeklyViewDays ?: 7)
        binding.weekViewDaysCount.setTextColor(requireContext().getProperTextColor())
    }

    private fun updateWeeklyViewDays(days: Int) {
        requireContext().config.weeklyViewDays = days
        updateThisWeekTS()
        updateCurrentWeekTS()
        updateDaysCount(days)
        setupWeeklyViewPager()
    }

    private fun updateDaysCount(cnt: Int) {
        binding.weekViewDaysCount.text = requireContext().resources.getQuantityString(org.fossify.commons.R.plurals.days, cnt, cnt)
    }

    private fun updateThisWeekTS() {
        thisWeekTS = DateTime.parse(requireContext().getFirstDayOfWeek(DateTime())).seconds()
    }

    private fun updateCurrentWeekTS() {
        currentWeekTS = DateTime.parse(requireContext().getFirstDayOfWeek(DateTime(currentWeekTS * 1000))).seconds()
    }

    override fun refreshEvents() {
        (viewPager.adapter as? MyWeekPagerAdapter)?.updateCalendars(viewPager.currentItem)
    }

    override fun shouldGoToTodayBeVisible() = currentWeekTS != thisWeekTS

    override fun getNewEventDayCode(): String {
        val currentTS = System.currentTimeMillis() / 1000
        return if (currentTS > currentWeekTS && currentTS < currentWeekTS + WEEK_SECONDS) {
            Formatter.getTodayCode()
        } else {
            Formatter.getDayCodeFromTS(currentWeekTS)
        }
    }

    override fun scrollTo(y: Int) {
        binding.weekViewHoursScrollview.scrollY = y
        weekScrollY = y
    }

    override fun updateHoursTopMargin(margin: Int) {
        binding.apply {
            if (weekViewHoursDivider.layoutParams.height == margin) return
            weekViewHoursDivider.layoutParams.height = margin
            weekViewHoursScrollview.requestLayout()
            weekViewHoursScrollview.onGlobalLayout {
                weekViewHoursScrollview.scrollY = weekScrollY
            }
        }
    }

    override fun getCurrScrollY() = weekScrollY

    override fun getCurrRowHeight() = rowHeight

    private fun beginZoom(focusY: Float): Boolean {
        zoomTop = binding.weekViewHoursDivider.height
        zoomViewport = viewPager.height - zoomTop
        if (zoomViewport <= 0 || focusY < zoomTop || focusY >= viewPager.height) return false
        startHeight = rowHeight
        anchorHour = (weekScrollY + focusY - zoomTop) / rowHeight
        return true
    }

    private fun zoom(factor: Float, focusY: Float) {
        val minimum = maxOf(ceil(zoomViewport / 24f).toInt(), (defaultHeight * .35f).roundToInt())
        val next = (startHeight * factor).roundToInt().coerceIn(minimum, maxOf(minimum, defaultHeight * 4))
        if (next == rowHeight) return
        val target = (anchorHour * next - (focusY - zoomTop)).roundToInt()
        resizeHours(next, target.coerceIn(0, next * 24 - zoomViewport))
    }

    private fun resizeHours(height: Int, y: Int) {
        rowHeight = height
        weekScrollY = y
        zoomChanged = true
        val column = binding.weekViewHoursHolder
        for (i in 0 until column.childCount) {
            (column.getChildAt(i) as TextView).height = height
        }
        column.setPadding(0, 0, 0, height)
        (viewPager.adapter as? MyWeekPagerAdapter)?.resizeHours(height, y)
        binding.weekViewHoursScrollview.doOnLayout { it.scrollY = y }
    }

    private fun finishZoom() {
        if (!zoomChanged) return
        zoomChanged = false
        (viewPager.adapter as? MyWeekPagerAdapter)?.finishZoom()
    }

    override fun printView() {
        val lightTextColor = resources.getColor(org.fossify.commons.R.color.theme_light_text_color)
        binding.apply {
            weekViewDaysCountDivider.beGone()
            weekViewSeekbar.beGone()
            weekViewDaysCount.beGone()
            addHours(lightTextColor)
            weekViewWeekNumber.setTextColor(lightTextColor)
            weekViewMonthLabel.setTextColor(lightTextColor)
            root.background = ColorDrawable(Color.WHITE)
            (viewPager.adapter as? MyWeekPagerAdapter)?.togglePrintMode(viewPager.currentItem)

            Handler().postDelayed({
                requireContext().printBitmap(binding.weekViewHolder.getViewBitmap())

                Handler().postDelayed({
                    weekViewDaysCountDivider.beVisible()
                    weekViewSeekbar.beVisible()
                    weekViewDaysCount.beVisible()
                    weekViewWeekNumber.setTextColor(requireContext().getProperTextColor())
                    weekViewMonthLabel.setTextColor(requireContext().getProperTextColor())
                    addHours()
                    root.background = ColorDrawable(requireContext().getProperBackgroundColor())
                    (viewPager.adapter as? MyWeekPagerAdapter)?.togglePrintMode(viewPager.currentItem)
                }, 1000)
            }, 1000)
        }
    }

    override fun getCurrentDate(): DateTime? {
        return if (currentWeekTS != 0L) {
            Formatter.getDateTimeFromTS(currentWeekTS)
        } else {
            null
        }
    }
}
