package org.fossify.calendar.mo

import android.app.NotificationManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.extensions.getNotification
import org.fossify.calendar.helpers.getNowSeconds
import org.fossify.calendar.models.Event
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationIconModeTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun Drawable.render(size: Int) = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).also {
        setBounds(0, 0, size, size)
        draw(Canvas(it))
    }

    @Test fun sixCellsRemainTransparentAfterTinting() {
        val mask = requireNotNull(ctx.getDrawable(R.drawable.ic_calendar_vector)).mutate()
        for (color in listOf(Color.WHITE, Color.BLACK)) {
            mask.setTint(color)
            val bitmap = mask.render(48)
            for (x in listOf(13, 24, 35)) {
                for (y in listOf(17, 26, 36)) assertEquals(0, Color.alpha(bitmap.getPixel(x, y)))
                for (y in listOf(5, 12, 21, 31, 41)) assertEquals(color, bitmap.getPixel(x, y))
            }
        }
    }

    @Test fun packageIconUsesBlueBindingAndChangesPaperWithSystemTheme() {
        assertEquals(R.mipmap.ic_launcher, ctx.applicationInfo.icon)
        fun render(mode: Int): Bitmap {
            val config = Configuration(ctx.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
            }
            val icon = ctx.createConfigurationContext(config).getDrawable(ctx.applicationInfo.icon)
            return (icon as AdaptiveIconDrawable).render(144)
        }
        val day = render(Configuration.UI_MODE_NIGHT_NO)
        val night = render(Configuration.UI_MODE_NIGHT_YES)
        for (icon in listOf(day, night)) {
            val binding = icon.getPixel(57, 32)
            assertTrue(Color.blue(binding) > Color.green(binding))
            assertTrue(Color.green(binding) > Color.red(binding))
        }
        assertTrue(Color.luminance(day.getPixel(72, 83)) > .8f)
        assertTrue(Color.luminance(night.getPixel(72, 83)) < .2f)
    }

    @Test fun legacyChoicesCannotRestoreDateIcons() {
        val prefs = ctx.getSharedPreferences("mo_display", 0)
        val key = "mo.reminder.style"
        val saved = prefs.getString(key, null)
        val event = Event(884204L, getNowSeconds(), getNowSeconds() + 3600, "会议")
        val intent = ctx.monthAgendaTap(event.id, event.startTS)
        try {
            for (old in listOf("date", "digits", "launcher", "bitmap")) {
                prefs.edit().putString(key, old).apply()
                val reminder = ctx.getNotification(intent, event, "会议室")!!
                for (n in listOf(reminder, reminder.publicVersion)) {
                    assertEquals(R.drawable.ic_calendar_vector, n.smallIcon.resId)
                    assertNull(n.getLargeIcon())
                    assertNull(n.contentView)
                }
            }
        } finally {
            prefs.edit().putString(key, saved).apply()
        }
    }

    @Test fun previewUsesReminderMaskAndExpiresWithoutChangingLauncher() {
        val manager = ctx.getSystemService(NotificationManager::class.java)
        assumeTrue(ctx.packageName.endsWith(".debug") && manager.areNotificationsEnabled() &&
            InstrumentationRegistry.getArguments().getString("phoneTest") == "yes")
        val launcher = LauncherIcons.active(ctx)
        fun current() = manager.activeNotifications.singleOrNull {
            it.id == IconPreview.ID && it.tag == IconPreview.TAG
        }?.notification
        try {
            assertTrue(IconPreview.post(ctx))
            val until = SystemClock.elapsedRealtime() + 5000
            while (current() == null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
            val preview = requireNotNull(current())
            assertEquals(R.drawable.ic_calendar_vector, preview.smallIcon.resId)
            assertNull(preview.getLargeIcon())
            assertEquals(90000L, preview.timeoutAfter)
            assertEquals(launcher, LauncherIcons.active(ctx))
        } finally {
            manager.cancel(IconPreview.TAG, IconPreview.ID)
        }
    }
}
