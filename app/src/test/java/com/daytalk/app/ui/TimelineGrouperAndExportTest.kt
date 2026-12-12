package com.daytalk.app.ui

import com.daytalk.app.core.MarkdownDiaryExporter
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.DailyBriefingEntity
import com.daytalk.app.data.MemoryItemEntity
import com.daytalk.app.data.TranscriptLineEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimelineGrouperAndExportTest {

    private fun line(id: Long, startSec: Long, text: String, playback: Boolean = false) = TranscriptLineEntity(
        id = id,
        chunkId = id,
        logicalDate = "2026-12-11",
        startAtMs = 1_700_000_000_000L + startSec * 1000L,
        endAtMs = 1_700_000_000_000L + (startSec + 4) * 1000L,
        text = text,
        isPlayback = playback,
    )

    @Test
    fun groupsNearbyTurnsAndOrdersNewestGroupFirstButChronologicalInside() {
        val input = listOf(
            line(4, 600, "第二轮第二句"),
            line(3, 550, "第二轮第一句"),
            line(2, 30, "第一轮第二句"),
            line(1, 10, "第一轮第一句"),
        )
        val groups = TimelineGrouper.groupLines(input, maxGapMs = 180_000L)
        assertEquals(2, groups.size)
        // Newest group first
        assertEquals(listOf("第二轮第一句", "第二轮第二句"), groups[0].lines.map { it.text })
        assertEquals(listOf("第一轮第一句", "第一轮第二句"), groups[1].lines.map { it.text })
    }

    @Test
    fun extractsSuggestedChineseHotwordFromUserEdit() {
        assertEquals("先看", TimelineGrouper.extractSuggestedHotword("今天现个样品吧", "今天先看样品吧"))
        assertEquals("李明", TimelineGrouper.extractSuggestedHotword("告诉黎明一下", "告诉李明一下"))
        assertEquals(null, TimelineGrouper.extractSuggestedHotword("完全一样", "完全一样"))
    }

    @Test
    fun extractsTechAndEmbeddedAliasRulesFromUserEdit() {
        assertEquals("杰米尼=>Gemini", TimelineGrouper.extractSuggestedHotword("今天试一下杰米尼接口", "今天试一下Gemini接口"))
        assertEquals("爱吐西=>I2C", TimelineGrouper.extractSuggestedHotword("排查一下爱吐西驱动", "排查一下I2C驱动"))
        assertEquals("一四批三二=>ESP32-S3", TimelineGrouper.extractSuggestedHotword("刷一四批三二固件", "刷ESP32-S3固件"))
    }

    @Test
    fun markdownExporterFormatsBriefingItemsBookmarksAndLines() {
        val md = MarkdownDiaryExporter.buildMarkdown(
            logicalDate = "2026-12-11",
            briefing = DailyBriefingEntity(
                logicalDate = "2026-12-11",
                oneLiner = "推进 DayTalk 双引擎与固件联调。",
                topThreeJson = """["完成双引擎离线转译","验证 GT8 实时字幕"]""",
                insight = "下午专注度最高。",
            ),
            events = emptyList(),
            items = listOf(
                MemoryItemEntity(
                    id = 1,
                    logicalDate = "2026-12-11",
                    kind = "MY_PROMISE",
                    content = "周五前给林哥发固件包",
                    counterparty = "林哥",
                ),
            ),
            bookmarks = listOf(
                BookmarkEntity(
                    id = 1,
                    createdAtMs = 1_700_000_050_000L,
                    logicalDate = "2026-12-11",
                    windowStartMs = 1_700_000_020_000L,
                    windowEndMs = 1_700_000_080_000L,
                    note = "关键参数",
                ),
            ),
            linesAsc = listOf(line(1, 10, "先看样品再定方案。")),
        )
        assertTrue(md.contains("# DayTalk 声音档案 · 2026-12-11"))
        assertTrue(md.contains("推进 DayTalk 双引擎与固件联调。"))
        assertTrue(md.contains("【我答应】周五前给林哥发固件包（林哥）"))
        assertTrue(md.contains("关键参数"))
        assertTrue(md.contains("先看样品再定方案。"))
    }
}
