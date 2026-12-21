package org.fossify.calendar

import org.fossify.calendar.extensions.hasDummyAlarm
import org.fossify.calendar.jobs.AppStartupWorker
import org.fossify.commons.FossifyApp

class App : FossifyApp() {
    override fun onCreate() {
        super.onCreate()
        org.fossify.calendar.mo.Appearance.apply(this)
        if (org.fossify.calendar.mo.LauncherIcons.dynamic(this)) {
            org.fossify.calendar.mo.AgendaWidget.armMidnight(this)
            org.fossify.calendar.mo.LauncherIcons.reconcile(this)
        }
        org.fossify.calendar.mo.SyncPlan.verify(this)
        org.fossify.calendar.jobs.CalDAVUpdateListener.ensureScheduled(this)
        if (org.fossify.calendar.jobs.PhoneChanges.enabled(this)) org.fossify.calendar.jobs.PhoneChanges.signal(this)
        if (!hasDummyAlarm()) {
            AppStartupWorker.start(this)
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        org.fossify.calendar.mo.Appearance.apply(this)
        org.fossify.calendar.mo.AgendaWidget.refresh(this)
    }
}
