package org.fossify.calendar.activities

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.graphics.drawable.Icon
import android.graphics.drawable.LayerDrawable
import android.os.Bundle
import android.view.MenuItem
import android.widget.Toast
import androidx.core.graphics.drawable.toDrawable
import androidx.fragment.app.FragmentManager
import org.fossify.calendar.R
import org.fossify.calendar.adapters.EventListAdapter
import org.fossify.calendar.adapters.QuickFilterCalendarAdapter
import org.fossify.calendar.mo.OPEN_MONTH_AGENDA
import org.fossify.calendar.mo.account
import org.fossify.calendar.mo.hasCloudAccounts
import org.fossify.calendar.mo.choiceSheet
import org.fossify.calendar.databinding.ActivityMainBinding
import org.fossify.calendar.dialogs.ManageHolidaysDialog
import org.fossify.calendar.dialogs.SelectCalendarsDialog
import org.fossify.calendar.extensions.addImportIdsToTasks
import org.fossify.calendar.extensions.calDAVHelper
import org.fossify.calendar.extensions.config
import org.fossify.calendar.extensions.eventsDB
import org.fossify.calendar.extensions.eventsHelper
import org.fossify.calendar.extensions.getEventListItems
import org.fossify.calendar.extensions.getFirstDayOfWeek
import org.fossify.calendar.extensions.launchNewEventIntent
import org.fossify.calendar.extensions.launchNewTaskIntent
import org.fossify.calendar.extensions.seconds
import org.fossify.calendar.extensions.tryImportEventsFromFile
import org.fossify.calendar.extensions.updateWidgets
import org.fossify.calendar.fragments.DayFragmentsHolder
import org.fossify.calendar.fragments.EventListFragment
import org.fossify.calendar.fragments.MonthDayFragmentsHolder
import org.fossify.calendar.fragments.MonthFragmentsHolder
import org.fossify.calendar.fragments.MyFragmentHolder
import org.fossify.calendar.fragments.WeekFragmentsHolder
import org.fossify.calendar.fragments.YearFragmentsHolder
import org.fossify.calendar.helpers.DAILY_VIEW
import org.fossify.calendar.helpers.DAY_CODE
import org.fossify.calendar.helpers.EVENTS_LIST_VIEW
import org.fossify.calendar.helpers.EVENT_ID
import org.fossify.calendar.helpers.EVENT_OCCURRENCE_TS
import org.fossify.calendar.helpers.FETCH_INTERVAL
import org.fossify.calendar.helpers.Formatter
import org.fossify.calendar.helpers.Formatter.DAYCODE_PATTERN
import org.fossify.calendar.helpers.HolidayHelper
import org.fossify.calendar.helpers.INITIAL_EVENTS
import org.fossify.calendar.helpers.IS_TASK
import org.fossify.calendar.helpers.IcsImporter.ImportResult
import org.fossify.calendar.helpers.LAST_VIEW
import org.fossify.calendar.helpers.MAX_SEARCH_YEAR
import org.fossify.calendar.helpers.MIN_EVENTS_TRESHOLD
import org.fossify.calendar.helpers.MONTHLY_DAILY_VIEW
import org.fossify.calendar.helpers.MONTHLY_VIEW
import org.fossify.calendar.helpers.SHORTCUT_NEW_EVENT
import org.fossify.calendar.helpers.SHORTCUT_NEW_TASK
import org.fossify.calendar.helpers.UPDATE_BOTTOM
import org.fossify.calendar.helpers.UPDATE_TOP
import org.fossify.calendar.helpers.VIEW_TO_OPEN
import org.fossify.calendar.helpers.WEEKLY_VIEW
import org.fossify.calendar.helpers.WEEK_START_DATE_TIME
import org.fossify.calendar.helpers.YEAR
import org.fossify.calendar.helpers.YEARLY_VIEW
import org.fossify.calendar.helpers.YEAR_TO_OPEN
import org.fossify.calendar.helpers.getActivityToOpen
import org.fossify.calendar.jobs.CalDAVUpdateListener
import org.fossify.calendar.models.Event
import org.fossify.calendar.models.ListEvent
import org.fossify.calendar.models.ListItem
import org.fossify.calendar.models.ListSectionDay
import org.fossify.commons.dialogs.ConfirmationDialog
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.areDigitsOnly
import org.fossify.commons.extensions.beGone
import org.fossify.commons.extensions.beVisible
import org.fossify.commons.extensions.beVisibleIf
import org.fossify.commons.extensions.convertToBitmap
import org.fossify.commons.extensions.fadeIn
import org.fossify.commons.extensions.fadeOut
import org.fossify.commons.extensions.getProperBackgroundColor
import org.fossify.commons.extensions.getProperPrimaryColor
import org.fossify.commons.extensions.getProperTextColor
import org.fossify.commons.extensions.hasPermission
import org.fossify.commons.extensions.hideKeyboard
import org.fossify.commons.extensions.isGone
import org.fossify.commons.extensions.isVisible
import org.fossify.commons.extensions.shortcutManager
import org.fossify.commons.extensions.toast
import org.fossify.commons.extensions.updateTextColors
import org.fossify.commons.extensions.viewBinding
import org.fossify.commons.helpers.PERMISSION_READ_CALENDAR
import org.fossify.commons.helpers.PERMISSION_WRITE_CALENDAR
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.commons.helpers.isNougatMR1Plus
import org.fossify.commons.interfaces.RefreshRecyclerViewListener
import org.fossify.commons.models.RadioItem
import org.fossify.commons.views.MyLinearLayoutManager
import org.fossify.commons.views.MyRecyclerView
import org.joda.time.DateTime

