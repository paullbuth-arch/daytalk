package com.daytalk.app.asr

import org.junit.Assert.assertEquals
import org.junit.Test

class HomophoneCorrectorTest {

    private val miniDict: Map<Char, Set<String>> = mapOf(
        '李' to setOf("LI"),
        '黎' to setOf("LI"),
        '理' to setOf("LI"),
        '明' to setOf("MING"),
        '铭' to setOf("MING"),
        '到' to setOf("DAO"),
        '了' to setOf("LE", "LIAO"),
        '吕' to setOf("LÜ"),
        '绿' to setOf("LÜ"),
        '路' to setOf("LU"),
        '涛' to setOf("TAO"),
        '桃' to setOf("TAO"),
        '声' to setOf("SHENG"),
        '生' to setOf("SHENG"),
        '重' to setOf("CHONG", "ZHONG"),
        '庆' to setOf("QING"),
        '虫' to setOf("CHONG"),
        '轻' to setOf("QING"),
    )

    private val corrector = HomophoneCorrector(
        pinyinLookup = { ch -> miniDict[ch].orEmpty() },
        commonWords = setOf("黎明", "绿色"),
    )

    @Test
    fun replacesNonCommonHomophoneAndPreservesCommonShield() {
        // “理铭”不在常用词护盾 -> 纠正为“李明”
        val r1 = corrector.correct("今天理铭来开会", listOf("李明"))
        assertEquals("今天李明来开会", r1.correctedText)
        assertEquals(1, r1.replacementCount)

        // “黎明”在常用词护盾内 -> 绝不误改！
        val r2 = corrector.correct("黎明到了", listOf("李明"))
        assertEquals("黎明到了", r2.correctedText)
        assertEquals(0, r2.replacementCount)
    }

    @Test
    fun distinguishesUmlautVFromU() {
        assertEquals("LV", HomophoneCorrector.normalizePinyin("lǜ"))
        assertEquals("LU", HomophoneCorrector.normalizePinyin("lù"))

        // 热词“吕明”不会误改“路明”(LU != LV)
        val r = corrector.correct("路明来了", listOf("吕明"))
        assertEquals("路明来了", r.correctedText)
        assertEquals(0, r.replacementCount)
    }

    @Test
    fun refusesAmbiguousTieWithoutSilentCorruption() {
        // “李明”和“理明”完全同音等长平局 -> 拒改
        val r = corrector.correct("今天理铭发言", listOf("李明", "理明"))
        assertEquals("今天理铭发言", r.correctedText)
        assertEquals(0, r.replacementCount)
    }

    @Test
    fun supportsPolyphoneSetIntersection() {
        // “重”多音 (CHONG/ZHONG) 与“虫轻”交集命中“重庆”
        val r = corrector.correct("下周去虫轻出差", listOf("重庆"))
        assertEquals("下周去重庆出差", r.correctedText)
        assertEquals(1, r.replacementCount)
    }

    @Test
    fun appliesTechAndEmbeddedAliasRulesWithAsciiWordBoundaries() {
        val rules = listOf(
            "杰米尼=>Gemini",
            "爱吐西=>I2C",
            "一四批三二=>ESP32-S3",
            "i2c=>I2C",
        )
        val r1 = corrector.correct("下午用杰米尼排查一四批三二的爱吐西总线", rules)
        assertEquals("下午用Gemini排查ESP32-S3的I2C总线", r1.correctedText)
        assertEquals(3, r1.replacementCount)
        assertEquals(listOf("一四批三二=>ESP32-S3", "杰米尼=>Gemini", "爱吐西=>I2C"), r1.matchedEntries)

        // ASCII word boundary: standalone "i2c" replaced, embedded "ai2c9" untouched
        val r2 = corrector.correct("芯片 ai2c9 通过 i2c 通信", rules)
        assertEquals("芯片 ai2c9 通过 I2C 通信", r2.correctedText)
        assertEquals(1, r2.replacementCount)
    }

    @Test
    fun extractsPromptTermsAndExposesAiEmbeddedPreset() {
        assertEquals("Gemini", HomophoneCorrector.extractPromptTerm("杰米尼=>Gemini"))
        assertEquals("I2C", HomophoneCorrector.extractPromptTerm("爱吐西->I2C"))
        assertEquals("ESP32-S3", HomophoneCorrector.extractPromptTerm("ESP32-S3"))
        assertEquals(true, HomophoneCorrector.AI_AND_EMBEDDED_PRESET.contains("Gemini"))
        assertEquals(true, HomophoneCorrector.AI_AND_EMBEDDED_PRESET.contains("OV5640"))
        assertEquals(true, HomophoneCorrector.AI_AND_EMBEDDED_PRESET.contains("杰米尼=>Gemini"))
    }
}
