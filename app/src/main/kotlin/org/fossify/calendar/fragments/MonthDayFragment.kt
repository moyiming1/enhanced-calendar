package org.fossify.calendar.fragments

import android.content.Context
import android.content.res.Resources
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import org.fossify.calendar.activities.MainActivity
import org.fossify.calendar.activities.SimpleActivity
import org.fossify.calendar.adapters.EventListAdapter
import org.fossify.calendar.databinding.FragmentMonthDayBinding
import org.fossify.calendar.extensions.*
import org.fossify.calendar.helpers.Config
import org.fossify.calendar.helpers.DAY_CODE
import org.fossify.calendar.helpers.EVENT_OCCURRENCE_TS
import org.fossify.calendar.helpers.EVENT_ID
import org.fossify.calendar.helpers.Formatter
import org.fossify.calendar.helpers.Formatter.YEAR_PATTERN
import org.fossify.calendar.helpers.MonthlyCalendarImpl
import org.fossify.calendar.interfaces.MonthlyCalendar
import org.fossify.calendar.interfaces.NavigationListener
import org.fossify.calendar.models.DayMonthly
import org.fossify.calendar.models.Event
import org.fossify.calendar.models.ListEvent
import org.fossify.calendar.models.ListSectionDay
import org.fossify.commons.extensions.areSystemAnimationsEnabled
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.joda.time.DateTime

class MonthDayFragment : Fragment(), MonthlyCalendar, RefreshRecyclerViewListener {
    private var mShowWeekNumbers = false
    private var mDayCode = ""
    private var mSelectedDayCode = ""
    private var monthAgenda = false
    private var scrollToReminder = false
    private var mPackageName = ""
    private var mLastHash = 0L
    private var mCalendar: MonthlyCalendarImpl? = null
    private var mListEvents = ArrayList<Event>()

    var listener: NavigationListener? = null

    private lateinit var mRes: Resources
    private lateinit var binding: FragmentMonthDayBinding
    private lateinit var mConfig: Config

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        binding = FragmentMonthDayBinding.inflate(inflater, container, false)
        mRes = resources
        mPackageName = requireActivity().packageName
        mDayCode = requireArguments().getString(DAY_CODE)!!

        val shownMonthDateTime = Formatter.getDateTimeFromCode(mDayCode)
        mSelectedDayCode = savedInstanceState?.getString("selection") ?: mDayCode
        monthAgenda = savedInstanceState?.getBoolean("monthAgenda") ?: requireArguments().containsKey(EVENT_OCCURRENCE_TS)
        scrollToReminder = monthAgenda && savedInstanceState == null
        binding.moMonthTitle.text = shownMonthDateTime.monthOfYear.toString() + "月"
        binding.moMonthTitle.setOnClickListener { (activity as? MainActivity)?.showGoToDateDialog() }
        binding.monthDaySelectedDayLabel.apply {
            text = getMonthLabel(shownMonthDateTime)
            setOnClickListener {
                (activity as MainActivity).showGoToDateDialog()
            }
        }

