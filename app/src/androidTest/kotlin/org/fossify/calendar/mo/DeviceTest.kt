package org.fossify.calendar.mo

import android.app.Notification
import android.app.NotificationManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.extensions.*
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class DeviceTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    @Test fun agendaSizesShareOnlyTheApplicationName() {
        val providers = AppWidgetManager.getInstance(ctx).installedProviders
        // The lab build has its own launcher name. Check each widget against its app.
        val appName = ctx.applicationInfo.loadLabel(ctx.packageManager).toString()
        for ((widget, rows) in listOf(CompactAgendaWidget::class.java to 2, AgendaWidget::class.java to 3)) {
            val info = providers.single { it.provider == ComponentName(ctx, widget) }
            assertEquals(appName, info.loadLabel(ctx.packageManager))
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                assertEquals(4, info.targetCellWidth)
                assertEquals(rows, info.targetCellHeight)
            }
        }
    }

    @Test fun sixWeeksInResizedWidget() {
        for ((width, height) in listOf(270 to 106, 270 to 120, 320 to 130, 360 to 224, 270 to 166, 300 to 180, 325 to 188, 364 to 230, 320 to 222, 320 to 136)) {
            val host = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply {
                fontScale = 1.5f
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            })
            val date = LocalDate.of(2026, 3, 22)
            val views = AgendaWidget().render(host, 42, date, height, width, compact = height == 224)
            runner.runOnMainSync {
                val root = views.apply(host, FrameLayout(host))
                fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec(
                    (dp * host.resources.displayMetrics.density).toInt(), View.MeasureSpec.EXACTLY
                )
                root.measure(spec(width), spec(height))
                root.layout(0, 0, root.measuredWidth, root.measuredHeight)
                fun checkText(t: TextView) {
                    val info = "$width x $height: ${t.text} (${t.width}x${t.height})"
                    assertTrue(info, t.lineCount == 1 && t.layout.getEllipsisCount(0) == 0)
                    assertTrue(info, t.paint.measureText(t.text.toString()) <= t.width + 1)
                    assertTrue(info, t.height >= t.paint.descent() - t.paint.ascent() - 1)
                }
                checkText(root.findViewById(R.id.mo_day))
                val header = root.findViewById<TextView>(R.id.mo_month)
                checkText(header)
                assertTrue(header.text.toString().startsWith("2026"))
                assertTrue(header.paint.measureText(header.text.toString()) <= header.width - header.paddingStart - header.paddingEnd + 1)
                val grid = root.findViewById<ViewGroup>(R.id.mo_grid)
                assertEquals(7, grid.childCount)
                for (r in 0..6) {
                    val row = grid.getChildAt(r) as ViewGroup
                    assertEquals(7, row.childCount)
                    for (i in 0..6) checkText(row.getChildAt(i) as TextView)
                }
                val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(bitmap))
                File(ctx.filesDir, "grid-$width-$height.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
            }
        }
    }

    @Test fun alarmPostsEventNotification() {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        assumeTrue(manager.areNotificationsEnabled())
        val start = System.currentTimeMillis() / 1000 + 5
        val event = Event(null, start, start + 600, "模拟器提醒验证", reminder1Minutes = 0)
        val id = ctx.eventsDB.insertOrUpdate(event)
        event.id = id
        try {
            ctx.setExactAlarm(start * 1000, ctx.getNotificationIntent(event))
            val deadline = SystemClock.elapsedRealtime() + 18000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (manager.activeNotifications.any {
                    it.id == id.toInt() && it.notification.extras.getCharSequence(Notification.EXTRA_TITLE) == event.title
                }) return
                SystemClock.sleep(250)
            }
            fail("Event notification missing after alarm")
        } finally {
            ctx.cancelPendingIntent(id)
            ctx.cancelNotification(id)
            ctx.eventsDB.deleteEvents(listOf(id))
        }
    }
}
