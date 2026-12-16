package com.daytalk.app.asr

/**
 * 离线个人术语与同音纠错引擎（支持中文同音 + 英文/嵌入式术语错听映射双轨）：
 * 1. 显式错听别名规则（格式 `错听词=>标准词`，如 `杰米尼=>Gemini`、`爱吐西=>I2C`、`一四批三二=>ESP32`）：
 *    支持普通话、粤语、英文、数字与嵌入式型号混合，按最长键优先精确替换（英文大小写不敏感）。
 * 2. 纯汉字同音词典纠错（严格遵守 4 条反过度纠错红线）：
 *    - 仅处理 ≥2 字纯汉字热词，保留 ü→V 区分（如 吕=LV 与 路=LU 绝不混）；
 *    - 多音字读音集合交集匹配（内置高频多音字兜底表），最长匹配优先；
 *    - 若同一位置存在 ≥2 个等长热词同时匹配（歧义），直接拒改且不降级到短匹配；
 *    - 常用词护盾（120+ 高频常用词），原文命中常用词时禁止误改。
 */
class HomophoneCorrector(
    private val pinyinLookup: (Char) -> Set<String>,
    private val commonWords: Set<String> = DEFAULT_COMMON_SHIELD,
) {
    data class CorrectionResult(
        val correctedText: String,
        val originalText: String,
        val replacementCount: Int,
        val matchedEntries: List<String> = emptyList(),
    )

    private data class AliasRule(
        val rawEntry: String,
        val pattern: String,
        val replacement: String,
        val isAsciiOnly: Boolean,
    )

    private data class IndexedHotword(
        val word: String,
        val readingsPerChar: List<Set<String>>,
    )

    private var cachedSourceWords: List<String> = emptyList()
    private var aliasRules: List<AliasRule> = emptyList()
    private var byFirstReading: Map<String, List<IndexedHotword>> = emptyMap()

    fun correct(text: String, hotwords: List<String>): CorrectionResult {
        if (text.length < 2 || hotwords.isEmpty()) {
            return CorrectionResult(text, text, 0)
        }
        rebuildIndexIfNeeded(hotwords)

        var working = text
        var replacements = 0
        val matched = mutableListOf<String>()

        // 1) 优先执行显式错听别名映射（如 杰米尼=>Gemini、爱吐西=>I2C、一四批三二=>ESP32）
        if (aliasRules.isNotEmpty()) {
            for (rule in aliasRules) {
                val (next, count) = replaceAlias(working, rule)
                if (count > 0) {
                    working = next
                    replacements += count
                    matched.add(rule.rawEntry)
                }
            }
        }

        // 2) 纯汉字同音纠错
        if (byFirstReading.isEmpty() || working.length < 2) {
            return CorrectionResult(working, text, replacements, matched)
        }

        val chars = working.toCharArray()
        val charReadings = Array<Set<String>>(chars.size) { i ->
            if (isHan(chars[i])) normalizeReadings(pinyinLookup(chars[i])) else emptySet()
        }

        val out = StringBuilder(working.length)
        var i = 0

        while (i < chars.size) {
            val firstReadings = charReadings[i]
            if (firstReadings.isEmpty()) {
                out.append(chars[i])
                i++
                continue
            }

            var bestLen = 0
            val bestMatches = ArrayList<String>(2)

            val candidateSet = LinkedHashSet<IndexedHotword>()
            for (r in firstReadings) {
                byFirstReading[r]?.let { candidateSet.addAll(it) }
            }

            for (hw in candidateSet) {
                val len = hw.readingsPerChar.size
                if (len < bestLen || i + len > chars.size) continue
                if (matchesAt(charReadings, i, hw.readingsPerChar)) {
                    if (len > bestLen) {
                        bestLen = len
                        bestMatches.clear()
                        bestMatches.add(hw.word)
                    } else if (len == bestLen && !bestMatches.contains(hw.word)) {
                        bestMatches.add(hw.word)
                    }
                }
            }

            if (bestLen >= 2 && bestMatches.size == 1) {
                val chosen = bestMatches[0]
                val originalSpan = String(chars, i, bestLen)
                if (originalSpan != chosen && originalSpan !in commonWords) {
                    out.append(chosen)
                    replacements++
                    matched.add(chosen)
                    i += bestLen
                    continue
                }
            }

            out.append(chars[i])
            i++
        }

        return CorrectionResult(
            correctedText = out.toString(),
            originalText = text,
            replacementCount = replacements,
            matchedEntries = matched,
        )
    }

    private fun replaceAlias(input: String, rule: AliasRule): Pair<String, Int> {
        if (input.length < rule.pattern.length) return input to 0
        val sb = StringBuilder(input.length)
        var idx = 0
        var count = 0
        val pLen = rule.pattern.length
        while (idx < input.length) {
            val match = idx + pLen <= input.length &&
                input.regionMatches(idx, rule.pattern, 0, pLen, ignoreCase = rule.isAsciiOnly) &&
                (!rule.isAsciiOnly || hasAsciiWordBoundary(input, idx, idx + pLen))
            if (match) {
                val orig = input.substring(idx, idx + pLen)
                if (orig != rule.replacement) {
                    sb.append(rule.replacement)
                    count++
                } else {
                    sb.append(orig)
                }
                idx += pLen
            } else {
                sb.append(input[idx])
                idx++
            }
        }
        return sb.toString() to count
    }

    private fun hasAsciiWordBoundary(s: String, start: Int, end: Int): Boolean {
        val leftOk = start == 0 || !isAsciiWordChar(s[start - 1])
        val rightOk = end >= s.length || !isAsciiWordChar(s[end])
        return leftOk && rightOk
    }

    private fun isAsciiWordChar(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    private fun matchesAt(
        textReadings: Array<Set<String>>,
        startIdx: Int,
        hwReadings: List<Set<String>>,
    ): Boolean {
        for (offset in hwReadings.indices) {
            val src = textReadings[startIdx + offset]
            if (src.isEmpty()) return false
            val target = hwReadings[offset]
            var overlap = false
            for (r in src) {
                if (r in target) {
                    overlap = true
                    break
                }
            }
            if (!overlap) return false
        }
        return true
    }

    private fun rebuildIndexIfNeeded(hotwords: List<String>) {
        if (hotwords == cachedSourceWords) return
        cachedSourceWords = hotwords
        val map = HashMap<String, MutableList<IndexedHotword>>()
        val parsedAliases = mutableListOf<AliasRule>()

        for (raw in hotwords) {
            val w = raw.trim()
            if (w.length < 2) continue
            val arrowIdx = w.indexOf("=>").takeIf { it > 0 } ?: w.indexOf("->").takeIf { it > 0 }
            if (arrowIdx != null) {
                val left = w.substring(0, arrowIdx).trim()
                val right = w.substring(arrowIdx + 2).trim()
                if (left.length >= 2 && right.isNotEmpty() && left != right) {
                    val asciiOnly = left.all { it.code < 128 }
                    parsedAliases.add(AliasRule(w, left, right, asciiOnly))
                }
                continue
            }
            if (!w.all { isHan(it) }) continue
            val perChar = w.map { ch -> normalizeReadings(pinyinLookup(ch)) }
            if (perChar.any { it.isEmpty() }) continue
            val indexed = IndexedHotword(w, perChar)
            for (r in perChar[0]) {
                map.getOrPut(r) { mutableListOf() }.add(indexed)
            }
        }
        for (list in map.values) {
            list.sortByDescending { it.word.length }
        }
        parsedAliases.sortByDescending { it.pattern.length }
        aliasRules = parsedAliases
        byFirstReading = map
    }

    companion object {
        fun isHan(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF

        /**
         * 从词典条目中提取目标术语（用于注入 Qwen3-ASR / 云端 Whisper 热词 prompt）。
         * 例如 `"杰米尼=>Gemini"` -> `"Gemini"`，`"ESP32-S3"` -> `"ESP32-S3"`。
         */
        fun extractPromptTerm(entry: String): String {
            val w = entry.trim()
            val sep = w.indexOf("=>").takeIf { it > 0 } ?: w.indexOf("->").takeIf { it > 0 }
            return if (sep != null) w.substring(sep + 2).trim() else w
        }

        private val TECH_TOKEN_REGEX = Regex("[A-Za-z][A-Za-z0-9._+-]{1,24}")
        private val GENERIC_SPEAKER_NAMES = setOf("我", "未识别", "本机外放", "对话人", "对方")
        private val STOP_ENGLISH_TOKENS = setOf(
            "the", "and", "for", "that", "this", "with", "from", "have", "are", "was",
            "were", "you", "your", "yes", "yeah", "okay", "ok", "not", "but", "all",
            "can", "will", "just", "like", "what", "when", "how", "why", "one", "two",
        )

        /**
         * 动态上下文热词拼接器（纯 JVM 可测）：
         * 1. 用户个人术语词典（最高优）；
         * 2. 人物档案里的已知姓名（解决会议中人名同音错写）；
         * 3. 最近对话刚出现的中英混读技术专词/缩写（如 I2C、DMA、DeepSeek、Qwen3），
         *    自动注入 Qwen3-ASR / Fun-ASR-Nano 的原生热词槽，防止连续讨论同一话题时中途听偏。
         */
        fun buildDynamicPromptHotwords(
            userHotwords: List<String>,
            speakerNames: List<String>,
            recentTranscriptTexts: List<String>,
            maxTerms: Int = 60,
        ): String {
            val seenLower = HashSet<String>()
            val out = ArrayList<String>(maxTerms)
            fun tryAdd(raw: String) {
                if (out.size >= maxTerms) return
                val t = raw.trim().trim(',', '，', ';', '；', '.', '。')
                if (t.length < 2) return
                val key = t.lowercase()
                if (seenLower.add(key)) {
                    out.add(t)
                }
            }

            for (entry in userHotwords) {
                tryAdd(extractPromptTerm(entry))
            }
            for (name in speakerNames) {
                val clean = name.trim()
                if (clean.length >= 2 && clean !in GENERIC_SPEAKER_NAMES && !clean.startsWith("对话人")) {
                    tryAdd(clean)
                }
            }
            for (txt in recentTranscriptTexts) {
                for (m in TECH_TOKEN_REGEX.findAll(txt)) {
                    val tok = m.value
                    val low = tok.lowercase()
                    if (low in STOP_ENGLISH_TOKENS) continue
                    val looksTechnical = tok.any { it.isUpperCase() || it.isDigit() || it == '-' || it == '_' || it == '+' } || tok.length >= 4
                    if (looksTechnical) {
                        tryAdd(tok)
                    }
                }
            }
            return out.joinToString(",")
        }

        fun normalizePinyin(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw.trim()) {
                when (ch) {
                    'ā', 'á', 'ǎ', 'à', 'a', 'A' -> sb.append('A')
                    'ō', 'ó', 'ǒ', 'ò', 'o', 'O' -> sb.append('O')
                    'ē', 'é', 'ě', 'è', 'e', 'E' -> sb.append('E')
                    'ī', 'í', 'ǐ', 'ì', 'i', 'I' -> sb.append('I')
                    'ū', 'ú', 'ǔ', 'ù', 'u', 'U' -> sb.append('U')
                    'ǖ', 'ǘ', 'ǚ', 'ǜ', 'ü', 'Ü', 'v', 'V' -> sb.append('V')
                    in 'a'..'z' -> sb.append(ch.uppercaseChar())
                    in 'A'..'Z' -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        private fun normalizeReadings(raw: Set<String>): Set<String> =
            raw.mapNotNull { r -> normalizePinyin(r).takeIf { it.isNotEmpty() } }.toSet()

        /**
         * 高频多音字补充表（弥补 Android ICU Han-Latin 仅返回单读音的短板）。
         */
        val COMMON_POLYPHONES: Map<Char, Set<String>> = mapOf(
            '重' to setOf("ZHONG", "CHONG"),
            '行' to setOf("XING", "HANG"),
            '长' to setOf("CHANG", "ZHANG"),
            '乐' to setOf("LE", "YUE"),
            '发' to setOf("FA"),
            '着' to setOf("ZHE", "ZHAO", "ZHUO"),
            '得' to setOf("DE", "DEI"),
            '地' to setOf("DI", "DE"),
            '会' to setOf("HUI", "KUAI"),
            '为' to setOf("WEI"),
            '和' to setOf("HE", "HUO"),
            '数' to setOf("SHU"),
            '模' to setOf("MO", "MU"),
            '调' to setOf("TIAO", "DIAO"),
            '传' to setOf("CHUAN", "ZHUAN"),
            '参' to setOf("CAN", "SHEN"),
            '弹' to setOf("TAN", "DAN"),
            '差' to setOf("CHA", "CHAI"),
            '强' to setOf("QIANG", "JIANG"),
            '朝' to setOf("CHAO", "ZHAO"),
            '校' to setOf("XIAO", "JIAO"),
            '率' to setOf("LV", "SHUAI"),
            '绿' to setOf("LV", "LU"),
            '陆' to setOf("LU", "LIU"),
            '解' to setOf("JIE", "XIE"),
            '曾' to setOf("ZENG", "CENG"),
            '单' to setOf("DAN", "SHAN"),
            '仇' to setOf("CHOU", "QIU"),
            '任' to setOf("REN"),
            '华' to setOf("HUA"),
        )

        /**
         * 一键导入的 AI 新词 + 嵌入式常用术语与常见错听映射包。
         */
        val AI_AND_EMBEDDED_PRESET: List<String> = listOf(
            "Gemini",
            "Claude",
            "Codex",
            "DeepSeek",
            "MCP",
            "RAG",
            "LLM",
            "Agent",
            "ESP32",
            "ESP32-S3",
            "STM32",
            "OV5640",
            "RK3576",
            "FreeRTOS",
            "Zephyr",
            "LVGL",
            "I2C",
            "SPI",
            "UART",
            "DMA",
            "PWM",
            "ADC",
            "GPIO",
            "JTAG",
            "Bootloader",
            "OTA",
            "MQTT",
            "BLE",
            "杰米尼=>Gemini",
            "折磨你=>Gemini",
            "克劳德=>Claude",
            "低普西克=>DeepSeek",
            "爱吐西=>I2C",
            "一四批三二=>ESP32",
            "免费RTOS=>FreeRTOS",
        )

        val DEFAULT_COMMON_SHIELD: Set<String> = setOf(
            "黎明", "明白", "明天", "今天", "昨天", "时间", "问题", "方法", "开始", "结束",
            "工作", "生活", "大家", "自己", "什么", "怎么", "可以", "应该", "需要", "已经",
            "没有", "因为", "所以", "如果", "但是", "然后", "时候", "地方", "东西", "事情",
            "非常", "确实", "其实", "可能", "一定", "一直", "一起", "一般", "一下", "一点",
            "我们", "你们", "他们", "她们", "这个", "那个", "这些", "那些", "这里", "那里",
            "现在", "以前", "以后", "刚才", "马上", "立刻", "突然", "完全", "基本", "主要",
            "重要", "简单", "复杂", "容易", "困难", "清楚", "模糊", "正确", "错误", "正常",
            "异常", "成功", "失败", "完成", "继续", "停止", "准备", "打算", "计划", "安排",
            "决定", "选择", "建议", "意见", "想法", "思路", "方案", "设计", "开发", "测试",
            "调试", "发布", "上线", "更新", "升级", "修改", "调整", "优化", "解决", "处理",
            "联系", "沟通", "讨论", "确认", "反馈", "支持", "帮助", "负责", "管理", "使用",
            "电脑", "手机", "系统", "软件", "硬件", "网络", "数据", "文件", "代码", "接口",
            "模型", "算法", "性能", "功耗", "内存", "空间", "速度", "延迟", "效果", "质量",
        )
    }
}
