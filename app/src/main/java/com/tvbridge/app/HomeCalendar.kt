package com.tvbridge.app

import android.content.Context
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

internal class HomeCalendar private constructor(
    private val dayCount: Int,
    private val tables: List<Table>
) {
    private data class Table(val labels: List<String>, val offsets: IntArray, val codes: IntArray) {
        fun indexAt(day: Int): Int {
            val index = offsets.binarySearch(day)
            return if (index >= 0) index else -index - 2
        }

        fun label(index: Int): String = labels[codes[index]]
    }

    fun labelAt(epochDay: Long): String {
        val offset = epochDay - 18262L
        if (offset < 0 || offset >= dayCount) return ""
        val day = offset.toInt() + 31
        val months = tables[0]
        val monthIndex = months.indexAt(day)
        val lunarDay = day - months.offsets[monthIndex]
        val lunar = "农历${months.label(monthIndex)}${dayNames[lunarDay]}"
        val events = tables[1]
        val event = events.offsets.binarySearch(day)
        if (event >= 0) return "$lunar · ${events.label(event).substringBefore('·')}"
        for (table in tables.drop(2)) {
            val index = table.indexAt(day)
            val label = table.label(index)
            if (label.isNotEmpty()) return "$lunar · ${label}第${day - table.offsets[index] + 1}天"
        }
        return lunar
    }

    companion object {
        private val dayNames = "初一 初二 初三 初四 初五 初六 初七 初八 初九 初十 十一 十二 十三 十四 十五 十六 十七 十八 十九 二十 廿一 廿二 廿三 廿四 廿五 廿六 廿七 廿八 廿九 三十".split(' ')

        fun load(context: Context): HomeCalendar =
            context.assets.open("one-calendar-2020-2100.pak").use(::read)

        internal fun read(compressed: InputStream): HomeCalendar {
            val bytes = GZIPInputStream(compressed).use { it.readBytes() }
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            check(data.int == 0x3143544f)
            check(data.short.toInt() == 2020)
            val days = data.short.toInt() and 0xffff
            val counts = List(4) { data.short.toInt() and 0xffff }
            val labels = List(4) {
                List(data.get().toInt() and 0xff) {
                    val item = ByteArray(data.get().toInt() and 0xff)
                    data.get(item)
                    item.toString(Charsets.UTF_8)
                }
            }
            return HomeCalendar(days, counts.mapIndexed { index, count ->
                val offsets = IntArray(count)
                val codes = IntArray(count)
                var day = 0
                repeat(count) { item ->
                    day += data.short.toInt() and 0xffff
                    offsets[item] = day
                    codes[item] = data.get().toInt() and 0xff
                }
                Table(labels[index], offsets, codes)
            })
        }
    }
}
