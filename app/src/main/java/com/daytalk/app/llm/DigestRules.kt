package com.daytalk.app.llm

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 程序兜底 AI 纪律（"结构由程序保证，模型只负责语言"）：
 * 1. 22 天预计算日期星期对照表（-7..+14）+ 相对日期确定性解析 `parseDueTextToEpochMs`；
 * 2. 100% 由代码确定性计算 attributionUncertain；
 * 3. 净化泄露的「说话人1 / 说话人2」匿名标签；
 * 4. 2 级引用清洗（防嵌套伪造）；
 * 5. 安全中间裁剪 Prompt 预算器（绝不裁掉 Qwen3 结尾模板）与待办语义去重器。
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
     * 精简单行 10 天日期表（-2..+7 天，约 155 字符，相比 22 行详表减少 ~65% Prefill 开销）：
     * 覆盖前天/昨天/今天/明天/后天与未来整周星期映射，远期绝对日期由 parseDueTextToEpochMs 确定性解析。
     */
    fun buildCompactCalendar(today: LocalDate): String {
        val entries = (-2..7).joinToString(" | ") { offset ->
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
            val dateLabel = if (offset == 0) d.format(dateFmt) else "${d.monthValue}-${d.dayOfMonth}"
            if (rel.isNotEmpty()) "$dateLabel($wd/$rel)" else "$dateLabel($wd)"
        }
        return "【日期表（严禁自算星期）】$entries"
    }

    /**
     * 将模型抽取的 due_text（如 "明天"、"2026-12-15"、"周五"、"下周三"、"12月20日"）解析为当天 18:00 本地时间戳。
     */
    fun parseDueTextToEpochMs(
        dueText: String,
        baseDate: LocalDate,
        zoneId: ZoneId = ZoneId.systemDefault(),
    ): Long? {
        val s = dueText.trim()
        if (s.isEmpty() || s == "无" || s.equals("none", ignoreCase = true)) return null

        val isoMatch = Regex("(20\\d{2})[-/.年](\\d{1,2})[-/.月](\\d{1,2})").find(s)
        val parsedDate: LocalDate? = when {
            isoMatch != null -> runCatching {
                LocalDate.of(
                    isoMatch.groupValues[1].toInt(),
                    isoMatch.groupValues[2].toInt(),
                    isoMatch.groupValues[3].toInt(),
                )
            }.getOrNull()
            s.contains("今天") || s.contains("今晚") || s.contains("今日") -> baseDate
            s.contains("明天") || s.contains("明早") || s.contains("明晚") -> baseDate.plusDays(1)
            s.contains("后天") -> baseDate.plusDays(2)
            s.contains("大后天") -> baseDate.plusDays(3)
            else -> {
                val mdMatch = Regex("(\\d{1,2})月(\\d{1,2})[日号]?").find(s)
                if (mdMatch != null) {
                    runCatching {
                        val m = mdMatch.groupValues[1].toInt()
                        val d = mdMatch.groupValues[2].toInt()
                        var cand = LocalDate.of(baseDate.year, m, d)
                        if (cand.isBefore(baseDate.minusDays(7))) cand = cand.plusYears(1)
                        cand
                    }.getOrNull()
                } else {
                    parseChineseWeekday(s, baseDate)
                }
            }
        }
        return parsedDate?.atTime(18, 0)?.atZone(zoneId)?.toInstant()?.toEpochMilli()
    }

    private fun parseChineseWeekday(text: String, baseDate: LocalDate): LocalDate? {
        val m = Regex("(下?(?:周|星期))([一二三四五六日天])").find(text) ?: return null
        val nextWeekPrefix = m.groupValues[1].startsWith("下")
        val targetDow = when (m.groupValues[2]) {
            "一" -> DayOfWeek.MONDAY
            "二" -> DayOfWeek.TUESDAY
            "三" -> DayOfWeek.WEDNESDAY
            "四" -> DayOfWeek.THURSDAY
            "五" -> DayOfWeek.FRIDAY
            "六" -> DayOfWeek.SATURDAY
            "日", "天" -> DayOfWeek.SUNDAY
            else -> return null
        }
        var diff = targetDow.value - baseDate.dayOfWeek.value
        if (nextWeekPrefix) {
            diff += 7
        } else if (diff < 0) {
            diff += 7
        }
        return baseDate.plusDays(diff.toLong())
    }

    /**
     * 安全裁剪过长用户 Prompt（保留开头上下文与结尾指令，压缩中间部分），
     * 防止端侧 llama.cpp 从末尾截断 Qwen3 `<|im_start|>assistant\n<think>\n\n</think>\n\n` 导致输出崩坏。
     */
    fun trimUserPromptSafely(userPrompt: String, maxChars: Int = 2_600): String {
        if (userPrompt.length <= maxChars) return userPrompt
        val keepTail = (maxChars * 0.35f).toInt().coerceAtLeast(300)
        val keepHead = (maxChars - keepTail - 32).coerceAtLeast(300)
        return buildString(maxChars) {
            append(userPrompt.substring(0, keepHead).trimEnd())
            append("\n…（中间过长片段已安全压缩）…\n")
            append(userPrompt.substring(userPrompt.length - keepTail).trimStart())
        }
    }

    /**
     * 归一化条目内容用于去重（去除标点、空格并转小写），避免重跑或跨批重复生成同一待办。
     */
    fun normalizeItemSignature(kind: String, content: String): String {
        val norm = content.lowercase().filter { it.isLetterOrDigit() || it.code in 0x4E00..0x9FFF }
        return "$kind::$norm"
    }

    fun isDuplicateItem(existingSignatures: Set<String>, kind: String, content: String): Boolean {
        val sig = normalizeItemSignature(kind, content)
        if (sig in existingSignatures) return true
        val normContent = sig.substringAfter("::")
        if (normContent.length < 4) return false
        return existingSignatures.any { ex ->
            if (!ex.startsWith("$kind::")) return false
            val exContent = ex.substringAfter("::")
            exContent.length >= 4 && (exContent.contains(normContent) || normContent.contains(exContent))
        }
    }

    fun computeAttributionUncertain(
        speakerName: String?,
        isOwnerConfirmed: Boolean,
        isManualSpeaker: Boolean,
    ): Boolean {
        if (isOwnerConfirmed || isManualSpeaker) return false
        return speakerName != "我"
    }

    fun cleanAnonymousSpeakers(text: String): String {
        var result = text
        result = Regex("说话人\\s*1").replace(result, "对方")
        result = Regex("说话人\\s*2").replace(result, "另一人")
        result = Regex("说话人\\s*\\d+").replace(result, "有人")
        return result
    }

    fun sanitizeCitations(answer: String, validMaxRef: Int): SanitizedAnswer {
        val citeRegex = Regex("\\[\\^(\\d+)]")
        val kept = LinkedHashSet<Int>()
        var strippedCount = 0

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
