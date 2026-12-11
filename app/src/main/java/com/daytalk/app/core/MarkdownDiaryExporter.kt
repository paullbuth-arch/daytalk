package com.daytalk.app.core

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.DailyBriefingEntity
import com.daytalk.app.data.MemoryEventEntity
import com.daytalk.app.data.MemoryItemEntity
import com.daytalk.app.data.TranscriptLineEntity
import org.json.JSONArray
import java.io.File

/**
 * 纯本地只读 Markdown 日记导出器（可一键粘贴进 Obsidian / 飞书 / 微信，零云同步风险）。
 */
object MarkdownDiaryExporter {

    fun buildMarkdown(
        logicalDate: String,
        briefing: DailyBriefingEntity?,
        events: List<MemoryEventEntity>,
        items: List<MemoryItemEntity>,
        bookmarks: List<BookmarkEntity>,
        linesAsc: List<TranscriptLineEntity>,
    ): String = buildString {
        appendLine("# DayTalk 声音档案 · $logicalDate")
        appendLine()
        appendLine("> 100% 本地生成与留存 · 共收录 ${linesAsc.size} 条原话")
        appendLine()

        if (briefing != null) {
            appendLine("## 3 分钟每日简报")
            appendLine()
            appendLine("**今日一句话**：${briefing.oneLiner}")
            appendLine()
            val topThree = parseStringArray(briefing.topThreeJson)
            if (topThree.isNotEmpty()) {
                topThree.forEachIndexed { idx, point ->
                    appendLine("${idx + 1}. $point")
                }
                appendLine()
            }
            if (briefing.insight.isNotBlank()) {
                appendLine("- 洞察：${briefing.insight}")
                appendLine()
            }
        }

        if (items.isNotEmpty()) {
            appendLine("## 承诺、待办与盲区")
            appendLine()
            for (item in items) {
                val mark = if (item.status == "DONE") "x" else " "
                val tag = when (item.kind) {
                    "MY_PROMISE" -> "我答应"
                    "THEIR_PROMISE" -> "对方答应"
                    "CONFUSION" -> "没听懂"
                    "IDEA" -> "灵感"
                    else -> "待办"
                }
                val cp = if (item.counterparty.isNotBlank()) "（${item.counterparty}）" else ""
                appendLine("- [$mark] 【$tag】${item.content}$cp")
                if (item.explanation.isNotBlank()) {
                    appendLine("  - 说明：${item.explanation}")
                }
            }
            appendLine()
        }

        if (events.isNotEmpty()) {
            appendLine("## 关键事件脉络")
            appendLine()
            for (ev in events) {
                val range = "${LogicalClock.formatHm(ev.startAtMs)}–${LogicalClock.formatHm(ev.endAtMs)}"
                appendLine("### [$range] ${ev.title}（${ev.scene}）")
                appendLine(ev.summary)
                appendLine()
            }
        }

        if (bookmarks.isNotEmpty()) {
            appendLine("## 重点打点（✦ 记一下）")
            appendLine()
            for (bm in bookmarks) {
                val note = bm.note.ifBlank { "保护前后 30s 原声" }
                appendLine("- **${LogicalClock.formatHms(bm.createdAtMs)}** $note")
            }
            appendLine()
        }

        appendLine("## 原话时间轴")
        appendLine()
        if (linesAsc.isEmpty()) {
            appendLine("（当日暂无转写原话）")
        } else {
            for (line in linesAsc) {
                val t = LogicalClock.formatHms(line.startAtMs)
                val pb = if (line.isPlayback) " [外放]" else ""
                appendLine("- **$t** ${line.speakerName}$pb：${line.cloudText ?: line.text}")
            }
        }
    }.trimEnd()

    fun saveCopyAndShare(context: Context, logicalDate: String, markdown: String): File {
        val dir = File(context.filesDir, "exports").apply { mkdirs() }
        val outFile = File(dir, "daytalk_$logicalDate.md")
        outFile.writeText(markdown, Charsets.UTF_8)

        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("DayTalk $logicalDate", markdown))

        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "DayTalk 声音档案 $logicalDate")
            putExtra(Intent.EXTRA_TEXT, markdown)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(send, "导出 $logicalDate Markdown 档案").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
        return outFile
    }

    private fun parseStringArray(json: String): List<String> = runCatching {
        val arr = JSONArray(json)
        List(arr.length()) { arr.optString(it) }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())
}
