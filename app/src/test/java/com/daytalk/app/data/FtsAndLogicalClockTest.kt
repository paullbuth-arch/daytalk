package com.daytalk.app.data

import com.daytalk.app.core.LogicalClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class FtsAndLogicalClockTest {

    @Test
    fun bigramTokenizerMatchesSqlContractAndAvoidsFtsParentheses() {
        val toks = FtsSqlBuilder.tokenizeForFts("真我GT8不错，A")
        assertEquals(listOf("真我", "gt8", "不错", "a"), toks)

        val match = FtsSqlBuilder.buildSafeFtsMatchQuery("真我GT8 中文检索")
        assertEquals("真我 gt8 中文 文检 检索", match)
        assertFalse(match!!.contains("("))
        assertFalse(match.contains("AND"))

        // 单汉字走精确回退，避免低效单字 FTS 匹配
        assertNull(FtsSqlBuilder.buildSafeFtsMatchQuery("我"))
    }

    @Test
    fun exactSubstringFilterEliminatesBigramFalsePositives() {
        val text = "今天我们在会议上讨论了方案一，明天继续推进落地"
        assertTrue(FtsSqlBuilder.matchesAllTermsExact(text, "会议 方案一"))
        // 虽然“今天”“继续”都存在，但“今天继续”并不连续出现
        assertFalse(FtsSqlBuilder.matchesAllTermsExact(text, "今天继续"))
    }

    @Test
    fun logicalClockRespectsFourAmBoundary() {
        val zone = ZoneId.of("Asia/Shanghai")
        val at0359 = ZonedDateTime.of(2026, 12, 12, 3, 59, 0, 0, zone).toInstant().toEpochMilli()
        val at0400 = ZonedDateTime.of(2026, 12, 12, 4, 0, 0, 0, zone).toInstant().toEpochMilli()

        assertEquals("2026-12-11", LogicalClock.logicalDateOf(at0359, boundaryHour = 4, zone = zone))
        assertEquals("2026-12-12", LogicalClock.logicalDateOf(at0400, boundaryHour = 4, zone = zone))
    }

    @Test
    fun displayDateWithWeekdayFormatsNaturalChineseHeader() {
        assertEquals("12月15日 · 周二", LogicalClock.formatDisplayDateWithWeekday("2026-12-15"))
        assertEquals("1月1日 · 周四", LogicalClock.formatDisplayDateWithWeekday("2026-01-01"))
        assertEquals("invalid", LogicalClock.formatDisplayDateWithWeekday("invalid"))
    }
}
