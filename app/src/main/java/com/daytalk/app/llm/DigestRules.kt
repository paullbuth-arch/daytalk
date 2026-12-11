package com.daytalk.app.llm

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * 程序兜底 AI 纪律（"结构由程序保证，模型只负责语言"）：
 * 1. 22 天预计算日期星期对照表（-7..+14），彻底根治端侧小模型算错星期和相对日期；
 * 2. 100% 由代码确定性计算 attributionUncertain，不信任 LLM 自报说话人把握度；
 * 3. 净化泄露的「说话人1 / 说话人2」匿名标签；
 * 4. 2 级引用清洗（两轮正则防御嵌套伪造，防止剥离非法 [^99] 意外拼出合法 [^1]）。
 */
object DigestRules {
    private val dateFmt = DateTimeFormatter.ISO_LOCAL_DATE

    fun build22DayCalendar(today: LocalDate): String {
        val sb = StringBuilder()
        sb.appendLine("【日期对照表（严禁自行推算星期，必须直接查表）】")
        for (offset in -7..14) {
            val d = today.plusDays(offset.toLong())
            val wd = chineseWeekday(d.dayOfWeek)
            val rel = when (offset) {
                -2 -> "前天"
                -1 -> "昨天"
                0 -> "今天"
                1 -> "明天"
                2 -> "后天"
                else -> ""
            }
            val suffix = if (rel.isNotEmpty()) "（$rel）" else ""
            sb.appendLine("${d.format(dateFmt)} $wd$suffix")
        }
        return sb.toString().trimEnd()
    }

    /**
     * 代码确定性归属置信度判断：仅当源原话已由声纹或人工确认为机主「我」时，归属才确定。
     */
    fun computeAttributionUncertain(
        speakerName: String?,
        isOwnerConfirmed: Boolean,
        isManualSpeaker: Boolean,
    ): Boolean {
        if (isOwnerConfirmed || isManualSpeaker) return false
        return speakerName != "我"
    }

    /**
     * 净化模型输出中可能泄露的匿名编号（说话人1、说话人 2 等）。
     */
    fun cleanAnonymousSpeakers(text: String): String {
        var result = text
        result = Regex("说话人\\s*1").replace(result, "对方")
        result = Regex("说话人\\s*2").replace(result, "另一人")
        result = Regex("说话人\\s*\\d+").replace(result, "有人")
        return result
    }

    /**
     * 剥离越界或非法引用标记 [^n]，并做第二轮清理防御如 [[^99]^1] 剥离内层后意外拼出合法 [^1] 的漏洞。
     */
    fun sanitizeCitations(answer: String, validMaxRef: Int): SanitizedAnswer {
        val citeRegex = Regex("\\[\\^(\\d+)]")
        val kept = LinkedHashSet<Int>()
        var strippedCount = 0

        // 第一轮：用零宽哨兵替换非法引用，避免剥离内层 [^99] 后把外层 [[^99]^1] 或 [^[^99]1] 拼成合法 [^1]
        val sentinel = "\u0000"
        val pass1 = citeRegex.replace(answer) { m ->
            val n = m.groupValues[1].toIntOrNull() ?: -1
            if (n in 1..validMaxRef) {
                kept.add(n)
                m.value
            } else {
                strippedCount++
                sentinel
            }
        }

        // 第二轮：清除被哨兵暴露出的嵌套伪造外框，再移除哨兵
        val nestedForgedRegex = Regex("\\[\\^?(?:\\u0000\\^?\\d+|\\d+\\u0000)]")
        val pass2 = nestedForgedRegex.replace(pass1) {
            strippedCount++
            ""
        }
        val cleaned = pass2.replace(sentinel, "")
        return SanitizedAnswer(text = cleaned.trim(), validRefs = kept.toList(), strippedInvalidCount = strippedCount)
    }

    data class SanitizedAnswer(
        val text: String,
        val validRefs: List<Int>,
        val strippedInvalidCount: Int,
    )

    private fun chineseWeekday(dw: DayOfWeek): String = when (dw) {
        DayOfWeek.MONDAY -> "周一"
        DayOfWeek.TUESDAY -> "周二"
        DayOfWeek.WEDNESDAY -> "周三"
        DayOfWeek.THURSDAY -> "周四"
        DayOfWeek.FRIDAY -> "周五"
        DayOfWeek.SATURDAY -> "周六"
        DayOfWeek.SUNDAY -> "周日"
    }
}
