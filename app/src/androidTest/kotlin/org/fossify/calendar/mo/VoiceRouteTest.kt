package org.fossify.calendar.mo

import android.content.*
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.fossify.calendar.R
import org.fossify.calendar.databases.EventsDatabase
import org.fossify.calendar.extensions.*
import org.fossify.calendar.models.CalendarEntity
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class VoiceRouteTest {
    private val runner = InstrumentationRegistry.getInstrumentation()
    private val ctx = runner.targetContext

    @Test fun systemInputWhileLauncherVisible() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("phoneTest") == "yes")
        check(ctx.packageName.endsWith(".debug") && !ctx.config.caldavSync && ctx.account.all.isEmpty())
        val resolver = ctx.contentResolver
        val originalDisplay = ctx.config.displayCalendars.toSet()
        val initialDefault = ctx.config.defaultCalendarId
        val db = EventsDatabase.getInstance(ctx)
        val dao = db.EventsDao()
        val dir = SERVER + UUID.randomUUID() + "/"
        val a = CloudBook(ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "A", 0xff4267df.toInt())), dir+"a/", "A")
        val b = CloudBook(ctx.calendarsDB.insertOrUpdate(CalendarEntity(null, "B", 0xffd84642.toInt())), dir+"b/", "B")
        val books = listOf(a,b)
        val previous = ctx.calDAVHelper.getCalDAVCalendars("",false).firstOrNull { VoiceInbox.owns(ctx,it) }
        val source = VoiceInbox.create(ctx)
        if (previous == null) assertEquals("日程日历 · 默认", source.displayName)
        val added = mutableListOf<android.net.Uri>()
        val date = LocalDate.now()
        fun insert(title: String, marked: Boolean, hour: Int = 9): android.net.Uri {
            val begin = date.atTime(hour,0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            return checkNotNull(resolver.insert(Events.CONTENT_URI, ContentValues().apply {
                put(Events.CALENDAR_ID, source.id)
                put(Events.TITLE, title)
                put(Events.DTSTART, begin)
                put(Events.DTEND, begin + 3600000)
                put(Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
                if (marked) put(Events.CUSTOM_APP_PACKAGE, "com.heytap.speechassist")
            })).also { added.add(it) }
        }
        fun await(description: String, condition: () -> Boolean) {
            val start = SystemClock.elapsedRealtime()
            while (!condition()) {
                assertTrue(description, SystemClock.elapsedRealtime() - start < 15000)
                SystemClock.sleep(80)
            }
        }
        fun rows(book: CloudBook) = dao.getAllEventsWithCalendarIds(listOf(book.id))
        try {
            ctx.account.edit().books(books,a).commit()
            ctx.config.displayCalendars = books.map { it.id.toString() }.toSet()
            ctx.chooseDefault(a.id)
            insert("历史日程不应上传",true)
            VoiceUpload.enable(ctx, source, false)
            assertFalse(ctx.config.caldavSync)
            assertNull(ctx.calendarsDB.getCalendarWithCalDAVCalendarId(source.id))
            insert("普通日程不应上传",false)
            val verifyHome = InstrumentationRegistry.getArguments().getString("verifyLauncher") == "yes"
            val ui = runner.uiAutomation
            // Optional visual measurement on the dedicated 1080x2400 emulator, widget at top.
            // Exclude status bar and clock. Save the frame for an independent check of the title.
            fun agendaPixels(screen: Bitmap): IntArray {
                val bitmap = screen.copy(Bitmap.Config.ARGB_8888,false)
                assertEquals(1080, bitmap.width)
                val pixels = IntArray(435*160)
                bitmap.getPixels(pixels,0,435,540,340,435,160)
                bitmap.recycle()
                return pixels
            }
            val before = if (verifyHome) {
                SystemClock.sleep(1300)
                agendaPixels(checkNotNull(ui.takeScreenshot()))
            } else null
            val start = SystemClock.elapsedRealtime()
            val meeting = insert("课题组例会",true)
            await("No direct event in A") { rows(a).size == 1 }
            val elapsed = SystemClock.elapsedRealtime() - start
            assertEquals("课题组例会",rows(a).single().title)
            assertTrue(rows(b).isEmpty())
            assertTrue(dao.getEventsFromCalDAVCalendar(org.fossify.calendar.helpers.CALDAV + "-" + source.id).isEmpty())
            if (before != null) {
                var frame: Bitmap? = null
                await("Home widget did not refresh") {
                    frame?.recycle()
                    frame = checkNotNull(ui.takeScreenshot())
                    val pixels = agendaPixels(frame!!)
                    pixels.count { (it and 0xffffff) == 0x4267df } > 80 &&
                        pixels.indices.count { pixels[it] != before[it] } > 1500
                }
                val widgetTime = SystemClock.elapsedRealtime() - start
                File(ctx.filesDir,"assistant-time.txt").writeText("roomMs=$elapsed widgetMs=$widgetTime")
                File(ctx.filesDir,"assistant-home.png").outputStream().use { frame!!.compress(Bitmap.CompressFormat.PNG,100,it) }
            }
            val old = rows(a).single().id
            resolver.update(meeting,ContentValues().apply { put(Events.TITLE,"项目例会") },null,null)
            await("not edited") { rows(a).singleOrNull()?.title=="项目例会" }
            assertEquals(old,rows(a).single().id)
            ctx.chooseDefault(b.id)
            insert("方案讨论",true,14)
            await("No direct event in B") { rows(b).size == 1 }
            repeat(2) { VoiceUpload.scan(ctx) }
            assertEquals("项目例会",rows(a).single().title)
            assertEquals("方案讨论",rows(b).single().title)
            assertEquals(1, db.voiceLinks().links(b.id).size)
            assertEquals(1, db.voiceLinks().links(a.id).size)
            val captured = mutableMapOf<String, Resource>()
            val mock = object : Remote {
                override fun list() = captured.toMap()
                override fun put(url:String, ics:String, etag:String?):Resource {
                    assertTrue(url.startsWith(b.url))
                    return Resource("\"ok\"",ics).also { captured[url]=it }
                }
                override fun gone(url:String) = false
                override fun delete(url:String,etag:String) = error("unexpected delete")
            }
            assertEquals(1, Sync(ctx,db,b.id,b.url,mock).run().pushed)
            assertEquals(0, Sync(ctx,db,b.id,b.url,mock).run().pushed)
            assertTrue(captured.values.single().ics.contains("方案讨论"))
            assertEquals(0, db.bindings().all(a.id).size)
            val offsets = listOf(-9L, -7L, -3L, 2L, 5L, 6L).filter { date.plusDays(it).month == date.month }
            for (delta in offsets) {
                val start = date.plusDays(delta).atTime(10,0).atZone(ZoneId.systemDefault()).toEpochSecond()
                dao.insertOrUpdate(org.fossify.calendar.models.Event(null, start, start + 1800, "标记测试", calendarId = a.id))
            }
            val night = ctx.createConfigurationContext(Configuration(ctx.resources.configuration).apply {
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            })
            val sizes = listOf(270 to 136, 320 to 136, 320 to 218, 356 to 136, 356 to 218)
            for (host in listOf(ctx, night)) for ((w,h) in sizes) {
                val remote = AgendaWidget().render(host,97,date,h,w,compact = h < 160)
                runner.runOnMainSync {
                    val root = remote.apply(host,FrameLayout(host))
                    val density = ctx.resources.displayMetrics.density
                    fun spec(dp: Int) = View.MeasureSpec.makeMeasureSpec((dp*density).toInt(), View.MeasureSpec.EXACTLY)
                    root.measure(spec(w),spec(h))
                    root.layout(0,0,root.measuredWidth,root.measuredHeight)
                    val month = root.findViewById<TextView>(R.id.mo_month)
                    assertTrue(month.text.startsWith(date.year.toString()))
                    assertTrue(month.paint.measureText(month.text.toString()) <= month.width - month.paddingStart - month.paddingEnd + 1)
                    val grid = root.findViewById<ViewGroup>(R.id.mo_grid)
                    val index = monthCells(date).indexOf(date)
                    val cell = (grid.getChildAt(1 + index / 7) as ViewGroup).getChildAt(index % 7)
                    val image = Bitmap.createBitmap(root.width,root.height,Bitmap.Config.ARGB_8888)
                    root.draw(Canvas(image))
                    val marker = cell.background as android.graphics.drawable.LayerDrawable
                    val circle = (marker.getDrawable(0) as android.graphics.drawable.LayerDrawable).getDrawable(0).bounds
                    val bar = marker.getDrawable(1).bounds
                    assertTrue(bar.width() >= 3 * bar.height())
                    assertTrue(kotlin.math.abs(bar.centerX() - circle.centerX()) <= 1)
                    assertTrue(bar.top > circle.centerY() && bar.bottom < circle.bottom)
                    assertTrue(cell.contentDescription.contains("有日程"))
                    val otherIndex = index + offsets.first().toInt()
                    val otherCell = (grid.getChildAt(1 + otherIndex / 7) as ViewGroup).getChildAt(otherIndex % 7) as TextView
                    val line = otherCell.compoundDrawables[3] as android.graphics.drawable.GradientDrawable
                    assertTrue(line.intrinsicWidth >= bar.width())
                    assertEquals(host.getColor(R.color.mo_widget_event_line), line.color!!.defaultColor)
                    assertEquals(android.graphics.Color.WHITE, (marker.getDrawable(1) as android.graphics.drawable.GradientDrawable).color!!.defaultColor)
                    assertNull((grid.getChildAt(0) as ViewGroup).getChildAt(0).let { (it as TextView).compoundDrawables[3] })
                    val container = root.findViewById<ViewGroup>(R.id.mo_items)
                    assertEquals(2,container.childCount)
                    assertEquals(0,container.getChildAt(0).top)
                    assertTrue(container.getChildAt(1).bottom <= container.height)
                    assertTrue(container.getChildAt(1).height < 48*density)
                    assertFalse(root.findViewById<TextView>(R.id.mo_day).contentDescription.toString().contains("农历"))
                    assertFalse(root.findViewById<TextView>(R.id.mo_more).text.contains(ChineseDates.get(ctx,date).lunar))
                    val file = if (w == 356) "assistant-widget-$h.png" else "assistant-$w-$h.png"
                    val output = if (host === night) "night-$file" else file
                    File(ctx.filesDir,output).outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
                }
            }
            VoiceUpload.enable(ctx, source, true)
            // Disable the process observer to exercise the independent JobScheduler subscription.
            SystemClock.sleep(1200)
            org.fossify.calendar.jobs.PhoneChanges.watch(ctx, false)
            insert("无标记专用入口",false,16)
            await("dedicated calendar unmarked event") { rows(b).size == 2 }
            assertTrue(rows(b).any { it.title=="无标记专用入口" })
            assertTrue(dao.getAllEvents().none { it.title.endsWith("不应上传") })
            assertFalse(ctx.config.caldavSync)
        } finally {
            VoiceUpload.disable(ctx)
            added.forEach { resolver.delete(it,null,null) }
            if (previous == null) {
                val url = ContentUris.withAppendedId(Calendars.CONTENT_URI,source.id.toLong()).buildUpon()
                    .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER,"true")
                    .appendQueryParameter(Calendars.ACCOUNT_NAME,source.accountName)
                    .appendQueryParameter(Calendars.ACCOUNT_TYPE,source.accountType).build()
                resolver.delete(url,null,null)
            }
            books.forEach { book ->
                db.voiceLinks().clear(book.id)
                db.bindings().all(book.id).forEach { db.bindings().remove(it) }
                val ids = rows(book).mapNotNull { it.id }
                ids.forEach { ctx.cancelPendingIntent(it) }
                if (ids.isNotEmpty()) dao.deleteEvents(ids)
                ctx.calendarsDB.deleteCalendars(listOf(ctx.calendarsDB.getCalendarWithId(book.id)!!))
            }
            ctx.account.edit().clear().commit()
            ctx.config.defaultCalendarId = initialDefault
            ctx.config.displayCalendars = originalDisplay
            ctx.updateWidgets()
        }
    }
}
