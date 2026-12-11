package com.daytalk.app.llm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.daytalk.app.core.LocalModelTier
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.DailyBriefingEntity
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.data.MemoryEventEntity
import com.daytalk.app.data.MemoryItemEntity
import com.daytalk.app.data.TranscriptLineEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class LocalDigestState(
    val isRunning: Boolean = false,
    val stageLabel: String = "",
    val progress: Float = 0f,
    val lastElapsedMs: Long = 0L,
    val lastError: String? = null,
    val lastSummaryNote: String = "",
)

/**
 * 纯 JVM 可测的端侧 GBNF JSON 解析与分批器：
 * - 将全天原话切分为 ≤2,200 字的短上下文微批次（确保 Qwen3-4B 端侧高准确率低延迟）；
 * - 严格解析 3 个 GBNF 微任务的 JSON 输出并经 DigestRules 兜底清洗。
 */
object LocalDigestParser {
    data class ParsedEvent(
        val scene: String,
        val title: String,
        val summary: String,
        val pointsJson: String,
    )

    data class ParsedItem(
        val kind: String,
        val content: String,
        val counterparty: String,
        val dueText: String,
        val explanation: String,
        val lineId: Long,
    )

    data class ParsedBriefing(
        val oneLiner: String,
        val topThreeJson: String,
        val insight: String,
    )

    fun chunkLinesForMicroTask(
        linesAsc: List<TranscriptLineEntity>,
        maxCharsPerBatch: Int = 2_200,
    ): List<List<TranscriptLineEntity>> {
        if (linesAsc.isEmpty()) return emptyList()
        val batches = mutableListOf<List<TranscriptLineEntity>>()
        var cur = mutableListOf<TranscriptLineEntity>()
        var curChars = 0
        for (line in linesAsc) {
            val text = (line.cloudText ?: line.text).trim()
            if (text.isEmpty()) continue
            val cost = text.length + 24
            if (cur.isNotEmpty() && curChars + cost > maxCharsPerBatch) {
                batches.add(cur.toList())
                cur = mutableListOf()
                curChars = 0
            }
            cur.add(line)
            curChars += cost
        }
        if (cur.isNotEmpty()) batches.add(cur.toList())
        return batches
    }

    fun formatBatchLines(
        lines: List<TranscriptLineEntity>,
        bookmarks: List<BookmarkEntity>,
    ): String = buildString {
        for (line in lines) {
            val mark = bookmarks.any { line.startAtMs in it.windowStartMs..it.windowEndMs }
            val tag = if (mark) " [✦重点]" else ""
            val t = LogicalClock.formatHms(line.startAtMs)
            val txt = (line.cloudText ?: line.text).trim()
            appendLine("[#${line.id}] $t ${line.speakerName}$tag：$txt")
        }
    }.trimEnd()

    fun parseEventSummary(rawJson: String): ParsedEvent? = runCatching {
        val obj = JSONObject(extractJsonObject(rawJson))
        val scene = obj.optString("scene", "其他").ifBlank { "其他" }
        val title = DigestRules.cleanAnonymousSpeakers(obj.optString("title").trim())
        val summary = DigestRules.cleanAnonymousSpeakers(obj.optString("summary").trim())
        if (title.isBlank() || summary.isBlank()) return null
        val pts = obj.optJSONArray("points") ?: JSONArray()
        val cleanedPts = JSONArray()
        for (i in 0 until pts.length()) {
            val p = DigestRules.cleanAnonymousSpeakers(pts.optString(i).trim())
            if (p.isNotBlank()) cleanedPts.put(p)
        }
        ParsedEvent(scene = scene, title = title, summary = summary, pointsJson = cleanedPts.toString())
    }.getOrNull()

