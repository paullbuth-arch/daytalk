package com.daytalk.app.llm

import com.daytalk.app.asr.OpenAiCompatAsrClient
import com.daytalk.app.core.LocalModelTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class LocalLlmAndDigestRulesTest {

    @Test
    fun calendarContains22DaysWithExactWeekdayAndRelativeLabels() {
        val today = LocalDate.of(2026, 12, 11) // Friday
        val cal = DigestRules.build22DayCalendar(today)
        val lines = cal.lines()
        // 1 header + 22 date lines (-7..+14)
        assertEquals(23, lines.size)
        assertTrue(lines.any { it == "2026-12-04 周五" })
        assertTrue(lines.any { it == "2026-12-10 周四（昨天）" })
        assertTrue(lines.any { it == "2026-12-11 周五（今天）" })
        assertTrue(lines.any { it == "2026-12-12 周六（明天）" })
        assertTrue(lines.any { it == "2026-12-25 周五" })

        val compact = DigestRules.buildCompactCalendar(today)
        assertTrue(compact.contains("2026-12-11(周五/今天)"))
        assertTrue(compact.contains("12-12(周六/明天)"))
        assertTrue("Compact calendar should stay concise (< 220 chars)", compact.length < 220)
    }

    @Test
    fun attributionUncertaintyIsStrictlyDeterministic() {
        assertFalse(DigestRules.computeAttributionUncertain(speakerName = "对方", isOwnerConfirmed = true, isManualSpeaker = false))
        assertFalse(DigestRules.computeAttributionUncertain(speakerName = "林哥", isOwnerConfirmed = false, isManualSpeaker = true))
        assertFalse(DigestRules.computeAttributionUncertain(speakerName = "我", isOwnerConfirmed = false, isManualSpeaker = false))
        assertTrue(DigestRules.computeAttributionUncertain(speakerName = "说话人1", isOwnerConfirmed = false, isManualSpeaker = false))
        assertTrue(DigestRules.computeAttributionUncertain(speakerName = null, isOwnerConfirmed = false, isManualSpeaker = false))
    }

    @Test
    fun cleansAnonymousSpeakerNumberLeaks() {
        val raw = "说话人1答应给说话人 2 发文件，说话人3在旁边补充。"
        assertEquals("对方答应给另一人 发文件，有人在旁边补充。", DigestRules.cleanAnonymousSpeakers(raw))
    }

    @Test
    fun citationSanitizerKeepsValidAndDefeatsNestedForgery() {
        val raw = "林哥提到周三对账[^1]，还提了不存在的[^99]，外加伪造嵌套[[^99]^1]和[^[^88]2]以及[^2]。"
        val res = DigestRules.sanitizeCitations(raw, validMaxRef = 3)
        assertEquals(listOf(1, 2), res.validRefs)
        assertTrue(res.text.contains("[^1]"))
        assertTrue(res.text.contains("[^2]"))
        assertFalse(res.text.contains("[^99]"))
        assertFalse(res.text.contains("[^88]"))
        assertFalse("Nested forgery must not leave stray [ or ]", res.text.contains("[[^"))
        assertEquals("林哥提到周三对账[^1]，还提了不存在的，外加伪造嵌套和以及[^2]。", res.text)
        assertTrue(res.strippedInvalidCount >= 3)
    }

    @Test
    fun quarantineBackoffScalesExponentiallyWith24hCap() {
        assertEquals(5L * 60_000L, DigestJournal.computeQuarantineBackoffMs(1))
        assertEquals(15L * 60_000L, DigestJournal.computeQuarantineBackoffMs(2))
        assertEquals(60L * 60_000L, DigestJournal.computeQuarantineBackoffMs(3))
        assertEquals(6L * 3_600_000L, DigestJournal.computeQuarantineBackoffMs(4))
        assertEquals(24L * 3_600_000L, DigestJournal.computeQuarantineBackoffMs(5))
        assertEquals(24L * 3_600_000L, DigestJournal.computeQuarantineBackoffMs(99))
    }

    @Test
    fun gbnfSchemasAndQwen3NoThinkControlAreValid() {
        for (schema in listOf(
            GbnfSchemas.EVENT_SUMMARY_GBNF,
            GbnfSchemas.ITEMS_AND_PROMISES_GBNF,
            GbnfSchemas.COMBINED_BATCH_GBNF,
            GbnfSchemas.DAILY_BRIEFING_GBNF,
        )) {
            assertTrue(schema.contains("root"))
            assertTrue(schema.contains("::="))
            assertTrue(schema.contains("string ::="))
        }
        assertEquals("/no_think\n请总结今天", GbnfSchemas.applyQwen3ThinkingControl("请总结今天", enableThinking = false))
        assertEquals("请总结今天", GbnfSchemas.applyQwen3ThinkingControl("请总结今天", enableThinking = true))
    }

    @Test
    fun qwen3ChatMlPreClosesThinkBlockWhenThinkingDisabled() {
        val noThinkPrompt = Qwen3PromptFormatter.formatChatMl("你是助手", "总结一下", enableThinking = false)
        assertTrue(noThinkPrompt.contains("<|im_start|>system\n你是助手<|im_end|>"))
        assertTrue(noThinkPrompt.contains("/no_think\n总结一下"))
        assertTrue(noThinkPrompt.endsWith("<|im_start|>assistant\n<think>\n\n</think>\n\n"))

        val thinkPrompt = Qwen3PromptFormatter.formatChatMl("你是助手", "总结一下", enableThinking = true)
        assertTrue(thinkPrompt.endsWith("<|im_start|>assistant\n"))
        assertFalse(thinkPrompt.contains("/no_think"))
    }

    @Test
    fun localDigestParserParsesGbnfJsonAndCleansSpeakerLeaks() {
        val evJson = """{"scene":"工作","title":"与说话人1联调固件","summary":"讨论样品测试。","points":["核对 I2S 时序","周五出包"]}"""
        val ev = LocalDigestParser.parseEventSummary(evJson)
        assertTrue(ev != null)
        assertEquals("工作", ev!!.scene)
        assertEquals("与对方联调固件", ev.title)

        val itemsJson = """{"items":[{"kind":"MY_PROMISE","content":"周五前发给说话人1固件包","counterparty":"林哥","due_text":"周五","explanation":"","line_id":12},{"kind":"INVALID","content":"ignored","counterparty":"","due_text":"","explanation":"","line_id":1}]}"""
        val items = LocalDigestParser.parseItems(itemsJson)
        assertEquals(1, items.size)
        assertEquals("MY_PROMISE", items[0].kind)
        assertEquals("周五前发给对方固件包", items[0].content)
        assertEquals(12L, items[0].lineId)

        val briefJson = """{"one_liner":"完成离线语音与大脑打通","top_three":["双引擎联调","固件验证"],"insight":"下午专注效率高"}"""
        val brief = LocalDigestParser.parseBriefing(briefJson)
        assertTrue(brief != null)
        assertEquals("完成离线语音与大脑打通", brief!!.oneLiner)
        assertEquals("下午专注效率高", brief.insight)

        val combinedJson = """{"scene":"会议","title":"评审蓝牙音频方案","summary":"确定日常走手机麦。","points":["禁用蓝牙默认抢麦"],"items":[{"kind":"TODO","content":"发新版APK测试","counterparty":"","due_text":"今天","explanation":"","line_id":77}]}"""
        val combined = LocalDigestParser.parseCombinedBatch(combinedJson)
        assertTrue(combined != null)
        assertEquals("评审蓝牙音频方案", combined!!.event?.title)
        assertEquals(1, combined.items.size)
        assertEquals(77L, combined.items[0].lineId)
    }

    @Test
    fun smartDualTierSelects4BOnBatteryAnd9BWhenCharging() {
        val both = setOf(LocalModelTier.ULTRA_9B, LocalModelTier.FLAGSHIP_4B)
        assertEquals(
            LocalModelTier.FLAGSHIP_4B,
            LocalLlmModelRegistry.selectEffectiveTier(LocalModelTier.ULTRA_9B, isCharging = false, installedTiers = both),
        )
        assertEquals(
            LocalModelTier.ULTRA_9B,
            LocalLlmModelRegistry.selectEffectiveTier(LocalModelTier.ULTRA_9B, isCharging = true, installedTiers = both),
        )
        // If only 9B is installed, still falls back to 9B on battery
        assertEquals(
            LocalModelTier.ULTRA_9B,
            LocalLlmModelRegistry.selectEffectiveTier(
                LocalModelTier.ULTRA_9B,
                isCharging = false,
                installedTiers = setOf(LocalModelTier.ULTRA_9B),
            ),
        )
        // Explicit 4B preference stays 4B even when charging
        assertEquals(
            LocalModelTier.FLAGSHIP_4B,
            LocalLlmModelRegistry.selectEffectiveTier(LocalModelTier.FLAGSHIP_4B, isCharging = true, installedTiers = both),
        )
    }

    @Test
    fun parsesDueTextDeterministicallyAcrossRelativeAndAbsoluteDates() {
        val base = LocalDate.of(2026, 12, 11) // Friday
        val zone = ZoneId.of("Asia/Shanghai")
        fun toDate(text: String): LocalDate? {
            val ms = DigestRules.parseDueTextToEpochMs(text, base, zone) ?: return null
            return Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()
        }

        assertEquals(LocalDate.of(2026, 12, 11), toDate("今天"))
        assertEquals(LocalDate.of(2026, 12, 12), toDate("明天下午"))
        assertEquals(LocalDate.of(2026, 12, 13), toDate("后天"))
        assertEquals(LocalDate.of(2026, 12, 11), toDate("周五"))
        assertEquals(LocalDate.of(2026, 12, 16), toDate("下周三"))
        assertEquals(LocalDate.of(2026, 12, 14), toDate("下星期一"))
        assertEquals(LocalDate.of(2026, 12, 20), toDate("2026-12-20"))
        assertEquals(LocalDate.of(2026, 12, 25), toDate("12月25日"))
        assertNull(toDate("无"))
        assertNull(toDate(""))
    }

    @Test
    fun trimsLongPromptFromMiddleAndDeduplicatesMemoryItems() {
        val head = "HEAD_CONTEXT_" + "A".repeat(1200)
        val mid = "_MIDDLE_NOISE_" + "B".repeat(2500)
        val tail = "_TAIL_INSTRUCTIONS_" + "C".repeat(600)
        val trimmed = DigestRules.trimUserPromptSafely(head + mid + tail, maxChars = 1500)
        assertTrue(trimmed.startsWith("HEAD_CONTEXT_"))
        assertTrue(trimmed.endsWith("C".repeat(200)))
        assertTrue(trimmed.contains("安全压缩"))
        assertTrue(trimmed.length <= 1600)

        val shortText = "短提示词"
        assertEquals(shortText, DigestRules.trimUserPromptSafely(shortText, maxChars = 1500))

        val sigs = setOf(DigestRules.normalizeItemSignature("MY_PROMISE", "周五前发给林哥固件包！"))
        assertTrue(DigestRules.isDuplicateItem(sigs, "MY_PROMISE", "周五前发给林哥固件包"))
        assertTrue(DigestRules.isDuplicateItem(sigs, "MY_PROMISE", "记得周五前发给林哥固件包"))
        assertFalse(DigestRules.isDuplicateItem(sigs, "THEIR_PROMISE", "周五前发给林哥固件包"))
        assertFalse(DigestRules.isDuplicateItem(sigs, "MY_PROMISE", "周一买咖啡"))
    }

    @Test
    fun normalizesCloudLlmAndAsrEndpointsAccurately() {
        assertEquals(
            "https://api.deepseek.com/chat/completions",
            OpenAiCompatibleLlmClient.normalizeCompletionsUrl("https://api.deepseek.com/"),
        )
        assertEquals(
            "https://api.siliconflow.cn/v1/chat/completions",
            OpenAiCompatibleLlmClient.normalizeCompletionsUrl("https://api.siliconflow.cn/v1"),
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            OpenAiCompatibleLlmClient.normalizeCompletionsUrl("https://generativelanguage.googleapis.com/v1beta/openai/"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiCompatibleLlmClient.normalizeCompletionsUrl("https://api.openai.com/v1/chat/completions"),
        )

        assertEquals(
            "https://api.siliconflow.cn/v1/audio/transcriptions",
            OpenAiCompatAsrClient.normalizeAsrEndpoint("https://api.siliconflow.cn/v1"),
        )
        assertEquals(
            "https://api.groq.com/openai/v1/audio/transcriptions",
            OpenAiCompatAsrClient.normalizeAsrEndpoint("https://api.groq.com/openai/v1/audio/transcriptions"),
        )
        assertEquals(
            "http://192.168.1.8:8000/custom-asr",
            OpenAiCompatAsrClient.normalizeAsrEndpoint("http://192.168.1.8:8000/custom-asr/"),
        )
    }

    @Test
    fun cloudLlmCatalogCoversMainProvidersAndMatchesBaseUrls() {
        assertTrue(CloudLlmCatalog.ALL.size >= 12)
        val ids = CloudLlmCatalog.ALL.map { it.id }
        assertEquals("Preset IDs must be unique", ids.size, ids.toSet().size)
        assertTrue("deepseek" in ids)
        assertTrue("commandcode" in ids)
        assertTrue("opencode" in ids)
        assertTrue("siliconflow" in ids)
        assertTrue("dashscope" in ids)
        assertTrue("zhipu" in ids)
        assertTrue("moonshot" in ids)
        assertTrue("volcengine" in ids)
        assertTrue("openrouter" in ids)

        for (preset in CloudLlmCatalog.ALL) {
            assertTrue(preset.baseUrl.startsWith("http"))
            assertTrue(preset.defaultModel.isNotBlank())
            val ep = OpenAiCompatibleLlmClient.normalizeCompletionsUrl(preset.baseUrl)
            assertTrue("Normalized URL must end with /chat/completions: $ep", ep.endsWith("/chat/completions"))
        }

        assertEquals(CloudLlmCatalog.DEEPSEEK.id, CloudLlmCatalog.matchByBaseUrl("https://api.deepseek.com/v1").id)
        assertEquals(CloudLlmCatalog.COMMANDCODE.id, CloudLlmCatalog.matchByBaseUrl("https://api.commandcode.ai/provider/v1").id)
        assertEquals(CloudLlmCatalog.OPENCODE.id, CloudLlmCatalog.matchByBaseUrl("https://opencode.ai/zen/v1").id)
        assertEquals(CloudLlmCatalog.OLLAMA.id, CloudLlmCatalog.matchByBaseUrl("http://192.168.1.88:11434/v1").id)
        assertEquals(CloudLlmCatalog.CUSTOM.id, CloudLlmCatalog.matchByBaseUrl("https://my-gateway.example.org/v1").id)
    }
}
