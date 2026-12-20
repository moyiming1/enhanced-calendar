package org.fossify.calendar.mo

import android.graphics.drawable.AdaptiveIconDrawable
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LauncherIconsTest {
    @Test fun onlyOneEnabledIconAcrossChanges() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(ctx.packageName.endsWith(".debug") && InstrumentationRegistry.getArguments().getString("phoneTest") == "yes")
        val initial = LauncherIcons.selected(ctx)
        assertEquals(listOf(initial.component(ctx)), LauncherIcons.active(ctx))
        try {
            for (icon in LauncherIcons.choices + LauncherIcons.original) {
                assertTrue(ctx.getDrawable(icon.image) is AdaptiveIconDrawable)
                LauncherIcons.apply(ctx, icon)
                assertEquals(listOf(icon.component(ctx)), LauncherIcons.active(ctx))
                assertEquals(icon, LauncherIcons.selected(ctx))
                val launcher = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                assertEquals(icon.component(ctx), launcher?.component)
            }
        } finally {
            LauncherIcons.apply(ctx, initial)
        }
    }
}
