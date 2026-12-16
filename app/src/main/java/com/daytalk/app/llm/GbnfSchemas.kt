package com.daytalk.app.llm

/**
 * llama.cpp 原生 GBNF 强语法约束集合（保证 Qwen3-4B / 1.7B 端侧小模型 100% 合法 JSON，零格式崩溃）：
 * 配合“3 个短上下文微任务分治法”（每次 ≤2500 字）：
 * - 微任务 A：单段事件标题 + 2 句摘要 + 固定场景枚举（/no_think 极速出）
 * - 微任务 B：双向承诺债 + 没听懂错题 + 灵感结构化抽取
 * - 微任务 C：3 分钟每日减负简报（吃入压缩后摘要，支持夜间开短思考）
 */
object GbnfSchemas {

    private const val COMMON_PRIMITIVES = """
ws     ::= [ \t\n]*
string ::= "\"" ( [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F]{4}) )* "\""
int    ::= "-"? ("0" | [1-9] [0-9]*)
strlist ::= "[" ws (string (ws "," ws string)*)? ws "]"
"""

    val EVENT_SUMMARY_GBNF: String = """
root  ::= "{" ws "\"scene\"" ws ":" ws scene ws "," ws "\"title\"" ws ":" ws string ws "," ws "\"summary\"" ws ":" ws string ws "," ws "\"points\"" ws ":" ws strlist ws "}"
scene ::= "\"工作\"" | "\"会议\"" | "\"生活\"" | "\"灵感自述\"" | "\"对话\"" | "\"媒体\"" | "\"其他\""
$COMMON_PRIMITIVES
""".trimIndent()

    val ITEMS_AND_PROMISES_GBNF: String = """
root  ::= "{" ws "\"items\"" ws ":" ws "[" ws (item (ws "," ws item)*)? ws "]" ws "}"
item  ::= "{" ws "\"kind\"" ws ":" ws kind ws "," ws "\"content\"" ws ":" ws string ws "," ws "\"counterparty\"" ws ":" ws string ws "," ws "\"due_text\"" ws ":" ws string ws "," ws "\"explanation\"" ws ":" ws string ws "," ws "\"line_id\"" ws ":" ws int ws "}"
kind  ::= "\"TODO\"" | "\"MY_PROMISE\"" | "\"THEIR_PROMISE\"" | "\"CONFUSION\"" | "\"IDEA\""
$COMMON_PRIMITIVES
""".trimIndent()

    /**
     * 合并版单批 GBNF：一次推理同时输出事件卡片 + 承诺/待办/盲区条目，将每批推理次数与 Prefill 耗时直接减半。
     */
    val COMBINED_BATCH_GBNF: String = """
root  ::= "{" ws "\"scene\"" ws ":" ws scene ws "," ws "\"title\"" ws ":" ws string ws "," ws "\"summary\"" ws ":" ws string ws "," ws "\"points\"" ws ":" ws strlist ws "," ws "\"items\"" ws ":" ws "[" ws (item (ws "," ws item)*)? ws "]" ws "}"
scene ::= "\"工作\"" | "\"会议\"" | "\"生活\"" | "\"灵感自述\"" | "\"对话\"" | "\"媒体\"" | "\"其他\""
item  ::= "{" ws "\"kind\"" ws ":" ws kind ws "," ws "\"content\"" ws ":" ws string ws "," ws "\"counterparty\"" ws ":" ws string ws "," ws "\"due_text\"" ws ":" ws string ws "," ws "\"explanation\"" ws ":" ws string ws "," ws "\"line_id\"" ws ":" ws int ws "}"
kind  ::= "\"TODO\"" | "\"MY_PROMISE\"" | "\"THEIR_PROMISE\"" | "\"CONFUSION\"" | "\"IDEA\""
$COMMON_PRIMITIVES
""".trimIndent()

    val DAILY_BRIEFING_GBNF: String = """
root ::= "{" ws "\"one_liner\"" ws ":" ws string ws "," ws "\"top_three\"" ws ":" ws strlist ws "," ws "\"insight\"" ws ":" ws string ws "}"
$COMMON_PRIMITIVES
""".trimIndent()

    /**
     * 离线 4B 同音字与中英专词纠错 GBNF：只允许返回 id 与修正后 text，杜绝废话和格式崩溃。
     */
    val PROOFREAD_GBNF: String = """
root ::= "{" ws "\"corrections\"" ws ":" ws "[" ws (corr (ws "," ws corr)*)? ws "]" ws "}"
corr ::= "{" ws "\"id\"" ws ":" ws int ws "," ws "\"text\"" ws ":" ws string ws "}"
$COMMON_PRIMITIVES
""".trimIndent()

    /**
     * 显式控制 Qwen3 思考模式：
     * - 微任务 A/B 与实时回忆问答默认关闭思考（/no_think），大幅降低 TTFT 首字延迟；
     * - 夜间充电生成每日减负简报时可显式开启短思考。
     */
    fun applyQwen3ThinkingControl(userPrompt: String, enableThinking: Boolean): String =
        if (enableThinking) userPrompt else "/no_think\n$userPrompt"
}
