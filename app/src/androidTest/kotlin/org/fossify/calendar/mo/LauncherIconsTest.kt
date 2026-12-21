package org.fossify.calendar.mo

import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import java.time.LocalDate
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LauncherIconsTest {
    @Test fun dateAssetsCoverLeapYearAndCalendarRollover() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val images = mutableSetOf<Int>()
        val start = LocalDate.of(2028, 1, 1)
        repeat(366) { index ->
            val date = start.plusDays(index.toLong())
            val entry = LauncherIcons.dated(ctx, date)
            assertTrue("Unique icon for $date", images.add(entry.image))
            assertTrue(ctx.getDrawable(entry.image) is AdaptiveIconDrawable)
        }
        assertEquals(LauncherIcons.dated(ctx, start), LauncherIcons.dated(ctx, start.plusYears(1)))
        assertEquals("Date229", LauncherIcons.dated(ctx, LocalDate.of(2028, 2, 29)).suffix)
    }

    @Test fun onlyOneEnabledIconAcrossChanges() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(ctx.packageName.endsWith(".debug") && InstrumentationRegistry.getArguments().getString("phoneTest") == "yes")
        val initial = LauncherIcons.selected(ctx)
        assertEquals(listOf(initial.component(ctx)), LauncherIcons.active(ctx))
        try {
            val date = if (Build.VERSION.SDK_INT >= 33) listOf(LauncherIcons.dated(ctx)) else emptyList()
            for (icon in LauncherIcons.choices + date + LauncherIcons.original) {
                assertTrue(ctx.getDrawable(icon.image) is AdaptiveIconDrawable)
                LauncherIcons.apply(ctx, icon)
                assertEquals(listOf(icon.component(ctx)), LauncherIcons.active(ctx))
                assertEquals(icon, LauncherIcons.selected(ctx))
                assertEquals(icon.isDate, LauncherIcons.dynamic(ctx))
                val launcher = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                assertEquals(icon.component(ctx), launcher?.component)
            }
        } finally {
            LauncherIcons.apply(ctx, initial)
        }
    }
}