    fun parseItems(rawJson: String): List<ParsedItem> = runCatching {
        val obj = JSONObject(extractJsonObject(rawJson))
        val arr = obj.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<ParsedItem>()
        val validKinds = setOf("TODO", "MY_PROMISE", "THEIR_PROMISE", "CONFUSION", "IDEA")
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            val kind = it.optString("kind").trim()
            val content = DigestRules.cleanAnonymousSpeakers(it.optString("content").trim())
            if (kind !in validKinds || content.length < 2) continue
            out.add(
                ParsedItem(
                    kind = kind,
                    content = content,
                    counterparty = DigestRules.cleanAnonymousSpeakers(it.optString("counterparty").trim()),
                    dueText = it.optString("due_text").trim(),
                    explanation = DigestRules.cleanAnonymousSpeakers(it.optString("explanation").trim()),
                    lineId = it.optLong("line_id", -1L),
                ),
            )
        }
        out
    }.getOrDefault(emptyList())

    fun parseBriefing(rawJson: String): ParsedBriefing? = runCatching {
        val obj = JSONObject(extractJsonObject(rawJson))
        val oneLiner = DigestRules.cleanAnonymousSpeakers(obj.optString("one_liner").trim())
        if (oneLiner.isBlank()) return null
        val topArr = obj.optJSONArray("top_three") ?: JSONArray()
        val cleanTop = JSONArray()
        for (i in 0 until topArr.length()) {
            val p = DigestRules.cleanAnonymousSpeakers(topArr.optString(i).trim())
            if (p.isNotBlank()) cleanTop.put(p)
        }
        val insight = DigestRules.cleanAnonymousSpeakers(obj.optString("insight").trim())
        ParsedBriefing(oneLiner = oneLiner, topThreeJson = cleanTop.toString(), insight = insight)
    }.getOrNull()

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val first = trimmed.indexOf('{')
        val last = trimmed.lastIndexOf('}')
        return if (first >= 0 && last > first) trimmed.substring(first, last + 1) else trimmed
    }
}

/**
 * 100% 本地 AI 复盘协调器（驱动独立进程 `:local_llm` 中的 llama.cpp + Qwen3-4B GGUF + GBNF）：
 * - 严格执行「3 个短上下文微任务分治法」+ 22 天预计算日期表 + DigestJournal 崩溃安全落盘 + 确定性归属置信度；
 * - 严禁从外放媒体（isPlayback=true）抽取待办或承诺；
 * - 跑完立即解绑 `:local_llm`，120 秒空闲后由独立进程自毁释放 100% 模型内存。
 */