class MainActivity : SimpleActivity(), RefreshRecyclerViewListener {
    override var isSearchBarEnabled = true

    private var mShouldFilterBeVisible = false
    private var mLatestSearchQuery = ""
    private var shouldGoToTodayBeVisible = false
    private var goToTodayButton: MenuItem? = null
    private var updatingHolidays = false

    private var mStoredTextColor = 0
    private var mStoredBackgroundColor = 0
    private var mStoredPrimaryColor = 0
    private var mStoredDayCode = ""
    private var mStoredFirstDayOfWeek = 0
    private var mStoredMidnightSpan = true
    private var mStoredUse24HourFormat = false
    private var mStoredDimPastEvents = true
    private var mStoredDimCompletedTasks = true
    private var mStoredHighlightWeekends = false
    private var mStoredStartWeekWithCurrentDay = false
    private var mStoredHighlightWeekendsColor = 0

    // search results have endless scrolling, so reaching the top/bottom fetches further results
    private var minFetchedSearchTS = 0L
    private var maxFetchedSearchTS = 0L
    private var searchResultEvents = ArrayList<Event>()
    private var bottomItemAtRefresh: ListItem? = null

    private val binding by viewBinding(ActivityMainBinding::inflate)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        config.migrateMonthView()
        setContentView(binding.root)
        setupOptionsMenu()
        installNavigation()
        val sync = org.fossify.calendar.mo.SyncButton(this, navigation) {
            binding.swipeRefreshLayout.isRefreshing = false
            refreshViewPager()
        }
        binding.swipeRefreshLayout.setOnRefreshListener { sync.start() }
        refreshMenuItems()
        setupEdgeToEdge(
            padBottomImeAndSystem = listOf(binding.searchHolder, binding.moFooter),
        )

        config.initializeHolidayManagementNotice(org.fossify.calendar.BuildConfig.VERSION_CODE)
        storeStateVariables()

        if (!hasPermission(PERMISSION_WRITE_CALENDAR) || !hasPermission(PERMISSION_READ_CALENDAR)) {
            config.caldavSync = false
        }

        if (config.caldavSync) {
            syncCalDAVCalendars { updateCalDAVEvents() }
        }

        checkIsViewIntent()

        if (!checkIsOpenIntent() && savedInstanceState == null) {
            updateViewPager()
        }

        if (supportFragmentManager.backStackEntryCount > 0) {
            showBackNavigationArrow()
        }

        checkAppOnSDCard()

        refreshHolidays()

        addImportIdsToTasks {
            refreshViewPager()
        }

