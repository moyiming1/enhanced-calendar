package org.fossify.calendar.mo

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import org.fossify.calendar.activities.SettingsActivity
import org.fossify.calendar.databinding.ActivitySettingsBinding
import org.fossify.calendar.extensions.updateWidgets
import org.fossify.calendar.helpers.HolidayHelper
import org.fossify.calendar.helpers.IcsImporter
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Fetch only public day flags, never event data or account credentials. */
internal object HolidayUpdates {
    const val path = "holidays/CN/public.ics"
    private val dateCode = DateTimeFormatter.BASIC_ISO_DATE
    private val client by lazy { OkHttpClient.Builder().followRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).build() }
    private val requiredNames = setOf("元旦", "春节", "清明节", "劳动节", "端午节", "中秋节", "国庆节")
    private val names = requiredNames + setOf("国庆节、中秋节", "中秋节、国庆节")
    private val hosts = listOf("https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/",
        "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("mo_public_days", Context.MODE_PRIVATE)
    fun version(ctx: Context) = prefs(ctx).getString("revision", "").orEmpty()
    fun status(ctx: Context) = prefs(ctx).getString("status", null)
        ?: "已内置2024–2027年安排 · 轻点检查更新"

    internal fun parse(year: Int, body: String): Map<LocalDate, Pair<String, String>> {
        val doc = JSONObject(body)
        require(doc.getInt("year") == year)
        val papers = doc.getJSONArray("papers")
        require((0 until papers.length()).any { papers.getString(it).startsWith("https://www.gov.cn/") })
        val rows = doc.getJSONArray("days")
        require(rows.length() in 25..65)
        val days = sortedMapOf<LocalDate, Pair<String, String>>()
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            val date = LocalDate.parse(row.getString("date"))
            val name = row.getString("name")
            val off = row.get("isOffDay") as Boolean
            require(date.year == year && name in names)
            require(days.put(date, (if (off) "休" else "班") to name) == null)
        }
        require(days[LocalDate.of(year,1,1)]?.first == "休" && days[LocalDate.of(year,10,1)]?.first == "休")
        require(requiredNames.all { holiday -> days.values.any { it.first == "休" && it.second.contains(holiday) } })
        return days
    }

    private fun fetch(year: Int): String? = fetchFromMirrors(year) { url ->
        client.newCall(Request.Builder().url(url).build()).execute().use { res ->
            if (res.code == 404) return@use null
            if (!res.isSuccessful) throw IOException()
            val body = checkNotNull(res.body)
            require(!body.source().request(128 * 1024L))
            body.string()
        }
    }

    internal fun fetchFromMirrors(year: Int, request: (String) -> String?): String? {
        var missing = false
        var invalid = false
        for (host in hosts) {
            val json = try { request("$host$year.json") } catch (_: IOException) { continue }
                catch (_: Exception) { invalid = true; continue }
            if (json == null) {
                missing = true
                continue
            }
            try {
                parse(year, json)
                return json
            } catch (_: Exception) { invalid = true }
        }
        if (missing && !invalid) return null
        throw IOException("Holiday mirrors unavailable or invalid")
    }

    // Both the view overlay and the optional reminder subscription use this one snapshot.
    fun calendar(ctx: Context): java.io.InputStream {
        val content = prefs(ctx).getString("ics", null) ?: return ctx.assets.open(path)
        return content.byteInputStream()
    }

    private fun merge(ctx: Context, replies: Map<Int, String>): String {
        val entries = sortedMapOf<LocalDate, Pair<String,String>>()
        var date: LocalDate? = null
        ctx.assets.open(path).bufferedReader().forEachLine { line ->
            when {
                line.startsWith("DTSTART;VALUE=DATE:") -> date = LocalDate.parse(line.substringAfter(':'), dateCode)
                line.startsWith("X-MO-DAY:") -> {
                    val (flag, title) = line.substringAfter(':').split(',')
                    entries[checkNotNull(date)] = flag to title
                }
            }
        }
        for ((year, body) in replies) {
            val original = entries.filterKeys { it.year == year }
            val days = parse(year, body)
            entries.keys.removeAll(original.keys)
            days.forEach { (d, item) ->
                val old = original[d]
                entries[d] = if (item.first == "休" && old?.first == "法") old else item
            }
        }
        return buildString {
            append("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nCALSCALE:GREGORIAN\r\nPRODID:-//日程日历//CN\r\n")
            for ((d, item) in entries) {
                val (flag, name) = item
                val label = when (flag) { "法" -> "法定节假日"; "班" -> "调休补班"; else -> "放假" }
                val code = d.format(dateCode)
                append("BEGIN:VEVENT\r\nUID:mo-cn-$code@mocalendar\r\nSUMMARY:$name · $label\r\n")
                append("DTSTAMP:20261105T120000Z\r\nDTSTART;VALUE=DATE:$code\r\nDTEND;VALUE=DATE:")
                append(d.plusDays(1).format(dateCode))
                append("\r\nX-MO-DAY:$flag,$name\r\nTRANSP:TRANSPARENT\r\nEND:VEVENT\r\n")
            }
            append("END:VCALENDAR\r\n")
        }
    }

    @Synchronized
    fun update(ctx: Context, year: Int = LocalDate.now(ZoneId.of("Asia/Shanghai")).year,
               download: (Int) -> String? = ::fetch): String {
        val result = (year..year + 1).associateWith { y -> runCatching {
            download(y)?.also { parse(y, it) }
        } }
        val received = result.mapNotNull { (y,r) -> r.getOrNull()?.let { y to it } }.toMap()
        if (result.values.all { it.isFailure }) throw IOException("No validated data")
        val prefs = prefs(ctx)
        val status = result.entries.joinToString("，") { (y, r) ->
            when {
                r.isFailure -> "${y}年更新失败，保留原数据"
                r.getOrNull() == null -> "${y}年暂无新数据"
                else -> "${y}年已核对"
            }
        } + "\n" + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date()) + " · holiday-cn"
        if (received.isEmpty()) {
            check(prefs.edit().putString("status", status).commit())
            return status
        }
        val years = prefs.all.keys.mapNotNull { it.toIntOrNull() }.associateWith { prefs.getString(it.toString(), "")!! }
        val merged = merge(ctx, years + received)
        val version = java.util.UUID.nameUUIDFromBytes(merged.toByteArray()).toString()
        val editor = prefs.edit()
        received.forEach { (y,raw) -> editor.putString(y.toString(), raw) }
        synchronized(HolidayHelper.lock) {
            check(editor.putString("revision", version).putString("status", status).putString("ics", merged).commit())
            ChineseDates.reload()
        }
        ctx.updateWidgets()
        return status
    }
}

