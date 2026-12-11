package com.daytalk.app.ui

import com.daytalk.app.data.TranscriptLineEntity

data class ConversationGroup(
    val id: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val lines: List<TranscriptLineEntity>, // 卡片内部按时间正序排列，符合自然阅读对话习惯
    val isPlaybackHeavy: Boolean,
)

/**
 * 对话轮次聚合器 & 改字热词提炼器（纯 JVM 可测）：
 * - 将 3 分钟内的连续原话聚合为 1 张紧凑对话卡片（每卡上限 8 句），告别满屏零散单句大卡；
 * - 卡片列表按最新对话置顶，单卡内部按时间正序呈现，符合人类阅读对话习惯。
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
     * 对比用户修改前后的句子，提取被改对的核心 2..6 字汉字词，供「一键加入个人词典」反哺。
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

        val changedSpan = b.substring(prefix, (b.length - suffix).coerceAtLeast(prefix))
            .filter { it.code in 0x4E00..0x9FFF }
        if (changedSpan.length in 2..6) return changedSpan

        // 若只改了 1 个汉字，优先向右扩 1 字组成 2 字词（如 黎明 -> 李明），若在句末则向左扩 1 字
        if (changedSpan.length == 1) {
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
