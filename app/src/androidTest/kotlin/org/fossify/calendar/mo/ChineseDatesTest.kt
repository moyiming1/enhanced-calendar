package org.fossify.calendar.mo

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
class ChineseDatesTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private fun at(day: String) = ChineseDates.get(ctx, day)

    @Test fun lunarDatesAndWorkWeekends() {
        assertEquals("除夕", at("20270205").short)
        assertEquals("正月初一", at("20270206").lunar)
        assertEquals("元宵节", at("20270220").short)
        assertEquals("闰六月初一", at("20250725").lunar)
        assertEquals("闰冬月初一", at("20331222").lunar)
        assertTrue(at("20260925").legal)
        assertEquals("中秋节", at("20260925").short)
        assertEquals("班", at("20270214").badge)
        assertEquals("休", at("20270213").badge)
        assertFalse(at("20270213").legal)
        assertTrue(at("20270206").legal)
        assertEquals("", at("20280214").badge)
    }

    @Test fun annualNoticeCounts() {
        val expected = mapOf(2024 to listOf(11,30,8), 2025 to listOf(13,28,5),
            2026 to listOf(13,33,6), 2027 to listOf(13,29,5))
        expected.forEach { (year, counts) ->
            val first = LocalDate.of(year, 1, 1)
            val days = (0 until first.lengthOfYear()).map { ChineseDates.get(ctx, first.plusDays(it.toLong())) }
            assertEquals(counts, listOf(days.count { it.legal }, days.count { it.badge == "休" }, days.count { it.badge == "班" }))
        }
    }

    @Test fun validateWholeYearBeforeReplacingHolidays() {
        val entries = org.json.JSONArray()
        var day = LocalDate.of(2027,1,1)
        while (day.year==2027) {
            val item = ChineseDates.get(ctx,day)
            if (item.badge.isNotBlank()) {
                val title = when (day.monthValue) {
                    1 -> if (day.dayOfMonth < 4) "元旦" else "春节"
                    2 -> "春节"
                    4 -> "清明节"
                    5 -> "劳动节"
                    6 -> "端午节"
                    9 -> if (day.dayOfMonth < 20) "中秋节" else "国庆节"
                    else -> "国庆节"
                }
                entries.put(org.json.JSONObject().put("name",title).put("date",day.toString()).put("isOffDay",item.badge=="休"))
            }
            day=day.plusDays(1)
        }
        val json = org.json.JSONObject().put("year",2027).put("days",entries)
            .put("papers",org.json.JSONArray().put("https://www.gov.cn/zhengce/"))
        val fromBackup = HolidayUpdates.fetchFromMirrors(2027) { url ->
            if ("githubusercontent" in url) null else json.toString()
        }
        assertEquals(json.toString(), fromBackup)
        val parsed=HolidayUpdates.parse(2027,json.toString())
        assertEquals(34,parsed.size)
        assertEquals("班",parsed[LocalDate.of(2027,2,14)]!!.first)
        assertTrue(runCatching { HolidayUpdates.parse(2028,json.toString()) }.isFailure)
        entries.put(entries.get(0))
        assertTrue(runCatching { HolidayUpdates.parse(2027,json.toString()) }.isFailure)
        json.put("days",org.json.JSONArray())
        assertTrue(runCatching { HolidayUpdates.parse(2027,json.toString()) }.isFailure)
    }
}
