package org.fossify.calendar.mo

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.extensions.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class AccountScreenTest {
    @Test fun addAndCancelPreservesOtherAccounts() {
        val runner = InstrumentationRegistry.getInstrumentation()
        val ctx = runner.targetContext
        assumeTrue(ctx.packageName.endsWith(".debug") && ctx.account.all.isEmpty())
        val display = ctx.config.displayCalendars.toSet()
        val quick = ctx.config.quickFilterCalendars.toSet()
        val before = OfflineCalendars.ids(ctx)
        val initial = ctx.config.defaultCalendarId
        val url = "https://calendar.example/" + UUID.randomUUID() + "/"
        val office = CollectionRef(url + "work/", "工作")
        val plans = CollectionRef(url + "plans/", "项目安排")
        val home = CollectionRef(url + "home/", "家庭")
        var page: AccountActivity? = null
        try {
            ctx.configureBooks("工作账户", url, "fixture", listOf(office, plans), office, 0, true)
            ctx.configureBooks("个人账户", url, "fixture", listOf(home), null, 0)
            ctx.account.edit().putString("status", "3个云日历均已是最新").commit()
            val current = ctx.account.cloudAccounts()
            val screen = runner.startActivitySync(Intent(ctx, AccountActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as AccountActivity
            page = screen
            runner.waitForIdleSync()
            runner.runOnMainSync {
                val root = screen.findViewById<View>(android.R.id.content)
                fun labels(v: View): List<TextView> = when (v) {
                    is TextView -> listOf(v)
                    is ViewGroup -> (0 until v.childCount).flatMap { labels(v.getChildAt(it)) }
                    else -> emptyList()
                }
                fun find(text: String) = labels(root).single { it.text.toString().contains(text) }
                assertEquals(2, labels(root).count { it.text == "选择同步日历" })
                assertTrue(find("全部同步").text.contains("项目安排"))
                assertTrue(find("已选1个").text.contains("家庭"))
                // The demo uses only synthetic names, a reserved domain and no real credentials.
                val image = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                root.draw(Canvas(image))
                File(ctx.filesDir, "demo-accounts.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
                find("添加CalDAV账户").performClick()
                assertNotNull(find("登录并选择日历"))
                val inputs = labels(root).filterIsInstance<EditText>()
                assertEquals(3, inputs.size)
                assertTrue("New accounts must start with blank server and credentials", inputs.all { it.text.isEmpty() })
                find("取消").performClick()
                assertEquals(current, ctx.account.cloudAccounts())
                assertTrue(find("全部同步").text.contains("项目安排"))
            }
        } finally {
            runner.runOnMainSync { page?.finish() }
            runner.waitForIdleSync()
            ctx.account.edit().clear().commit()
            for (id in OfflineCalendars.ids(ctx) - before) {
                ctx.calendarsDB.getCalendarWithId(id)?.let { ctx.calendarsDB.deleteCalendars(listOf(it)) }
                OfflineCalendars.forget(ctx, id)
            }
            ctx.config.defaultCalendarId = initial
            ctx.config.displayCalendars = display
            ctx.config.quickFilterCalendars = quick
            ctx.updateWidgets()
        }
    }
}
