package com.daytalk.app.ui

import com.daytalk.app.data.TranscriptLineEntity

data class ConversationGroup(
    val id: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val lines: List<TranscriptLineEntity>,
    val isPlaybackHeavy: Boolean,
)

/**
 * 对话轮次聚合器 & 改字热词/术语别名提炼器（纯 JVM 可测）：
 * - 支持纯汉字同音词提炼（如 黎明 -> 李明 提炼「李明」）；
 * - 支持中英混读/嵌入式术语错听映射提炼（如 杰米尼 -> Gemini 提炼「杰米尼=>Gemini」，爱吐西 -> I2C 提炼「爱吐西=>I2C」）。
 */
object TimelineGrouper {

    fun groupLines(
        lines: List<TranscriptLineEntity>,
        maxGapMs: Long = 180_000L,
        maxLinesPerGroup: Int = 8,
    ): List<ConversationGroup> {
        if (lines.isEmpty()) return emptyList()
        val sortedAsc = lines.sortedWith(compareBy<TranscriptLineEntity> { it.startAtMs }.thenBy { it.id })
        val groupsAsc = mutableListOf<ConversationGroup>()

        var bucket = mutableListOf<TranscriptLineEntity>()
        for (line in sortedAsc) {
            if (bucket.isEmpty()) {
                bucket.add(line)
                continue
            }
            val prev = bucket.last()
            val gap = line.startAtMs - prev.endAtMs.coerceAtLeast(prev.startAtMs)
            val sameType = prev.isPlayback == line.isPlayback
            if (gap <= maxGapMs && sameType && bucket.size < maxLinesPerGroup) {
                bucket.add(line)
            } else {
                groupsAsc.add(toGroup(bucket))
                bucket = mutableListOf(line)
            }
        }
        if (bucket.isNotEmpty()) {
            groupsAsc.add(toGroup(bucket))
        }
        return groupsAsc.reversed()
    }

    private fun toGroup(bucket: List<TranscriptLineEntity>): ConversationGroup {
        val first = bucket.first()
        val last = bucket.last()
        val playbackCount = bucket.count { it.isPlayback }
        return ConversationGroup(
            id = "grp_${first.id}_${last.id}",
            startAtMs = first.startAtMs,
            endAtMs = last.endAtMs.coerceAtLeast(last.startAtMs),
            lines = bucket.toList(),
            isPlaybackHeavy = playbackCount * 2 >= bucket.size,
        )
    }

    /**
     * 对比修改前后文本，智能提炼可反哺个人词典的条目：
     * - 若改成了英文/数字技术术语（如 Gemini、ESP32、I2C）且原误听片段为 2..8 字符，提炼 `误听=>标准词` 别名规则；
     * - 否则若为 2..6 字汉字修正，提炼汉字同音热词。
     */
    fun extractSuggestedHotword(original: String, edited: String): String? {
        val a = original.trim()
        val b = edited.trim()
        if (a == b || b.length < 2) return null

        var prefix = 0
        val minLen = minOf(a.length, b.length)
        while (prefix < minLen && a[prefix] == b[prefix]) prefix++

        var suffix = 0
        while (suffix < minLen - prefix && a[a.length - 1 - suffix] == b[b.length - 1 - suffix]) suffix++

        val origSpan = a.substring(prefix, (a.length - suffix).coerceAtLeast(prefix)).trim()
        val newSpan = b.substring(prefix, (b.length - suffix).coerceAtLeast(prefix)).trim()

        // 1) 英文/数字/嵌入式术语修正（例如 杰米尼 -> Gemini、爱吐西 -> I2C、一四批三二 -> ESP32-S3）
        val hasAsciiTerm = newSpan.any { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }
        val cleanTechTerm = newSpan.filter { it.isLetterOrDigit() || it == '-' || it == '_' || it == '+' }
        if (hasAsciiTerm && cleanTechTerm.length in 2..20) {
            return if (origSpan.length in 2..8 && origSpan != cleanTechTerm) {
                "$origSpan=>$cleanTechTerm"
            } else {
                cleanTechTerm
            }
        }

        // 2) 纯汉字同音修正（保持原有 2..6 字提炼逻辑）
        val changedHan = newSpan.filter { it.code in 0x4E00..0x9FFF }
        if (changedHan.length in 2..6) return changedHan

        if (changedHan.length == 1) {
            val rightEnd = (b.length - suffix + 1).coerceAtMost(b.length)
            val rightCand = b.substring(prefix, rightEnd).filter { it.code in 0x4E00..0x9FFF }
            if (rightCand.length in 2..6) return rightCand
            val leftStart = (prefix - 1).coerceAtLeast(0)
            val leftCand = b.substring(leftStart, b.length - suffix).filter { it.code in 0x4E00..0x9FFF }
            if (leftCand.length in 2..6) return leftCand
        }
        return null
    }
}