        mConfig = requireContext().config
        storeStateVariables()
        setupButtons()
        mCalendar = MonthlyCalendarImpl(this, requireContext())
        return binding.root
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("selection", mSelectedDayCode)
        outState.putBoolean("monthAgenda", monthAgenda)
    }

    override fun onPause() {
        super.onPause()
        storeStateVariables()
    }

    override fun onResume() {
        super.onResume()
        if (mConfig.showWeekNumbers != mShowWeekNumbers) {
            mLastHash = -1L
        }

        mCalendar!!.apply {
            mTargetDate = Formatter.getDateTimeFromCode(mDayCode).withDayOfMonth(1)
            getDays(false)    // prefill the screen asap, even if without events
        }

        storeStateVariables()
        updateCalendar()
    }

    private fun storeStateVariables() {
        mConfig.apply {
            mShowWeekNumbers = showWeekNumbers
        }
    }

    fun updateCalendar() {
        mCalendar?.updateMonthlyCalendar(Formatter.getDateTimeFromCode(mDayCode))
    }

    override fun updateMonthlyCalendar(context: Context, month: String, days: ArrayList<DayMonthly>, checkedEvents: Boolean, currTargetDate: DateTime) {
        val newHash = month.hashCode() + days.hashCode().toLong()
        if ((mLastHash != 0L && !checkedEvents) || mLastHash == newHash) {
            return
        }

        mLastHash = newHash

        activity?.runOnUiThread {
            if (!isAdded || view == null) return@runOnUiThread
            binding.monthDayViewWrapper.selectedCode = mSelectedDayCode
            binding.monthDayViewWrapper.updateDays(days, false) {
                if (!it.isThisMonth) {
                    (activity as? MainActivity)?.showMonthDay(it.code)
                    return@updateDays
                }
                binding.monthDayViewWrapper.selectedCode = it.code
                mSelectedDayCode = it.code
                monthAgenda = false
                scrollToReminder = false
                updateVisibleEvents()
            }
        }

        refreshItems()
    }

    private fun updateVisibleEvents() {
        if (!isAdded || view == null) {
            return
        }

        // Keep the grid highlight while showing the reminder's whole month below it.
        val grouped = monthAgenda || mSelectedDayCode.isEmpty()
        val selected = Formatter.getDateTimeFromCode(mSelectedDayCode.ifEmpty { mDayCode }).toLocalDate()
        val from = if (grouped) selected.withDayOfMonth(1) else selected
        val until = if (grouped) from.plusMonths(1) else from.plusDays(1)
        val filtered = mListEvents.filter {
            val end = if (!it.getIsAllDay() && it.endTS > it.startTS) it.endTS - 1 else it.endTS
            Formatter.getDateFromTS(it.startTS) < until && Formatter.getDateFromTS(end) >= from
        }

        val listItems = requireActivity().getEventListItems(filtered, grouped, false)
        if (grouped) {
            binding.monthDaySelectedDayLabel.text = "${selected.monthOfYear}月日程"
            binding.monthDayLunar.visibility = View.GONE
            listItems.forEachIndexed { index, item ->
                if (item is ListSectionDay) {
                    val day = Formatter.getDateTimeFromCode(item.code)
                    listItems[index] = item.copy(title = day.toString("M月d日  EEEE", java.util.Locale.CHINA))
                }
            }
        } else {
            val d = Formatter.getDateTimeFromCode(mSelectedDayCode)
            val info = org.fossify.calendar.mo.ChineseDates.get(requireContext(), mSelectedDayCode)
            val lunar = org.fossify.calendar.mo.ChineseDates.showLunar(requireContext())
            binding.monthDayLunar.apply {
                text = if (lunar) info.detail else info.holiday
                visibility = if (text.isNullOrBlank()) android.view.View.GONE else android.view.View.VISIBLE
            }
            binding.monthDaySelectedDayLabel.text = (if (mSelectedDayCode == Formatter.getTodayCode()) "今天  " else "") +
                d.monthOfYear + "月" + d.dayOfMonth + "日  星期" + "一二三四五六日"[d.dayOfWeek - 1]
        }

        activity?.runOnUiThread {
            if (activity != null) {
                binding.monthDayEventsList.beVisibleIf(listItems.isNotEmpty())
                binding.monthDayNoEventsPlaceholder.beVisibleIf(listItems.isEmpty())

                val currAdapter = binding.monthDayEventsList.adapter
                if (currAdapter == null) {
                    EventListAdapter(activity as SimpleActivity, listItems, true, this, binding.monthDayEventsList) {
                        if (it is ListEvent) {
                            activity?.editEvent(it)
                        }
                    }.apply {
                        binding.monthDayEventsList.adapter = this
                    }

                    if (requireContext().areSystemAnimationsEnabled) {
                        binding.monthDayEventsList.scheduleLayoutAnimation()
                    }
                } else {
                    (currAdapter as EventListAdapter).updateListItems(listItems)
                }
                if (scrollToReminder && listItems.isNotEmpty()) {
                    val occurrence = requireArguments().getLong(EVENT_OCCURRENCE_TS)
                    val section = listItems.indexOfFirst { it is ListSectionDay && it.code == mDayCode }
                    val targetId = requireArguments().getLong(EVENT_ID)
                    val row = listItems.indexOfFirst {
                        it is ListEvent && it.startTS == occurrence && (targetId == 0L || targetId == it.id)
                    }
                    val target = if (section >= 0 && row <= section + 1) section else row
                    if (target >= 0) {
                        val manager = binding.monthDayEventsList.layoutManager as? LinearLayoutManager
                        manager?.scrollToPositionWithOffset(target, 0)
                        scrollToReminder = false
                    }
                }
                updateCalendar()
            }
        }
    }

    private fun setupButtons() {
        val textColor = requireContext().getProperTextColor()
        binding.apply {
            monthDaySelectedDayLabel.setTextColor(textColor)
            monthDayNoEventsPlaceholder.setTextColor(requireContext().getColor(org.fossify.calendar.R.color.mo_hint))
        }
    }

    fun printCurrentView() {}

    fun getNewEventDayCode() = mSelectedDayCode.ifEmpty { null }

    private fun getMonthLabel(shownMonthDateTime: DateTime): String {
        var month = Formatter.getMonthName(requireActivity(), shownMonthDateTime.monthOfYear)
        val targetYear = shownMonthDateTime.toString(YEAR_PATTERN)
        if (targetYear != DateTime().toString(YEAR_PATTERN)) {
            month += " $targetYear"
        }
        return month
    }

    override fun refreshItems() {
        val startDateTime = Formatter.getLocalDateTimeFromCode(mDayCode).withDayOfMonth(1).minusWeeks(1)
        val endDateTime = startDateTime.plusWeeks(7)
        activity?.eventsHelper?.getEvents(startDateTime.seconds(), endDateTime.seconds()) { events ->
            mListEvents = events
            activity?.runOnUiThread {
                updateVisibleEvents()
            }
        }
    }
}
