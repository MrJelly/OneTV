package com.tvbridge.app

import java.io.File
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeCalendarTest {
    @Test
    fun displaysSeasonalDaysAndHolidaysFromPackagedData() {
        val fixture = File("src/main/assets/one-calendar-2020-2100.pak")
        val calendar = fixture.inputStream().use(HomeCalendar::read)
        val dates = mapOf(
            "2026-12-03" to "农历十月廿五",
            "2026-12-07" to "农历十月廿九 · 大雪",
            "2026-12-22" to "农历十一月十四 · 冬至",
            "2026-12-23" to "农历十一月十五 · 一九第2天",
            "2026-12-31" to "农历十一月廿三 · 二九第1天",
            "2026-02-17" to "农历正月初一 · 春节",
            "2026-08-01" to "农历六月十九 · 中伏第8天"
        )
        dates.forEach { (date, expected) ->
            assertEquals(date, expected, calendar.labelAt(LocalDate.parse(date).toEpochDay()))
        }
    }
}