        maybeRequestExactAlarmPermission()
    }

    private val syncListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "last") refreshViewPager()
    }

    private var monthDisplay: String? = null

    override fun onResume() {
        account.registerOnSharedPreferenceChangeListener(syncListener)
        super.onResume()
        org.fossify.calendar.mo.LauncherIcons.reconcile(this)
        org.fossify.calendar.mo.SyncPlan.verify(this)
        org.fossify.calendar.mo.SyncWorker.request(this, foreground = true)
        if (org.fossify.calendar.mo.VoiceUpload.source(this) >= 0) org.fossify.calendar.jobs.PhoneChanges.signal(this, quick = true)
        val display = org.fossify.calendar.mo.ChineseDates.displayState(this)
        if (monthDisplay != null && monthDisplay != display) updateViewPager(getDateCodeToDisplay(config.storedView))
        monthDisplay = display
        if (mStoredTextColor != getProperTextColor() || mStoredBackgroundColor != getProperBackgroundColor() || mStoredPrimaryColor != getProperPrimaryColor()
            || mStoredDayCode != Formatter.getTodayCode() || mStoredDimPastEvents != config.dimPastEvents || mStoredDimCompletedTasks != config.dimCompletedTasks
            || mStoredHighlightWeekends != config.highlightWeekends || mStoredHighlightWeekendsColor != config.highlightWeekendsColor
        ) {
            updateViewPager()
        }

        eventsHelper.getCalendars(this, false) {
            val newShouldFilterBeVisible = it.size > 1 || config.displayCalendars.isEmpty()
            if (newShouldFilterBeVisible != mShouldFilterBeVisible) {
                mShouldFilterBeVisible = newShouldFilterBeVisible
                refreshMenuItems()
            }
        }

        if (config.storedView == WEEKLY_VIEW) {
            if (mStoredFirstDayOfWeek != config.firstDayOfWeek || mStoredUse24HourFormat != config.use24HourFormat
                || mStoredMidnightSpan != config.showMidnightSpanningEventsAtTop || mStoredStartWeekWithCurrentDay != config.startWeekWithCurrentDay
            ) {
                updateViewPager()
            }
        }

        binding.apply {
            mainMenu.updateColors()
            mainMenu.setBackgroundColor(getColor(R.color.mo_background))
            refreshNavigation()
            storeStateVariables()
            updateWidgets()
            updateTextColors(calendarCoordinator)
            searchHolder.background = getProperBackgroundColor().toDrawable()
            checkSwipeRefreshAvailability()
            checkShortcuts()

            if (!mainMenu.isSearchOpen) {
                refreshMenuItems()
            }
        }

        setupQuickFilter()

        CalDAVUpdateListener.ensureScheduled(this)
        if (config.caldavSync && org.fossify.calendar.mo.PhoneCalendars.allowed(this)) {
            contentResolver.registerContentObserver(android.provider.CalendarContract.CONTENT_URI, true, phoneObserver)
            updateCalDAVEvents()
        }
    }

    private val phoneHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val phoneObserver = object : android.database.ContentObserver(phoneHandler) {
        override fun onChange(selfChange: Boolean) {
            phoneHandler.removeCallbacksAndMessages(null)
            phoneHandler.postDelayed({ updateCalDAVEvents() }, 700)
        }
    }

    override fun onPause() {
        contentResolver.unregisterContentObserver(phoneObserver)
        phoneHandler.removeCallbacksAndMessages(null)
        account.unregisterOnSharedPreferenceChangeListener(syncListener)
        super.onPause()
        storeStateVariables()
    }

    fun refreshMenuItems() {
        shouldGoToTodayBeVisible =
            getCurrentFragment()?.shouldGoToTodayBeVisible() ?: false
        binding.mainMenu.requireToolbar().menu.apply {
            goToTodayButton = findItem(R.id.go_to_today)
            findItem(R.id.print).isVisible = config.storedView != MONTHLY_DAILY_VIEW
            findItem(R.id.filter).isVisible = mShouldFilterBeVisible
            findItem(R.id.go_to_today).isVisible =
                shouldGoToTodayBeVisible && !binding.mainMenu.isSearchOpen
            findItem(R.id.go_to_date).isVisible = config.storedView != EVENTS_LIST_VIEW
        }
    }

    private lateinit var navigation: org.fossify.calendar.databinding.MoNavigationBinding

    fun monthChanged(code: String) {
        if (::navigation.isInitialized && config.storedView == MONTHLY_DAILY_VIEW) {
            navigation.moYear.text = code.take(4) + "年"
        }
    }

    private fun refreshNavigation() {
        if (!::navigation.isInitialized) return
        val nested = supportFragmentManager.backStackEntryCount > 0
        if (nested || config.storedView != MONTHLY_DAILY_VIEW) {
            navigation.moYear.text = if (nested) "返回" else "月历"
        } else {
            monthChanged(getCurrentFragment()?.getCurrentDate()?.let { Formatter.getDayCodeFromDateTime(it) } ?: Formatter.getTodayCode())
        }
    }

    private fun installNavigation() = binding.apply {
        navigation = org.fossify.calendar.databinding.MoNavigationBinding.inflate(layoutInflater, mainMenu, false)
        mainMenu.addView(navigation.root)
        val search = mainMenu.binding
        val oldClosed = mainMenu.onSearchClosedListener
        search.searchBarContainer.visibility = android.view.View.GONE
        mainMenu.onSearchClosedListener = {
            oldClosed?.invoke()
            search.searchBarContainer.visibility = android.view.View.GONE
            navigation.root.visibility = android.view.View.VISIBLE
            moFooter.visibility = android.view.View.VISIBLE
        }
        navigation.moSearch.setOnClickListener {
            navigation.root.visibility = android.view.View.GONE
            moFooter.visibility = android.view.View.GONE
            search.searchBarContainer.visibility = android.view.View.VISIBLE
            search.topToolbarSearch.post {
                mainMenu.focusView()
                search.topToolbarSearch.performClick()
                androidx.core.view.WindowCompat.getInsetsController(window, search.topToolbarSearch)
                    .show(androidx.core.view.WindowInsetsCompat.Type.ime())
            }
        }
        navigation.moYear.setOnClickListener {
            when {
                supportFragmentManager.backStackEntryCount > 0 -> removeTopFragment()
                config.storedView == MONTHLY_DAILY_VIEW -> updateView(YEARLY_VIEW)
                else -> updateView(MONTHLY_DAILY_VIEW)
            }
        }
        navigation.moView.setOnClickListener { showViewDialog() }
        navigation.moNew.setOnClickListener { openNewEvent() }
        navigation.moNew.setOnLongClickListener {
            if (config.allowCreatingTasks) openNewTask()
            config.allowCreatingTasks
        }
        moTodayAction.setOnClickListener { goToToday() }
        moCalendars.setOnClickListener {
            startActivity(Intent(this@MainActivity, ManageCalendarsActivity::class.java))
        }
        moOptions.setOnClickListener { anchor ->
            val popup = androidx.appcompat.widget.PopupMenu(this@MainActivity, anchor, android.view.Gravity.END)
            val options = mainMenu.requireToolbar().menu
            refreshMenuItems()
            for (i in 0 until options.size()) {
                val item = options.getItem(i)
                if (item.isVisible && item.itemId !in listOf(R.id.change_view, R.id.go_to_today)) {
                    popup.menu.add(0, item.itemId, i, item.title)
                }
            }
            if (config.allowCreatingTasks) popup.menu.add(0, R.id.mo_new, 0, R.string.new_task)
            popup.setOnMenuItemClickListener { item ->
                if (item.itemId == R.id.mo_new) {
                    openNewTask()
                    true
                } else options.performIdentifierAction(item.itemId, 0)
            }
            popup.show()
        }
        supportFragmentManager.addOnBackStackChangedListener { refreshNavigation() }
        refreshNavigation()
    }

    private fun setupOptionsMenu() = binding.apply {
        mainMenu.requireToolbar().inflateMenu(R.menu.menu_main)
        mainMenu.toggleHideOnScroll(false)
        mainMenu.setupMenu()

        mainMenu.onSearchTextChangedListener = { text ->
            searchQueryChanged(text)
        }

        mainMenu.requireToolbar().setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                R.id.change_view -> showViewDialog()
                R.id.go_to_today -> goToToday()
                R.id.go_to_date -> showGoToDateDialog()
                R.id.print -> printView()
                R.id.filter -> showFilterDialog()
                R.id.manage_holidays -> manageHolidays()
                R.id.settings -> launchSettings()
                else -> return@setOnMenuItemClickListener false
            }
            return@setOnMenuItemClickListener true
        }
    }

    override fun onBackPressedCompat(): Boolean {
        return if (binding.mainMenu.isSearchOpen) {
            closeSearch()
            true
        } else {
            binding.swipeRefreshLayout.isRefreshing = false
            checkSwipeRefreshAvailability()
            when {
                supportFragmentManager.backStackEntryCount > 0 -> {
                    removeTopFragment()
                    true
                }

                else -> false
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        checkIsOpenIntent()
        checkIsViewIntent()
    }

    private fun storeStateVariables() {
        mStoredTextColor = getProperTextColor()
        mStoredPrimaryColor = getProperPrimaryColor()
        mStoredBackgroundColor = getProperBackgroundColor()
        config.apply {
            mStoredFirstDayOfWeek = firstDayOfWeek
            mStoredUse24HourFormat = use24HourFormat
            mStoredDimPastEvents = dimPastEvents
            mStoredDimCompletedTasks = dimCompletedTasks
            mStoredHighlightWeekends = highlightWeekends
            mStoredHighlightWeekendsColor = highlightWeekendsColor
            mStoredMidnightSpan = showMidnightSpanningEventsAtTop
            mStoredStartWeekWithCurrentDay = startWeekWithCurrentDay
        }
        mStoredDayCode = Formatter.getTodayCode()
    }

    private fun setupQuickFilter() {
        eventsHelper.getCalendars(this, false) {
            val quickFilterCalendars = config.quickFilterCalendars
            binding.quickCalendarFilter.visibility =
                if (it.size > 1 && it.any { calendar -> calendar.id.toString() in quickFilterCalendars })
                    android.view.View.VISIBLE else android.view.View.GONE
            binding.quickCalendarFilter.adapter =
                QuickFilterCalendarAdapter(this, it, quickFilterCalendars) {
                    if (config.displayCalendars.isEmpty() && !config.wasFilteredOutWarningShown) {
                        toast(R.string.everything_filtered_out, Toast.LENGTH_LONG)
                        config.wasFilteredOutWarningShown = true
                    }

                    refreshViewPager()
                    updateWidgets()
                }
        }
    }

    private fun closeSearch() {
        binding.mainMenu.closeSearch()
        minFetchedSearchTS = 0L
        maxFetchedSearchTS = 0L
        searchResultEvents.clear()
        bottomItemAtRefresh = null
    }

    @SuppressLint("NewApi")
    private fun checkShortcuts() {
        val appIconColor = config.appIconColor
        if (isNougatMR1Plus() && config.lastHandledShortcutColor != appIconColor) {
            val newEvent = getNewEventShortcut(appIconColor)
            val shortcuts = arrayListOf(newEvent)

            if (config.allowCreatingTasks) {
                shortcuts.add(getNewTaskShortcut(appIconColor))
            }

            try {
                shortcutManager.dynamicShortcuts = shortcuts
                config.lastHandledShortcutColor = appIconColor
            } catch (ignored: Exception) {
            }
        }
    }

    @SuppressLint("NewApi")
    private fun getNewEventShortcut(appIconColor: Int): ShortcutInfo {
        val newEvent = getString(R.string.new_event)
        val newEventDrawable = resources.getDrawable(R.drawable.shortcut_event, theme)
        (newEventDrawable as LayerDrawable).findDrawableByLayerId(R.id.shortcut_event_background)
            .applyColorFilter(appIconColor)
        val newEventBitmap = newEventDrawable.convertToBitmap()

        val newEventIntent = Intent(this, SplashActivity::class.java)
        newEventIntent.action = SHORTCUT_NEW_EVENT
        return ShortcutInfo.Builder(this, "new_event")
            .setShortLabel(newEvent)
            .setLongLabel(newEvent)
            .setIcon(Icon.createWithBitmap(newEventBitmap))
            .setIntent(newEventIntent)
            .build()
    }

    @SuppressLint("NewApi")
    private fun getNewTaskShortcut(appIconColor: Int): ShortcutInfo {
        val newTask = getString(R.string.new_task)
        val newTaskDrawable = resources.getDrawable(R.drawable.shortcut_task, theme)
        (newTaskDrawable as LayerDrawable).findDrawableByLayerId(R.id.shortcut_task_background)
            .applyColorFilter(appIconColor)
        val newTaskBitmap = newTaskDrawable.convertToBitmap()
        val newTaskIntent = Intent(this, SplashActivity::class.java)
        newTaskIntent.action = SHORTCUT_NEW_TASK
        return ShortcutInfo.Builder(this, "new_task")
            .setShortLabel(newTask)
            .setLongLabel(newTask)
            .setIcon(Icon.createWithBitmap(newTaskBitmap))
            .setIntent(newTaskIntent)
            .build()
    }

    private fun checkIsOpenIntent(): Boolean {
        if (intent.action == OPEN_MONTH_AGENDA) {
            val occurrence = intent.getLongExtra(EVENT_OCCURRENCE_TS, 0L)
            val targetId = intent.getLongExtra(EVENT_ID, 0L)
            intent.removeExtra(EVENT_ID)
            intent.action = null
            intent.removeExtra(EVENT_OCCURRENCE_TS)
            if (binding.mainMenu.isSearchOpen) {
                closeSearch()
                hideKeyboard()
            }
            // A warm activity can still have yesterday's state. Do not let onResume
            // reset the explicitly selected occurrence to today after midnight.
            storeStateVariables()
            val reminder = occurrence.takeIf { it in 1L..253402214399L }
            config.storedView = MONTHLY_DAILY_VIEW
            updateViewPager(reminder?.let { Formatter.getDayCodeFromTS(it) } ?: Formatter.getTodayCode(), reminder, targetId)
            return true
        }

        val dayCodeToOpen = intent.getStringExtra(DAY_CODE) ?: ""
        val viewToOpen = intent.getIntExtra(VIEW_TO_OPEN, DAILY_VIEW)
        intent.removeExtra(VIEW_TO_OPEN)
        intent.removeExtra(DAY_CODE)
        if (dayCodeToOpen.isNotEmpty()) {
            if (viewToOpen != LAST_VIEW) {
                config.storedView = viewToOpen
            }
            updateViewPager(dayCodeToOpen)
            return true
        }

        val eventIdToOpen = intent.getLongExtra(EVENT_ID, 0L)
        val eventOccurrenceToOpen = intent.getLongExtra(EVENT_OCCURRENCE_TS, 0L)
        val isTask = intent.getBooleanExtra(IS_TASK, false)
        intent.removeExtra(EVENT_ID)
        intent.removeExtra(EVENT_OCCURRENCE_TS)
        intent.removeExtra(IS_TASK)
        if (eventIdToOpen != 0L && eventOccurrenceToOpen != 0L) {
            hideKeyboard()
            Intent(this, getActivityToOpen(isTask)).apply {
                putExtra(EVENT_ID, eventIdToOpen)
                putExtra(EVENT_OCCURRENCE_TS, eventOccurrenceToOpen)
                startActivity(this)
            }
        }

        return false
    }

    private fun checkIsViewIntent() {
        if (intent?.action == Intent.ACTION_VIEW && intent.data != null) {
            val uri = intent.data
            if (
                uri?.authority?.equals("com.android.calendar") == true
                || uri?.authority?.substringAfter("@") == "com.android.calendar"
            ) {
                if (uri.path!!.startsWith("/events")) {
                    ensureBackgroundThread {
                        // intents like content://com.android.calendar/events/1756
                        val eventId = uri.lastPathSegment
                        val id = eventsDB.getEventIdWithLastImportId("%-$eventId")
                        if (id != null) {
                            hideKeyboard()
                            Intent(this, EventActivity::class.java).apply {
                                putExtra(EVENT_ID, id)
                                startActivity(this)
                            }
                        } else {
                            toast(R.string.caldav_event_not_found, Toast.LENGTH_LONG)
                        }
                    }
                } else if (
                    uri.path!!.startsWith("/time")
                    || intent?.extras?.getBoolean("DETAIL_VIEW", false) == true
                ) {
                    // clicking date on a third party widget: content://com.android.calendar/time/1507309245683
                    // or content://0@com.android.calendar/time/1584958526435
                    val timestamp = uri.pathSegments.last()
                    if (timestamp.areDigitsOnly()) {
                        openDayAt(timestamp.toLong())
                        return
                    }
                }
            } else {
                tryImportEventsFromFile(uri!!) {
                    if (it) {
                        runOnUiThread {
                            updateViewPager()
                            setupQuickFilter()
                        }
                    }
                }
            }
        }
    }

    private fun showViewDialog() {
        val items = arrayListOf(
            RadioItem(DAILY_VIEW, getString(R.string.daily_view)),
            RadioItem(WEEKLY_VIEW, getString(R.string.weekly_view)),
            RadioItem(MONTHLY_VIEW, getString(R.string.monthly_view)),
            RadioItem(MONTHLY_DAILY_VIEW, getString(R.string.monthly_daily_view)),
            RadioItem(YEARLY_VIEW, getString(R.string.yearly_view)),
            RadioItem(EVENTS_LIST_VIEW, getString(R.string.simple_event_list))
        )

        choiceSheet("显示方式", items.map { it.title }, items.indexOfFirst { it.id == config.storedView }) {
            resetActionBarTitle()
            closeSearch()
            updateView(items[it].id)
            shouldGoToTodayBeVisible = false
            refreshMenuItems()
        }
    }

    private fun goToToday() {
        getCurrentFragment()?.goToToday()
    }

    fun showGoToDateDialog() {
        getCurrentFragment()?.showGoToDateDialog()
    }

    private fun printView() {
        getCurrentFragment()?.printView()
    }

    private fun resetActionBarTitle() {
        binding.mainMenu.updateHintText(getString(org.fossify.commons.R.string.search))
    }

    private fun showFilterDialog() {
        SelectCalendarsDialog(activity = this, selectedCalendars = config.displayCalendars) {
            if (config.displayCalendars != it) {
                config.displayCalendars = it

                refreshViewPager()
                setupQuickFilter()
                updateWidgets()
            }
        }
    }

    fun toggleGoToTodayVisibility(beVisible: Boolean) {
        shouldGoToTodayBeVisible = beVisible
        if (goToTodayButton?.isVisible != beVisible) {
            refreshMenuItems()
        }
    }

    private fun updateCalDAVEvents() {
        ensureBackgroundThread {
            calDAVHelper.refreshCalendars(showToasts = false, scheduleNextSync = true) {
                refreshViewPager()
            }
        }
    }

    private fun manageHolidays() {
        if (updatingHolidays) {
            toast(org.fossify.commons.R.string.importing)
            return
        }
        if (config.showHolidayManagementNotice) {
            ConfirmationDialog(
                activity = this,
                messageId = R.string.holiday_management_notice,
                positive = org.fossify.commons.R.string.ok,
                negative = 0,
                dialogTitle = getString(R.string.manage_holidays)
            ) {
                config.showHolidayManagementNotice = false
                manageHolidays()
            }
            return
        }
        ensureBackgroundThread {
            val countries = HolidayHelper(this).load().countries
            runOnUiThread {
                if (!isDestroyed && !isFinishing) {
                    ManageHolidaysDialog(this, countries) { paths, reminders -> refreshHolidays(paths, reminders) }
                }
            }
        }
    }

    private fun refreshHolidays(paths: Set<String>? = null, reminders: ArrayList<Int> = config.holidayReminders) {
        updatingHolidays = true
        ensureBackgroundThread {
            val helper = HolidayHelper(this)
            val result = if (paths == null) helper.refreshIfNeeded() else helper.updateSelection(paths, reminders)
            runOnUiThread {
                updatingHolidays = false
                if (isDestroyed || isFinishing) return@runOnUiThread
                if (paths != null) {
                    toast(
                        if (result == ImportResult.IMPORT_FAIL) R.string.importing_holidays_failed
                        else R.string.holidays_updated
                    )
                }
                if (result == ImportResult.IMPORT_OK) {
                    updateViewPager()
                    setupQuickFilter()
                }
            }
        }
    }

    private fun updateView(view: Int) {
        val dateCode = getDateCodeToDisplay(view)
        config.storedView = view
        checkSwipeRefreshAvailability()
        updateViewPager(dateCode)
        if (goToTodayButton?.isVisible == true) {
            shouldGoToTodayBeVisible = false
            refreshMenuItems()
        }
    }

    private fun getDateCodeToDisplay(newView: Int): String? {
        val fragment = getCurrentFragment() ?: return null
        val currentView = fragment.viewType
        if (newView == EVENTS_LIST_VIEW || currentView == EVENTS_LIST_VIEW) {
            return null
        }

        val fragmentDate = fragment.getCurrentDate()
        val viewOrder = arrayListOf(DAILY_VIEW, WEEKLY_VIEW, MONTHLY_VIEW, YEARLY_VIEW)
        val currentViewIndex =
            viewOrder.indexOf(if (currentView == MONTHLY_DAILY_VIEW) MONTHLY_VIEW else currentView)
        val newViewIndex =
            viewOrder.indexOf(if (newView == MONTHLY_DAILY_VIEW) MONTHLY_VIEW else newView)

        return if (fragmentDate != null && currentViewIndex <= newViewIndex) {
            getDateCodeFormatForView(newView, fragmentDate)
        } else {
            getDateCodeFormatForView(newView, DateTime())
        }
    }

    private fun getDateCodeFormatForView(view: Int, date: DateTime): String {
        return when (view) {
            WEEKLY_VIEW -> getFirstDayOfWeek(date)
            YEARLY_VIEW -> date.toString()
            else -> Formatter.getDayCodeFromDateTime(date)
        }
    }

    fun showMonthDay(dayCode: String) {
        config.storedView = MONTHLY_DAILY_VIEW
        updateViewPager(dayCode)
    }

    private fun updateViewPager(dayCode: String? = null, reminder: Long? = null, targetId: Long = 0L) {
        val fragment = getFragmentsHolder()
        val bundle = Bundle()
        if (reminder != null) {
            bundle.putLong(EVENT_OCCURRENCE_TS, reminder)
            bundle.putLong(EVENT_ID, targetId)
        }
        val fixedDayCode = fixDayCode(dayCode)

        when (config.storedView) {
            DAILY_VIEW -> bundle.putString(DAY_CODE, fixedDayCode ?: Formatter.getTodayCode())
            WEEKLY_VIEW -> bundle.putString(
                WEEK_START_DATE_TIME,
                fixedDayCode ?: getFirstDayOfWeek(DateTime())
            )

            MONTHLY_VIEW, MONTHLY_DAILY_VIEW -> bundle.putString(
                DAY_CODE,
                fixedDayCode ?: Formatter.getTodayCode()
            )

            YEARLY_VIEW -> bundle.putString(YEAR_TO_OPEN, fixedDayCode)
        }

        fragment.arguments = bundle
        supportFragmentManager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        supportFragmentManager.executePendingTransactions()
        supportFragmentManager.beginTransaction().replace(R.id.fragments_holder, fragment).commitNow()
        binding.mainMenu.toggleForceArrowBackIcon(false)
        refreshNavigation()
    }

    private fun fixDayCode(dayCode: String? = null): String? = when {
        config.storedView == WEEKLY_VIEW && (dayCode?.length == DAYCODE_PATTERN.length) -> {
            getFirstDayOfWeek(Formatter.getLocalDateTimeFromCode(dayCode))
        }

        config.storedView == YEARLY_VIEW && (dayCode?.length == DAYCODE_PATTERN.length) -> {
            Formatter.getYearFromDayCode(dayCode)
        }

        else -> dayCode
    }

    private fun openNewEvent() {
        hideKeyboard()
        val lastFragment = getCurrentFragment() ?: return
        val allowChangingDay =
            lastFragment !is DayFragmentsHolder && lastFragment !is MonthDayFragmentsHolder
        launchNewEventIntent(lastFragment.getNewEventDayCode(), allowChangingDay)
    }

    private fun openNewTask() {
        hideKeyboard()
        val lastFragment = getCurrentFragment() ?: return
        val allowChangingDay =
            lastFragment !is DayFragmentsHolder && lastFragment !is MonthDayFragmentsHolder
        launchNewTaskIntent(lastFragment.getNewEventDayCode(), allowChangingDay)
    }

    fun openMonthFromYearly(dateTime: DateTime) {
        val now = DateTime()
        val target = if (dateTime.year == now.year && dateTime.monthOfYear == now.monthOfYear) now else dateTime.withDayOfMonth(1)
        showMonthDay(Formatter.getDayCodeFromDateTime(target))
    }

    fun openDayFromMonthly(dateTime: DateTime) {
        if (getCurrentFragment() is DayFragmentsHolder) {
            return
        }

        val fragment = DayFragmentsHolder()
        val bundle = Bundle()
        bundle.putString(DAY_CODE, Formatter.getDayCodeFromDateTime(dateTime))
        fragment.arguments = bundle
        try {
            supportFragmentManager.beginTransaction().replace(R.id.fragments_holder, fragment)
                .addToBackStack(null)
                .commit()
            supportFragmentManager.executePendingTransactions()
            showBackNavigationArrow()
        } catch (e: Exception) {
        }
    }

    fun openDayFromWeekly(dateTime: DateTime) {
        if (getCurrentFragment() is DayFragmentsHolder) {
            return
        }

        val fragment = DayFragmentsHolder()
        val bundle = Bundle()
        bundle.putString(DAY_CODE, Formatter.getDayCodeFromDateTime(dateTime))
        fragment.arguments = bundle
        supportFragmentManager
            .beginTransaction()
            .replace(R.id.fragments_holder, fragment)
            .addToBackStack(null)
            .commit()
        supportFragmentManager.executePendingTransactions()
        resetActionBarTitle()
        showBackNavigationArrow()
    }

    private fun getFragmentsHolder() = when (config.storedView) {
        DAILY_VIEW -> DayFragmentsHolder()
        MONTHLY_VIEW -> MonthFragmentsHolder()
        MONTHLY_DAILY_VIEW -> MonthDayFragmentsHolder()
        YEARLY_VIEW -> YearFragmentsHolder()
        EVENTS_LIST_VIEW -> EventListFragment()
        else -> WeekFragmentsHolder()
    }

    private fun getCurrentFragment(): MyFragmentHolder? {
        return supportFragmentManager.findFragmentById(R.id.fragments_holder) as MyFragmentHolder?
    }

    private fun removeTopFragment() {
        supportFragmentManager.popBackStack()
        supportFragmentManager.executePendingTransactions()

        val currentFragment = getCurrentFragment()
        toggleGoToTodayVisibility(currentFragment?.shouldGoToTodayBeVisible() == true)
        currentFragment?.apply {
            refreshEvents()
        }

        if (supportFragmentManager.backStackEntryCount > 0) {
            showBackNavigationArrow()
        } else {
            binding.mainMenu.toggleForceArrowBackIcon(false)
        }
    }

    private fun showBackNavigationArrow() {
        binding.mainMenu.toggleForceArrowBackIcon(true)
        binding.mainMenu.onNavigateBackClickListener = {
            onBackPressedCompat()
        }
    }

    private fun refreshViewPager() {
        runOnUiThread {
            if (!isDestroyed) {
                getCurrentFragment()?.refreshEvents()
            }
        }
    }

    private fun launchSettings() {
        hideKeyboard()
        startActivity(Intent(applicationContext, SettingsActivity::class.java))
    }

    private fun searchQueryChanged(text: String) {
        mLatestSearchQuery = text

        if (text.isNotEmpty() && binding.searchHolder.isGone()) {
            binding.searchHolder.fadeIn()
        } else if (text.isEmpty()) {
            binding.searchHolder.fadeOut()
            binding.searchResultsList.adapter = null
        }

        val placeholderTextId = if (config.displayCalendars.isEmpty()) {
            R.string.everything_filtered_out
        } else {
            org.fossify.commons.R.string.no_items_found
        }

        binding.searchPlaceholder.setText(placeholderTextId)
        binding.searchPlaceholder2.beVisibleIf(text.length == 1)
        if (text.length >= 2) {
            if (binding.searchResultsList.adapter == null) {
                minFetchedSearchTS = DateTime().minusYears(2).seconds()
                maxFetchedSearchTS = DateTime().plusYears(2).seconds()
            }

            eventsHelper.getEvents(
                fromTS = minFetchedSearchTS,
                toTS = maxFetchedSearchTS,
                searchQuery = text
            ) { events ->
                if (text == mLatestSearchQuery) {
                    // if we have less than MIN_EVENTS_THRESHOLD events, search again by extending the time span
                    showSearchResultEvents(events, INITIAL_EVENTS)

                    if (events.size < MIN_EVENTS_TRESHOLD) {
                        minFetchedSearchTS = 0L
                        maxFetchedSearchTS = MAX_SEARCH_YEAR

                        eventsHelper.getEvents(
                            fromTS = minFetchedSearchTS,
                            toTS = maxFetchedSearchTS,
                            searchQuery = text
                        ) { events ->
                            events.forEach { event ->
                                try {
                                    if (searchResultEvents.firstOrNull { it.id == event.id && it.startTS == event.startTS } == null) {
                                        searchResultEvents.add(0, event)
                                    }
                                } catch (ignored: ConcurrentModificationException) {
                                }
                            }

                            showSearchResultEvents(searchResultEvents, INITIAL_EVENTS)
                        }
                    }
                }
            }
        } else if (text.length == 1) {
            binding.searchPlaceholder.beVisible()
            binding.searchResultsList.beGone()
        }
    }

    private fun showSearchResultEvents(events: ArrayList<Event>, updateStatus: Int) {
        val currentSearchQuery = binding.mainMenu.getCurrentQuery()
        val filtered = try {
            events.filter {
                it.title.contains(currentSearchQuery, true)
                        || it.location.contains(currentSearchQuery, true)
                        || it.description.contains(currentSearchQuery, true)
            }
        } catch (e: ConcurrentModificationException) {
            return
        }

        searchResultEvents = filtered.toMutableList() as ArrayList<Event>
        runOnUiThread {
            binding.searchResultsList.beVisibleIf(filtered.isNotEmpty())
            binding.searchPlaceholder.beVisibleIf(filtered.isEmpty())
            val listItems = getEventListItems(filtered)
            val currAdapter = binding.searchResultsList.adapter
            if (currAdapter == null) {
                val eventsAdapter =
                    EventListAdapter(
                        activity = this,
                        listItems = listItems,
                        allowLongClick = true,
                        listener = this,
                        recyclerView = binding.searchResultsList
                    ) {
                        hideKeyboard()
                        if (it is ListEvent) {
                            Intent(applicationContext, getActivityToOpen(it.isTask)).apply {
                                putExtra(EVENT_ID, it.id)
                                putExtra(EVENT_OCCURRENCE_TS, it.startTS)
                                startActivity(this)
                            }
                        }
                    }

                binding.searchResultsList.adapter = eventsAdapter

                binding.searchResultsList.endlessScrollListener =
                    object : MyRecyclerView.EndlessScrollListener {
                        override fun updateTop() {
                            fetchPreviousPeriod()
                        }

                        override fun updateBottom() {
                            fetchNextPeriod()
                        }
                    }
            } else {
                (currAdapter as EventListAdapter).updateListItems(listItems)
                if (updateStatus == UPDATE_TOP) {
                    val item = listItems.indexOfFirst { it == bottomItemAtRefresh }
                    if (item != -1) {
                        binding.searchResultsList.scrollToPosition(item)
                    }
                } else if (updateStatus == UPDATE_BOTTOM) {
                    binding.searchResultsList.smoothScrollBy(
                        0,
                        resources.getDimension(R.dimen.endless_scroll_move_height).toInt()
                    )
                } else {
                    val firstNonPastSectionIndex =
                        listItems.indexOfFirst { it is ListSectionDay && !it.isPastSection }
                    if (firstNonPastSectionIndex != -1) {
                        binding.searchResultsList.scrollToPosition(firstNonPastSectionIndex)
                    }
                }
            }
        }
    }

    private fun fetchPreviousPeriod() {
        if (minFetchedSearchTS == 0L) {
            return
        }

        val lastPosition =
            (binding.searchResultsList.layoutManager as MyLinearLayoutManager).findLastVisibleItemPosition()
        bottomItemAtRefresh =
            (binding.searchResultsList.adapter as EventListAdapter).listItems[lastPosition]

        val oldMinFetchedTS = minFetchedSearchTS - 1
        minFetchedSearchTS -= FETCH_INTERVAL
        eventsHelper.getEvents(
            fromTS = minFetchedSearchTS,
            toTS = oldMinFetchedTS,
            searchQuery = mLatestSearchQuery
        ) { events ->
            events.forEach { event ->
                try {
                    if (searchResultEvents.firstOrNull { it.id == event.id && it.startTS == event.startTS } == null) {
                        searchResultEvents.add(0, event)
                    }
                } catch (ignored: ConcurrentModificationException) {
                }
            }

            showSearchResultEvents(searchResultEvents, UPDATE_TOP)
        }
    }

    private fun fetchNextPeriod() {
        if (maxFetchedSearchTS == MAX_SEARCH_YEAR) {
            return
        }

        val oldMaxFetchedTS = maxFetchedSearchTS + 1
        maxFetchedSearchTS += FETCH_INTERVAL
        eventsHelper.getEvents(
            fromTS = oldMaxFetchedTS,
            toTS = maxFetchedSearchTS,
            searchQuery = mLatestSearchQuery
        ) { events ->
            events.forEach { event ->
                try {
                    if (searchResultEvents.firstOrNull { it.id == event.id && it.startTS == event.startTS } == null) {
                        searchResultEvents.add(0, event)
                    }
                } catch (ignored: ConcurrentModificationException) {
                }
            }

            showSearchResultEvents(searchResultEvents, UPDATE_BOTTOM)
        }
    }

    private fun checkSwipeRefreshAvailability() {
        binding.swipeRefreshLayout.isEnabled =
            ((config.caldavSync && config.pullToRefresh) || account.hasCloudAccounts) && config.storedView != WEEKLY_VIEW
        if (!binding.swipeRefreshLayout.isEnabled) {
            binding.swipeRefreshLayout.isRefreshing = false
        }
    }

    override fun refreshItems() {
        refreshViewPager()
    }

    private fun openDayAt(timestamp: Long) {
        val dayCode = Formatter.getDayCodeFromTS(timestamp / 1000L)
        config.storedView = DAILY_VIEW
        updateViewPager(dayCode)
    }
}
