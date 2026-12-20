package org.fossify.calendar.mo

import android.content.Context
import android.icu.util.Calendar
import android.icu.util.ChineseCalendar
import android.icu.util.TimeZone
import android.util.LruCache
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class ChineseDay(val lunar: String, val short: String, val badge: String, val detail: String,
                               val festive: Boolean, val legal: Boolean, val holiday: String)

internal object ChineseDates {
    fun showLunar(context: Context) = context.getSharedPreferences("mo_display", Context.MODE_PRIVATE)
        .getBoolean("show_lunar", true)

    fun displayState(context: Context) = showLunar(context).toString() + HolidayUpdates.version(context)

    @Synchronized
    fun reload() {
        cache.evictAll()
        holidays.clear()
    }

    private val zone = ZoneId.of("Asia/Shanghai")
    private val lunar = ChineseCalendar(TimeZone.getTimeZone(zone.id), Locale.CHINA)
    private val cache = LruCache<LocalDate, ChineseDay>(512)
    private data class Month(val number: Int, val length: Int)
    private val boundaries = java.util.TreeMap<Long, Month>()
    private val holidays = mutableMapOf<LocalDate, Pair<String, String>>()
    private val digits = "一二三四五六七八九十"
    private val months = "正二三四五六七八九十冬腊"
    private val formatter = DateTimeFormatter.BASIC_ISO_DATE

    // The optional reminder subscription and the built-in display share the same dated source.
    // State Council annual notices 2024–2027. Never repeat a substitute workday in another year.
    private fun load(context: Context) {
        // Some Android ICU versions place the 2027 new moon one day late.
        context.assets.open("chinese-months.csv").bufferedReader().forEachLine { row ->
            val (code, number, length) = row.split(',')
            val start = LocalDate.of(code.take(4).toInt(), code.substring(4, 6).toInt(), code.takeLast(2).toInt())
            boundaries[start.toEpochDay()] = Month(number.toInt(), length.toInt())
        }
        HolidayUpdates.calendar(context).bufferedReader().useLines { lines ->
            var date: LocalDate? = null
            for (line in lines) when {
                line.startsWith("DTSTART;VALUE=DATE:") -> date = LocalDate.parse(line.substringAfter(':'), formatter)
                line.startsWith("X-MO-DAY:") -> {
                    val (kind, name) = line.substringAfter(':').split(',')
                    holidays[checkNotNull(date)] = kind to name
                }
            }
        }
    }

    fun get(context: Context, code: String) = get(context, LocalDate.parse(code, formatter))

    @Synchronized
    fun get(context: Context, date: LocalDate): ChineseDay {
        cache.get(date)?.let { return it }
        if (holidays.isEmpty()) load(context)
        val epoch = date.toEpochDay()
        val first = boundaries.floorEntry(epoch)
        val d: Int
        val m: Int
        val leap: Boolean
        val length: Int
        if (first != null && epoch - first.key < first.value.length) {
            d = (epoch - first.key).toInt() + 1
            m = kotlin.math.abs(first.value.number)
            leap = first.value.number < 0
            length = first.value.length
        } else {
            lunar.timeInMillis = date.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
            m = lunar.get(Calendar.MONTH) + 1
            d = lunar.get(Calendar.DAY_OF_MONTH)
            leap = lunar.get(Calendar.IS_LEAP_MONTH) != 0
            length = lunar.getActualMaximum(Calendar.DAY_OF_MONTH)
        }
        val month = (if (leap) "闰" else "") + months[m - 1] + "月"
        val day = when (d) {
            10 -> "初十"
            20 -> "二十"
            30 -> "三十"
            else -> "初十廿"[d / 10].toString() + digits[d % 10 - 1]
        }
        val (kind, name) = holidays[date] ?: ("" to "")
        val festival = when {
            date.monthValue == 1 && date.dayOfMonth == 1 -> "元旦"
            date.monthValue == 5 && date.dayOfMonth == 1 -> "劳动节"
            date.monthValue == 10 && date.dayOfMonth == 1 -> "国庆节"
            kind == "法" && name == "清明节" -> name
            m == 12 && d == length -> "除夕"
            leap -> ""
            else -> when (m * 100 + d) {
                101 -> "春节"
                115 -> "元宵节"
                505 -> "端午节"
                707 -> "七夕"
                815 -> "中秋节"
                909 -> "重阳节"
                1208 -> "腊八节"
                else -> ""
            }
        }
        val badge = when (kind) { "班" -> "班"; "" -> ""; else -> "休" }
        val caption = when (kind) {
            "班" -> name + "调休补班"
            "法" -> (if (festival == "除夕") festival else name) + " · 法定节假日"
            "休" -> (if (festival.isNotEmpty()) festival else name) + "放假"
            else -> festival
        }
        val text = month + day
        val result = ChineseDay(text, festival.ifEmpty { if (d == 1) month else day }, badge,
            "农历" + text + (if (caption.isEmpty()) "" else "  ·  $caption"), festival.isNotEmpty(), kind == "法", if (kind.isNotEmpty()) caption else "")
        cache.put(date, result)
        return result
    }
}