internal fun SettingsActivity.setupChineseCalendar(binding: ActivitySettingsBinding) = with(binding) {
    val ctx = this@setupChineseCalendar
    moLunarSwitch.isChecked = ChineseDates.showLunar(ctx)
    moLunarSwitch.styleToggle()
    fun describe() {
        moLunarRow.contentDescription = "显示农历，" + if (moLunarSwitch.isChecked) "已开启" else "已关闭"
    }
    describe()
    moLunarRow.setOnClickListener {
        moLunarSwitch.toggle()
        ctx.getSharedPreferences("mo_display", Context.MODE_PRIVATE).edit()
            .putBoolean("show_lunar", moLunarSwitch.isChecked).apply()
        describe()
    }
    if (moHolidayRefresh.isEnabled) moHolidayStatus.text = HolidayUpdates.status(ctx)
    moHolidayRefresh.setOnClickListener {
        it.isEnabled = false
        moHolidayStatus.text = "正在核对今年和明年的放假、补班日期…"
        thread {
            val message = runCatching {
                val result = HolidayUpdates.update(ctx.applicationContext)
                if (HolidayHelper(ctx).refreshIfNeeded() == IcsImporter.ImportResult.IMPORT_FAIL)
                    result + "\n节假日提醒更新失败，请重试" else result
            }.getOrElse { "更新失败，已保留原数据。请检查网络后重试。" }
            ctx.runOnUiThread {
                if (!ctx.isDestroyed) {
                    moHolidayRefresh.isEnabled = true
                    moHolidayStatus.text = message
                }
            }
        }
    }
}