class LocalDigestCoordinator(
    private val context: Context,
    private val database: DayTalkDatabase,
    private val digestJournal: DigestJournal,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runMutex = Mutex()
    private val reqSeq = AtomicLong(1L)

    private val _state = MutableStateFlow(LocalDigestState())
    val state: StateFlow<LocalDigestState> = _state.asStateFlow()

    private val replyThread = HandlerThread("daytalk-llm-ipc-reply").apply { start() }
    private val inFlight = ConcurrentHashMap<Long, CompletableDeferred<Bundle>>()
    private val replyMessenger = Messenger(
        Handler(replyThread.looper) { msg ->
            if (msg.what == LocalLlmService.MSG_GENERATE_RESULT) {
                val id = msg.data.getLong("requestId", -1L)
                inFlight.remove(id)?.complete(Bundle(msg.data))
                true
            } else {
                false
            }
        },
    )

    @Volatile private var remoteMessenger: Messenger? = null
    @Volatile private var serviceConn: ServiceConnection? = null

    fun triggerDailyDigest(logicalDate: String, preferredTier: LocalModelTier) {
        scope.launch {
            runDailyDigestSuspend(logicalDate, preferredTier)
        }
    }

    suspend fun runDailyDigestSuspend(logicalDate: String, preferredTier: LocalModelTier) {
        if (!runMutex.tryLock()) return
        val t0 = SystemClock.elapsedRealtime()
        try {
            val modelFile = LocalLlmModelRegistry.resolveInstalledModelFile(context, preferredTier)
            if (modelFile == null) {
                _state.update {
                    it.copy(
                        isRunning = false,
                        lastError = "本机尚未安装 Qwen3 GGUF 模型，请点右上角「离线大脑」导入",
                    )
                }
                return
            }

            // 仅取非外放原话（敲板 2A：绝不从本机外放视频/播客里乱提待办与承诺）
            val allLines = database.transcriptDao().listByLogicalDateAsc(logicalDate)
                .filter { !it.isPlayback && (it.cloudText ?: it.text).trim().length >= 2 }
            if (allLines.isEmpty()) {
                _state.update {
                    it.copy(
                        isRunning = false,
                        lastError = "$logicalDate 暂无足够的人声原话可供复盘",
                    )
                }
                return
            }

            val bookmarks = database.memoryDao().listBookmarksByDateAsc(logicalDate)
            val dateParsed = runCatching { LocalDate.parse(logicalDate) }.getOrElse { LocalDate.now() }
            val calendarBlock = DigestRules.build22DayCalendar(dateParsed)

            _state.update {
                LocalDigestState(
                    isRunning = true,
                    stageLabel = "正在唤醒本机 ${modelFile.nameWithoutExtension}…",
                    progress = 0.12f,
                )
            }

            val remote = ensureBoundService()
            if (remote == null) {
                _state.update { it.copy(isRunning = false, lastError = "无法连接 :local_llm 独立推理进程") }
                return
            }

            // 按 ≤2,200 字分批（保证端侧小模型短上下文高精度）
            val undigested = allLines.filter { it.digestedAtMs == null }.ifEmpty { allLines }
            val batches = LocalDigestParser.chunkLinesForMicroTask(undigested, maxCharsPerBatch = 2_200)
            val lineById = allLines.associateBy { it.id }
            var createdEvents = 0
            var createdItems = 0

            val sysEvent = """
                你是 DayTalk 个人声音档案馆的本机整理助手。
                严格依据提供的原话输出简洁准确的中文事件总结，严禁杜撰对话中没说过的人名或事实。
                scene 必须从 7 个固定值中选择：工作、会议、生活、灵感自述、对话、媒体、其他。
                必须严格遵循 JSON 格式输出。
            """.trimIndent()

            val sysItems = """
                你是 DayTalk 承诺与盲区抽取引擎。从对话原话中仅提取真实明确出现的条目，宁缺毋滥：
                - MY_PROMISE：我明确答应替别人做的事
                - THEIR_PROMISE：别人明确答应我的事
                - TODO：明确的待办行动项
                - CONFUSION：对话中出现但可能没听懂或需要后续查证的专业术语/疑点（explanation 写简短解释）
                - IDEA：灵感想法
                若没有任何明确条目，items 返回空数组 []。严禁编造。
            """.trimIndent()

            batches.forEachIndexed { idx, batch ->
                val batchKey = "digest_${logicalDate}_${batch.first().id}_${batch.last().id}"
                val idsJson = JSONArray(batch.map { it.id }).toString()
                val transcriptBlock = LocalDigestParser.formatBatchLines(batch, bookmarks)

                // 微任务 A：单段事件卡片（GBNF 强约束 + /no_think）
                _state.update {
                    it.copy(
                        stageLabel = "微任务 A · 提炼核心事件（${idx + 1}/${batches.size}）…",
                        progress = 0.20f + 0.30f * (idx.toFloat() / batches.size.coerceAtLeast(1)),
                    )
                }
                digestJournal.recordInFlight("${batchKey}_ev", logicalDate, idsJson)
                val evUser = """
                    $calendarBlock

                    【对话原话】
                    $transcriptBlock

                    请概括上述对话为 1 张事件卡片（title 8~18字，summary 1~2句，points 1~3条要点）。
                """.trimIndent()
                val evRaw = callRemoteGenerate(
                    remote = remote,
                    modelPath = modelFile.absolutePath,
                    systemPrompt = sysEvent,
                    userPrompt = evUser,
                    gbnfGrammar = GbnfSchemas.EVENT_SUMMARY_GBNF,
                    enableThinking = false,
                    maxTokens = 320,
                    temperature = 0.2f,
                )
                var insertedEventId: Long? = null
                if (!evRaw.isNullOrBlank()) {
                    digestJournal.persistRawReplyBeforeParse("${batchKey}_ev", logicalDate, idsJson, evRaw)
                    val parsedEv = LocalDigestParser.parseEventSummary(evRaw)
                    if (parsedEv != null) {
                        insertedEventId = database.memoryDao().insertEvent(
                            MemoryEventEntity(
                                logicalDate = logicalDate,
                                startAtMs = batch.first().startAtMs,
                                endAtMs = batch.last().endAtMs.coerceAtLeast(batch.first().startAtMs),
                                scene = parsedEv.scene,
                                title = parsedEv.title,
                                summary = parsedEv.summary,
                                pointsJson = parsedEv.pointsJson,
                            ),
                        )
                        createdEvents++
                    }
                    digestJournal.markCommitted("${batchKey}_ev")
                }

                // 微任务 B：双向承诺 + 没听懂错题 + 灵感（GBNF 强约束 + 程序确定性归属置信度）
                _state.update {
                    it.copy(
                        stageLabel = "微任务 B · 抽取承诺与错题（${idx + 1}/${batches.size}）…",
                        progress = 0.50f + 0.25f * (idx.toFloat() / batches.size.coerceAtLeast(1)),
                    )
                }
                digestJournal.recordInFlight("${batchKey}_it", logicalDate, idsJson)
                val itUser = """
                    $calendarBlock

                    【对话原话】
                    $transcriptBlock

                    请抽取其中明确提到的待办、承诺、专业词错题或灵感；无则输出 {"items":[]}。
                """.trimIndent()
                val itRaw = callRemoteGenerate(
                    remote = remote,
                    modelPath = modelFile.absolutePath,
                    systemPrompt = sysItems,
                    userPrompt = itUser,
                    gbnfGrammar = GbnfSchemas.ITEMS_AND_PROMISES_GBNF,
                    enableThinking = false,
                    maxTokens = 384,
                    temperature = 0.15f,
                )
                if (!itRaw.isNullOrBlank()) {
                    digestJournal.persistRawReplyBeforeParse("${batchKey}_it", logicalDate, idsJson, itRaw)
                    val parsedItems = LocalDigestParser.parseItems(itRaw)
                    for (pi in parsedItems) {
                        val srcLine = lineById[pi.lineId] ?: batch.firstOrNull()
                        val uncertain = DigestRules.computeAttributionUncertain(
                            speakerName = srcLine?.speakerName,
                            isOwnerConfirmed = false,
                            isManualSpeaker = srcLine?.speakerManual == true,
                        )
                        database.memoryDao().insertItem(
                            MemoryItemEntity(
                                eventId = insertedEventId,
                                logicalDate = logicalDate,
                                kind = pi.kind,
                                content = pi.content,
                                explanation = pi.explanation,
                                counterparty = pi.counterparty,
                                status = "OPEN",
                                attributionUncertain = uncertain,
                                sourceLineId = srcLine?.id,
                            ),
                        )
                        createdItems++
                    }
                    digestJournal.markCommitted("${batchKey}_it")
                }

                database.transcriptDao().markDigested(batch.map { it.id }, System.currentTimeMillis())
            }

            // 微任务 C：3 分钟每日减负简报（仅吃压缩后的今日事件 + 条目，极短上下文高速生成）
            _state.update {
                it.copy(
                    stageLabel = "微任务 C · 生成 3 分钟每日减负简报…",
                    progress = 0.82f,
                )
            }
            val dayEvents = database.memoryDao().listEventsByDateAsc(logicalDate)
            val dayItems = database.memoryDao().listItemsByDateAsc(logicalDate)
            val digestInput = buildString {
                appendLine("日期：$logicalDate，共收录原话 ${allLines.size} 条。")
                if (dayEvents.isNotEmpty()) {
                    appendLine("【今日事件】")
                    for (e in dayEvents.take(12)) {
                        appendLine("- [${e.scene}] ${e.title}：${e.summary}")
                    }
                } else {
                    appendLine("【原话摘录】")
                    for (l in allLines.take(16)) {
                        appendLine("- ${(l.cloudText ?: l.text).take(80)}")
                    }
                }
                if (dayItems.isNotEmpty()) {
                    appendLine("【承诺与关注点】")
                    for (it in dayItems.take(10)) {
                        appendLine("- [${it.kind}] ${it.content}")
                    }
                }
            }.trimEnd()

            val sysBrief = """
                你是 DayTalk 个人声音档案馆的每日减负教练。
                请基于今日记录生成极度精炼、温暖客观的 3 分钟简报：
                - one_liner：一句话概括今天的主线（≤35字）
                - top_three：今天最关键的 1~3 件事（每条 ≤28字）
                - insight：一句温和具体的观察或明日建议（≤45字）
                严禁空泛鸡汤，严禁杜撰未发生的事。
            """.trimIndent()

            val briefRaw = callRemoteGenerate(
                remote = remote,
                modelPath = modelFile.absolutePath,
                systemPrompt = sysBrief,
                userPrompt = digestInput,
                gbnfGrammar = GbnfSchemas.DAILY_BRIEFING_GBNF,
                enableThinking = false,
                maxTokens = 320,
                temperature = 0.25f,
            )

            if (!briefRaw.isNullOrBlank()) {
                val parsedBrief = LocalDigestParser.parseBriefing(briefRaw)
                if (parsedBrief != null) {
                    val commStats = JSONObject().apply {
                        put("lineCount", allLines.size)
                        put("eventCount", dayEvents.size)
                        put("itemCount", dayItems.size)
                        put("model", modelFile.nameWithoutExtension)
                    }.toString()
                    database.memoryDao().upsertBriefing(
                        DailyBriefingEntity(
                            logicalDate = logicalDate,
                            oneLiner = parsedBrief.oneLiner,
                            topThreeJson = parsedBrief.topThreeJson,
                            insight = parsedBrief.insight,
                            commStatsJson = commStats,
                            generatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }

            val elapsed = SystemClock.elapsedRealtime() - t0
            _state.update {
                LocalDigestState(
                    isRunning = false,
                    stageLabel = "",
                    progress = 1f,
                    lastElapsedMs = elapsed,
                    lastError = null,
                    lastSummaryNote = "100% 本机完成 · 提炼 $createdEvents 个事件、$createdItems 条承诺/盲区（${"%.1f".format(elapsed / 1000f)}s）",
                )
            }
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    isRunning = false,
                    lastError = t.message ?: t.javaClass.simpleName,
                )
            }
        } finally {
            unbindServiceQuietly()
            runMutex.unlock()
        }
    }

    private suspend fun callRemoteGenerate(
        remote: Messenger,
        modelPath: String,
        systemPrompt: String,
        userPrompt: String,
        gbnfGrammar: String,
        enableThinking: Boolean,
        maxTokens: Int,
        temperature: Float,
    ): String? {
        val reqId = reqSeq.getAndIncrement()
        val deferred = CompletableDeferred<Bundle>()
        inFlight[reqId] = deferred

        val msg = Message.obtain(null, LocalLlmService.MSG_GENERATE).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong("requestId", reqId)
                putString("modelPath", modelPath)
                putString("systemPrompt", systemPrompt)
                putString("userPrompt", userPrompt)
                putString("gbnfGrammar", gbnfGrammar)
                putBoolean("enableThinking", enableThinking)
                putInt("maxTokens", maxTokens)
                putFloat("temperature", temperature)
            }
        }

        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            inFlight.remove(reqId)
            return null
        }

        val reply = withTimeoutOrNull(180_000L) { deferred.await() }
        inFlight.remove(reqId)
        if (reply == null || !reply.getBoolean("ok", false)) {
            val err = reply?.getString("error")
            if (!err.isNullOrBlank()) {
                _state.update { it.copy(lastError = "本机推理提示: $err") }
            }
            return null
        }
        return reply.getString("text")
    }

    private suspend fun ensureBoundService(): Messenger? {
        remoteMessenger?.let { return it }
        val connected = CompletableDeferred<Messenger?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val m = Messenger(service)
                remoteMessenger = m
                connected.complete(m)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                remoteMessenger = null
                inFlight.values.forEach { it.cancel() }
                inFlight.clear()
            }
        }
        serviceConn = conn
        val intent = Intent(context, LocalLlmService::class.java)
        val bound = runCatching { context.bindService(intent, conn, Context.BIND_AUTO_CREATE) }.getOrDefault(false)
        if (!bound) {
            serviceConn = null
            return null
        }
        return withTimeoutOrNull(10_000L) { connected.await() }
    }

    private fun unbindServiceQuietly() {
        val conn = serviceConn
        serviceConn = null
        remoteMessenger = null
        if (conn != null) {
            runCatching { context.unbindService(conn) }
        }
    }
}
