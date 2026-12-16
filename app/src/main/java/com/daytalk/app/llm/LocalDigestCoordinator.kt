package com.daytalk.app.llm

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LocalModelTier
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.core.PreferencesStore
import com.daytalk.app.core.SecretStore
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.DailyBriefingEntity
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.data.MemoryEventEntity
import com.daytalk.app.data.MemoryItemEntity
import com.daytalk.app.data.TranscriptLineEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

data class LocalDigestState(
    val isRunning: Boolean = false,
    val stageLabel: String = "",
    val progress: Float = 0f,
    val lastElapsedMs: Long = 0L,
    val lastError: String? = null,
    val lastSummaryNote: String = "",
    val activeBackendLabel: String = "本机离线",
)

data class RecallCitation(
    val refIndex: Int,
    val lineId: Long,
    val chunkId: Long,
    val logicalDate: String,
    val startAtMs: Long,
    val speakerName: String,
    val excerpt: String,
)

data class RecallVerifyResult(
    val answer: String,
    val citations: List<RecallCitation>,
    val backendLabel: String,
    val elapsedMs: Long,
    val error: String? = null,
)

data class LocalProofreadResult(
    val updatedCount: Int,
    val checkedCount: Int,
    val engineLabel: String,
    val elapsedMs: Long,
    val error: String? = null,
)

/**
 * 纯 JVM 可测的离线 LLM 语音纠错防幻觉护栏：
 * 只允许修正同音错字、中英专词拼写与标点，严格拒绝总结改写、大幅增删或胡编乱造。
 */
object TranscriptProofreadGuard {
    fun parseAndValidate(
        rawJson: String,
        originalsById: Map<Long, String>,
    ): Map<Long, String> {
        val result = LinkedHashMap<Long, String>()
        val extracted = runCatching {
            val s = rawJson.indexOf('{')
            val e = rawJson.lastIndexOf('}')
            if (s >= 0 && e > s) rawJson.substring(s, e + 1) else rawJson
        }.getOrDefault(rawJson)
        val arr = runCatching { JSONObject(extracted).optJSONArray("corrections") }.getOrNull() ?: return emptyMap()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optLong("id", -1L)
            val original = originalsById[id]?.trim() ?: continue
            val candidate = obj.optString("text").trim()
            if (candidate.isEmpty() || candidate == original) continue
            if (isSafeHomophoneCorrection(original, candidate)) {
                result[id] = candidate
            }
        }
        return result
    }

    fun isSafeHomophoneCorrection(original: String, candidate: String): Boolean {
        val origBare = original.filter { it.isLetterOrDigit() }
        val candBare = candidate.filter { it.isLetterOrDigit() }
        if (origBare.isEmpty() || candBare.isEmpty()) return false
        val minLen = (origBare.length * 0.70f).toInt().coerceAtLeast(1)
        val maxLen = (origBare.length * 1.32f).toInt() + 4
        if (candBare.length !in minLen..maxLen) return false

        // 至少保留一定字符重叠（纯同音改字允许单句改 1~4 字，防止整句被重写成别的含义）
        if (origBare.length >= 6) {
            val origCounts = HashMap<Char, Int>()
            for (ch in origBare.lowercase()) {
                origCounts[ch] = (origCounts[ch] ?: 0) + 1
            }
            var overlap = 0
            for (ch in candBare.lowercase()) {
                val c = origCounts[ch] ?: 0
                if (c > 0) {
                    overlap++
                    origCounts[ch] = c - 1
                }
            }
            val ratio = overlap.toFloat() / origBare.length.toFloat()
            if (ratio < 0.45f) return false
        }
        return true
    }
}

/**
 * 纯 JVM 可测的端侧/云端通用 JSON 解析与分批器。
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

    data class ParsedCombinedBatch(
        val event: ParsedEvent?,
        val items: List<ParsedItem>,
    )

    fun chunkLinesForMicroTask(
        linesAsc: List<TranscriptLineEntity>,
        maxCharsPerBatch: Int = 1_800,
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

    fun parseCombinedBatch(rawJson: String): ParsedCombinedBatch? = runCatching {
        val jsonStr = extractJsonObject(rawJson)
        val obj = JSONObject(jsonStr)
        val event = parseEventSummary(jsonStr)
        val items = parseItems(jsonStr)
        if (event == null && items.isEmpty() && !obj.has("items")) return null
        ParsedCombinedBatch(event = event, items = items)
    }.getOrNull()

    private fun extractJsonObject(raw: String): String {
        val trimmed = raw.trim()
        val first = trimmed.indexOf('{')
        val last = trimmed.lastIndexOf('}')
        return if (first >= 0 && last > first) trimmed.substring(first, last + 1) else trimmed
    }
}

/**
 * 双模 AI 复盘与证据级回忆查证协调器（全本地保底 + 可选云端 OpenAI/DeepSeek 容灾）：
 * - 默认 100% 离线调用 `:local_llm`（llama.cpp + GBNF + 4096 上下文）；
 * - 若用户显式开启可选云端 LLM 且自填 Key，则优先走云端提质（长对话与嵌入式术语纠错更强），云端断网自动无缝回退本机；
 * - 完整修复了失败吞错、重复插库、无取消中断、2048 截断与 DigestJournal 恢复。
 */
class LocalDigestCoordinator(
    private val context: Context,
    private val database: DayTalkDatabase,
    private val digestJournal: DigestJournal,
    private val preferences: PreferencesStore,
    private val secretStore: SecretStore,
    private val cloudClient: OpenAiCompatibleLlmClient = OpenAiCompatibleLlmClient(),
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
    @Volatile private var activeJob: Job? = null
    private var idleUnbindJob: Job? = null

    fun triggerDailyDigest(logicalDate: String, preferredTier: LocalModelTier, forceFullDay: Boolean = false) {
        if (activeJob?.isActive == true) return
        activeJob = scope.launch {
            runDailyDigestSuspend(logicalDate, preferredTier, forceFullDay)
        }
    }

    fun cancelActiveDigest() {
        idleUnbindJob?.cancel()
        idleUnbindJob = null
        activeJob?.cancel()
        activeJob = null
        inFlight.values.forEach { it.cancel() }
        inFlight.clear()
        runCatching {
            remoteMessenger?.send(Message.obtain(null, LocalLlmService.MSG_CANCEL_ALL))
        }
        unbindServiceQuietly()
        runCatching { context.stopService(Intent(context, LocalLlmService::class.java)) }
        _state.update {
            it.copy(
                isRunning = false,
                stageLabel = "",
                progress = 0f,
                lastError = "已手动取消复盘并释放模型内存",
            )
        }
    }

    suspend fun runDailyDigestSuspend(
        logicalDate: String,
        preferredTier: LocalModelTier,
        forceFullDay: Boolean = false,
    ) {
        if (!runMutex.tryLock()) return
        val t0 = SystemClock.elapsedRealtime()
        try {
            val settings = preferences.settings.first()
            val cloudKey = secretStore.getEffectiveCloudLlmApiKey(settings.cloudLlmProviderId)
            val wantCloud = settings.cloudLlmEnabled && cloudKey.isNotBlank()
            val providerShort = CloudLlmCatalog.findById(settings.cloudLlmProviderId).shortName
            val chargingNow = isDeviceCharging()
            val resolvedLocal = LocalLlmModelRegistry.resolveEffectiveModelFile(context, preferredTier, chargingNow)
            val localModelFile = resolvedLocal?.first
            val effectiveTier = resolvedLocal?.second

            if (!wantCloud && localModelFile == null) {
                _state.update {
                    it.copy(
                        isRunning = false,
                        lastError = "未配置云端 API Key 且尚未安装本机 4B 保底模型（推荐在「我的 → 云端主力大模型」填写 Key，或在模型中心下载 4B 断网保底）",
                    )
                }
                return
            }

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
            val calendarBlock = DigestRules.buildCompactCalendar(dateParsed)
            val ownerSpeakerId = database.memoryDao().getOwnerSpeaker()?.id

            val alreadyAllDigested = allLines.all { it.digestedAtMs != null }
            val isFullRebuild = forceFullDay || alreadyAllDigested
            val targetLines = if (isFullRebuild) {
                // 仅清理未手改、未标星的旧 AI 自动产物，彻底杜绝重复堆叠且保护用户手动编辑！
                database.memoryDao().deleteAutoEventsByDate(logicalDate)
                database.memoryDao().deleteAutoItemsByDate(logicalDate)
                database.transcriptDao().resetDigestedForDate(logicalDate)
                allLines
            } else {
                allLines.filter { it.digestedAtMs == null }
            }

            val existingItems = database.memoryDao().listItemsByDateAsc(logicalDate)
            val existingSignatures = existingItems.mapTo(HashSet()) {
                DigestRules.normalizeItemSignature(it.kind, it.content)
            }

            val localLabel = localTierDisplayLabel(preferredTier, effectiveTier)
            val backendLabel = if (wantCloud) "云端 $providerShort · ${settings.cloudLlmModel}" else "$localLabel（本地保底）"
            _state.update {
                LocalDigestState(
                    isRunning = true,
                    stageLabel = "正在启动 $backendLabel…",
                    progress = 0.08f,
                    activeBackendLabel = backendLabel,
                )
            }

            val maxBatchChars = if (wantCloud) 4_200 else 2_100
            val batches = LocalDigestParser.chunkLinesForMicroTask(targetLines, maxCharsPerBatch = maxBatchChars)
            val lineById = allLines.associateBy { it.id }
            var createdEvents = 0
            var createdItems = 0
            var failedBatches = 0
            var usedLocalFallback = false
            var lastBatchError: String? = null

            val customRulesClause = if (settings.customDigestRules.isNotBlank()) {
                "\n【用户自定义整理口径（冲突时以此为准）】\n${settings.customDigestRules.trim()}"
            } else {
                ""
            }

            val sysCombined = """
                你是 DayTalk 个人声音档案馆的整理引擎。严格依据提供的原话，单次输出事件卡片与明确条目，严禁杜撰未提及的人名或事实：
                1. scene 必选：工作、会议、生活、灵感自述、对话、媒体、其他；title 8~18字，summary 1~2句，points 1~3条要点。
                2. items 宁缺毋滥（无则 []）：MY_PROMISE(我答应别人)、THEIR_PROMISE(别人答应我)、TODO(我明确待办)、CONFUSION(生僻词/疑点，explanation写简解)、IDEA(灵感)。
                严格输出 JSON：{"scene":"...","title":"...","summary":"...","points":["..."],"items":[{"kind":"...","content":"...","counterparty":"...","due_text":"...","explanation":"...","line_id":123}]}。$customRulesClause
            """.trimIndent()

            for ((idx, batch) in batches.withIndex()) {
                coroutineContext.ensureActive()
                val batchKey = "digest_${logicalDate}_${batch.first().id}_${batch.last().id}"
                val idsJson = JSONArray(batch.map { it.id }).toString()
                val transcriptBlock = LocalDigestParser.formatBatchLines(batch, bookmarks)

                // ── 合并微任务：单次调用同步产出事件卡片 + 承诺/待办/盲区（推理次数与 Prefill 直接减半）──
                _state.update {
                    it.copy(
                        stageLabel = "阶段 1/2 · 提炼事件与承诺（${idx + 1}/${batches.size}）…",
                        progress = 0.15f + 0.63f * (idx.toFloat() / batches.size.coerceAtLeast(1)),
                    )
                }
                val cbKey = "${batchKey}_cb"
                val cachedCb = database.memoryDao().getPendingDigest(cbKey)?.rawReply
                val cbUser = DigestRules.trimUserPromptSafely(
                    """
                    $calendarBlock

                    【对话原话】
                    $transcriptBlock

                    请一步输出本段对话的 1 张事件卡片及明确出现的待办/承诺/术语盲区/灵感（无条目则 items 为 []）。
                    """.trimIndent(),
                    maxChars = if (wantCloud) 6_000 else 2_500,
                )
                val cbOutcome = if (!cachedCb.isNullOrBlank()) {
                    DualGenerateOutcome(text = cachedCb, fallbackToLocal = false, error = null)
                } else {
                    digestJournal.recordInFlight(cbKey, logicalDate, idsJson)
                    generateDualMode(
                        settings = settings,
                        cloudKey = cloudKey,
                        localModelFile = localModelFile,
                        logicalDate = logicalDate,
                        systemPrompt = sysCombined,
                        userPrompt = cbUser,
                        gbnfGrammar = GbnfSchemas.COMBINED_BATCH_GBNF,
                        maxTokens = 520,
                        temperature = 0.2f,
                    )
                }
                if (cbOutcome.fallbackToLocal) usedLocalFallback = true

                var batchOk = false
                if (!cbOutcome.text.isNullOrBlank()) {
                    digestJournal.persistRawReplyBeforeParse(cbKey, logicalDate, idsJson, cbOutcome.text)
                    val parsed = LocalDigestParser.parseCombinedBatch(cbOutcome.text)
                    if (parsed != null) {
                        var insertedEventId: Long? = null
                        val parsedEv = parsed.event
                        if (parsedEv != null) {
                            val people = batch.map { it.speakerName }
                                .filter { it.isNotBlank() && it != "我 / 现场" && it != "未识别" && it != "本机外放" }
                                .distinct()
                            insertedEventId = database.memoryDao().insertEvent(
                                MemoryEventEntity(
                                    logicalDate = logicalDate,
                                    startAtMs = batch.first().startAtMs,
                                    endAtMs = batch.last().endAtMs.coerceAtLeast(batch.first().startAtMs),
                                    scene = parsedEv.scene,
                                    title = parsedEv.title,
                                    summary = parsedEv.summary,
                                    pointsJson = parsedEv.pointsJson,
                                    peopleJson = JSONArray(people).toString(),
                                ),
                            )
                            database.transcriptDao().bindEventId(batch.map { it.id }, insertedEventId)
                            createdEvents++
                            batchOk = true
                        }
                        for (pi in parsed.items) {
                            if (DigestRules.isDuplicateItem(existingSignatures, pi.kind, pi.content)) continue
                            val srcLine = lineById[pi.lineId] ?: batch.firstOrNull()
                            val isOwner = (ownerSpeakerId != null && srcLine?.speakerId == ownerSpeakerId) ||
                                srcLine?.speakerName == "我"
                            val uncertain = DigestRules.computeAttributionUncertain(
                                speakerName = srcLine?.speakerName,
                                isOwnerConfirmed = isOwner,
                                isManualSpeaker = srcLine?.speakerManual == true,
                            )
                            val dueAtMs = DigestRules.parseDueTextToEpochMs(pi.dueText, dateParsed)
                            database.memoryDao().insertItem(
                                MemoryItemEntity(
                                    eventId = insertedEventId,
                                    logicalDate = logicalDate,
                                    kind = pi.kind,
                                    content = pi.content,
                                    explanation = pi.explanation,
                                    counterparty = pi.counterparty,
                                    dueAtMs = dueAtMs,
                                    status = "OPEN",
                                    attributionUncertain = uncertain,
                                    sourceLineId = srcLine?.id,
                                ),
                            )
                            existingSignatures.add(DigestRules.normalizeItemSignature(pi.kind, pi.content))
                            createdItems++
                            batchOk = true
                        }
                    }
                    digestJournal.markCommitted(cbKey)
                } else {
                    lastBatchError = cbOutcome.error
                    val prevFails = database.memoryDao().getPendingDigest(cbKey)?.failureCount ?: 0
                    digestJournal.quarantineBatch(cbKey, logicalDate, idsJson, prevFails)
                }

                // 只有至少有一项成功解析入库时才标记已消化，绝不静默吞掉整批失败！
                if (batchOk) {
                    database.transcriptDao().markDigested(batch.map { it.id }, System.currentTimeMillis())
                } else {
                    failedBatches++
                }
            }

            // ── 阶段 2/2：3 分钟每日减负简报 ──
            coroutineContext.ensureActive()
            _state.update {
                it.copy(
                    stageLabel = "阶段 2/2 · 生成 3 分钟每日减负简报…",
                    progress = 0.84f,
                )
            }
            val dayEvents = database.memoryDao().listEventsByDateAsc(logicalDate)
            val dayItems = database.memoryDao().listItemsByDateAsc(logicalDate)
            val digestInput = buildString {
                appendLine("日期：$logicalDate，共收录有效原话 ${allLines.size} 条。")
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
                    for (it in dayItems.take(12)) {
                        appendLine("- [${it.kind}] ${it.content}")
                    }
                }
            }.trimEnd()

            val sysBrief = """
                你是 DayTalk 个人声音档案馆的每日减负教练。
                请基于今日记录生成极度精炼、温暖客观的 3 分钟简报，严格输出 JSON：
                {"one_liner":"一句话概括今天主线(≤35字)","top_three":["关键事1","关键事2","关键事3"],"insight":"一句具体观察或明日建议(≤45字)"}。
                严禁空泛鸡汤，严禁杜撰未发生的事。
            """.trimIndent()

            val briefOutcome = generateDualMode(
                settings = settings,
                cloudKey = cloudKey,
                localModelFile = localModelFile,
                logicalDate = logicalDate,
                systemPrompt = sysBrief,
                userPrompt = DigestRules.trimUserPromptSafely(digestInput, maxChars = 2_400),
                gbnfGrammar = GbnfSchemas.DAILY_BRIEFING_GBNF,
                maxTokens = 360,
                temperature = 0.25f,
            )
            if (briefOutcome.fallbackToLocal) usedLocalFallback = true
            if (briefOutcome.text == null && briefOutcome.error != null) {
                lastBatchError = briefOutcome.error
            }

            if (!briefOutcome.text.isNullOrBlank()) {
                val parsedBrief = LocalDigestParser.parseBriefing(briefOutcome.text)
                if (parsedBrief != null) {
                    val usedModelTag = if (wantCloud && !usedLocalFallback) {
                        "cloud:${settings.cloudLlmModel}"
                    } else {
                        localModelFile?.nameWithoutExtension ?: "local"
                    }
                    val ownerLines = allLines.count {
                        (ownerSpeakerId != null && it.speakerId == ownerSpeakerId) || it.speakerName == "我"
                    }
                    val commStats = JSONObject().apply {
                        put("lineCount", allLines.size)
                        put("ownerLineCount", ownerLines)
                        put("eventCount", dayEvents.size)
                        put("itemCount", dayItems.size)
                        put("model", usedModelTag)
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
            val modePrefix = when {
                wantCloud && !usedLocalFallback -> "云端 $providerShort (${settings.cloudLlmModel})"
                wantCloud && usedLocalFallback -> "云端不可用已切$localLabel 保底"
                else -> "$localLabel（本地保底）"
            }
            val finalErr = if (failedBatches > 0) {
                "有 $failedBatches/${batches.size} 批整理失败（已保留未消化状态，可稍后重试）：${lastBatchError ?: "模型未返回有效结果"}"
            } else {
                null
            }
            _state.update {
                LocalDigestState(
                    isRunning = false,
                    stageLabel = "",
                    progress = 1f,
                    lastElapsedMs = elapsed,
                    lastError = finalErr,
                    lastSummaryNote = "$modePrefix · 提炼 $createdEvents 个事件、$createdItems 条承诺/盲区（${"%.1f".format(elapsed / 1000f)}s）",
                    activeBackendLabel = modePrefix,
                )
            }
        } catch (_: CancellationException) {
            _state.update {
                it.copy(
                    isRunning = false,
                    stageLabel = "",
                    lastError = "已取消复盘任务",
                )
            }
        } catch (t: Throwable) {
            _state.update {
                it.copy(
                    isRunning = false,
                    stageLabel = "",
                    lastError = t.message ?: t.javaClass.simpleName,
                )
            }
        } finally {
            scheduleIdleUnbind()
            runMutex.unlock()
        }
    }

    /**
     * 证据级「回忆查证」：基于 FTS4 精确召回的 Top-K 原话 + 本地 Qwen3 / 可选云端 LLM，
     * 每句结论必须附带 [^n] 编号出处，并经 DigestRules.sanitizeCitations 严格防幻觉清洗。
     */
    suspend fun runRecallVerify(
        question: String,
        candidateLines: List<TranscriptLineEntity>,
    ): RecallVerifyResult {
        val t0 = SystemClock.elapsedRealtime()
        val trimmedQ = question.trim()
        if (trimmedQ.isEmpty() || candidateLines.isEmpty()) {
            return RecallVerifyResult(
                answer = "未找到可查证的相关原话记录。",
                citations = emptyList(),
                backendLabel = "FTS4",
                elapsedMs = 0L,
            )
        }

        val settings = preferences.settings.first()
        val cloudKey = secretStore.getEffectiveCloudLlmApiKey(settings.cloudLlmProviderId)
        val wantCloud = settings.cloudLlmEnabled && cloudKey.isNotBlank()
        val providerShort = CloudLlmCatalog.findById(settings.cloudLlmProviderId).shortName
        val resolvedLocal = LocalLlmModelRegistry.resolveEffectiveModelFile(
            context = context,
            preferredTier = settings.localModelTier,
            isCharging = isDeviceCharging(),
        )
        val localFile = resolvedLocal?.first
        val effectiveTier = resolvedLocal?.second
        if (!wantCloud && localFile == null) {
            return RecallVerifyResult(
                answer = "",
                citations = emptyList(),
                backendLabel = "未配置模型",
                elapsedMs = 0L,
                error = "请先在「我的 → 云端主力大模型」填写 API Key，或在模型中心下载本机 4B 保底模型",
            )
        }

        val topLines = candidateLines.take(if (wantCloud) 12 else 6)
        val citations = topLines.mapIndexed { i, line ->
            RecallCitation(
                refIndex = i + 1,
                lineId = line.id,
                chunkId = line.chunkId,
                logicalDate = line.logicalDate,
                startAtMs = line.startAtMs,
                speakerName = line.speakerName,
                excerpt = (line.cloudText ?: line.text).trim(),
            )
        }
        val evidenceText = buildString {
            for (c in citations) {
                appendLine("[^${c.refIndex}] ${c.logicalDate} ${LogicalClock.formatHms(c.startAtMs)} ${c.speakerName}：${c.excerpt}")
            }
        }.trimEnd()

        val sysPrompt = """
            你是 DayTalk 证据级回忆查证助手。
            严格规则：
            1. 只能依据下方【原话证据】作答，严禁脑补或编造证据中没有的事实；
            2. 每条结论后面必须标注对应证据编号，格式如 [^1] 或 [^2]；
            3. 若证据不足以回答问题，请直说「现有记录中未明确提到」并列出最接近的线索；
            4. 回答简洁清晰，控制在 180 字以内。
        """.trimIndent()
        val userPrompt = DigestRules.trimUserPromptSafely(
            """
            【用户问题】
            $trimmedQ

            【原话证据】
            $evidenceText
            """.trimIndent(),
            maxChars = if (wantCloud) 5_000 else 2_200,
        )

        val today = LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
        val outcome = generateDualMode(
            settings = settings,
            cloudKey = cloudKey,
            localModelFile = localFile,
            logicalDate = today,
            systemPrompt = sysPrompt,
            userPrompt = userPrompt,
            gbnfGrammar = null,
            maxTokens = 320,
            temperature = 0.15f,
        )
        scheduleIdleUnbind()

        val elapsed = SystemClock.elapsedRealtime() - t0
        val localLabel = localTierDisplayLabel(settings.localModelTier, effectiveTier)
        val label = when {
            wantCloud && !outcome.fallbackToLocal -> "云端 $providerShort (${settings.cloudLlmModel})"
            wantCloud && outcome.fallbackToLocal -> "云端异常已切$localLabel 保底"
            else -> "$localLabel（本地保底）"
        }
        if (outcome.text.isNullOrBlank()) {
            return RecallVerifyResult(
                answer = "",
                citations = emptyList(),
                backendLabel = label,
                elapsedMs = elapsed,
                error = outcome.error ?: "查证失败，请稍后重试",
            )
        }

        val sanitized = DigestRules.sanitizeCitations(outcome.text, validMaxRef = citations.size)
        val usedCitations = if (sanitized.validRefs.isNotEmpty()) {
            sanitized.validRefs.mapNotNull { ref -> citations.firstOrNull { it.refIndex == ref } }
        } else {
            citations.take(3)
        }
        return RecallVerifyResult(
            answer = sanitized.text,
            citations = usedCitations,
            backendLabel = label,
            elapsedMs = elapsed,
        )
    }

    /**
     * 100% 本地离线语境纠错（GER，零云端 API 调用）：
     * 调用本机 Qwen3-4B / 9B / 1.7B 结合上下文与个人词典，专注修正普通话同音错字、中英专词拼写与缺失标点，
     * 并经 TranscriptProofreadGuard 严格防止改写原意，原文自动保留在 originalText 中可随时对照。
     */
    suspend fun proofreadLinesLocally(lines: List<TranscriptLineEntity>): LocalProofreadResult {
        val t0 = SystemClock.elapsedRealtime()
        val candidates = lines.filter { !it.deleted && !it.isPlayback && (it.cloudText ?: it.text).isNotBlank() }.take(10)
        if (candidates.isEmpty()) {
            return LocalProofreadResult(0, 0, "本机离线", 0L, error = "没有可纠错的对话记录")
        }
        val settings = preferences.settings.first()
        val resolvedLocal = LocalLlmModelRegistry.resolveEffectiveModelFile(
            context = context,
            preferredTier = settings.localModelTier,
            isCharging = isDeviceCharging(),
        )
        if (resolvedLocal == null) {
            return LocalProofreadResult(
                updatedCount = 0,
                checkedCount = candidates.size,
                engineLabel = "未安装本地模型",
                elapsedMs = 0L,
                error = "请先在模型中心下载本地 4B / 1.7B 大模型",
            )
        }
        val (modelFile, effectiveTier) = resolvedLocal
        val engineLabel = localTierDisplayLabel(settings.localModelTier, effectiveTier)

        val hotwords = runCatching {
            database.memoryDao().listHotwords().map { it.word }.take(40)
        }.getOrDefault(emptyList())
        val speakers = runCatching {
            database.memoryDao().listSpeakers().map { it.name }.filter { it.length >= 2 && it != "未识别" }.take(15)
        }.getOrDefault(emptyList())

        val originalsById = candidates.associate { it.id to (it.cloudText ?: it.text).trim() }
        val dialogueBlock = buildString {
            for (line in candidates) {
                val txt = originalsById[line.id].orEmpty()
                appendLine("""{"id":${line.id},"speaker":"${line.speakerName}","text":${JSONObject.quote(txt)}}""")
            }
        }.trimEnd()

        val sysPrompt = """
            你是离线语音转写同音字与专词校对专家。
            严格规则：
            1. 结合整段上下文，仅修正明显的普通话同音错字、方言谐音误写、中英混读专词拼写错误（如 爱吐西→I2C、杰米尼→Gemini）以及明显缺失的标点；
            2. 严禁总结、严禁润色改写口语风格、严禁增删原意；
            3. 无需修改的句子不要放进 corrections 数组；
            4. 严格输出 JSON：{"corrections":[{"id":123,"text":"修正后的整句"}]}。
        """.trimIndent()

        val userPrompt = DigestRules.trimUserPromptSafely(
            buildString {
                if (hotwords.isNotEmpty()) {
                    appendLine("【个人常用术语与纠错词典】${hotwords.joinToString("、")}")
                }
                if (speakers.isNotEmpty()) {
                    appendLine("【已知人物】${speakers.joinToString("、")}")
                }
                appendLine("【待校对原话】")
                append(dialogueBlock)
            },
            maxChars = 2_400,
        )

        val remote = ensureBoundService()
            ?: return LocalProofreadResult(0, candidates.size, engineLabel, 0L, error = "无法连接本机推理服务")

        val raw = callRemoteGenerate(
            remote = remote,
            modelPath = modelFile.absolutePath,
            systemPrompt = sysPrompt,
            userPrompt = userPrompt,
            gbnfGrammar = GbnfSchemas.PROOFREAD_GBNF,
            enableThinking = false,
            maxTokens = 640,
            contextSize = 4096,
            temperature = 0.05f,
        )
        scheduleIdleUnbind()

        val elapsed = SystemClock.elapsedRealtime() - t0
        if (raw.isNullOrBlank()) {
            return LocalProofreadResult(
                updatedCount = 0,
                checkedCount = candidates.size,
                engineLabel = engineLabel,
                elapsedMs = elapsed,
                error = _state.value.lastError ?: "本机纠错未返回结果",
            )
        }

        val validated = TranscriptProofreadGuard.parseAndValidate(raw, originalsById)
        for ((id, fixedText) in validated) {
            database.transcriptDao().updateLineText(id, fixedText)
        }
        return LocalProofreadResult(
            updatedCount = validated.size,
            checkedCount = candidates.size,
            engineLabel = engineLabel,
            elapsedMs = elapsed,
        )
    }

    private data class DualGenerateOutcome(
        val text: String?,
        val fallbackToLocal: Boolean,
        val error: String?,
    )

    private suspend fun generateDualMode(
        settings: DayTalkSettings,
        cloudKey: String,
        localModelFile: File?,
        logicalDate: String,
        systemPrompt: String,
        userPrompt: String,
        gbnfGrammar: String?,
        maxTokens: Int,
        temperature: Float,
    ): DualGenerateOutcome {
        var cloudErr: String? = null
        if (settings.cloudLlmEnabled && cloudKey.isNotBlank()) {
            val cloudRes = runCatching {
                cloudClient.chatCompletion(
                    baseUrl = settings.cloudLlmBaseUrl,
                    apiKey = cloudKey,
                    model = settings.cloudLlmModel,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    expectJson = gbnfGrammar != null,
                    maxTokens = maxTokens.coerceAtLeast(512),
                    temperature = temperature,
                )
            }
            if (cloudRes.isSuccess) {
                val resp = cloudRes.getOrThrow()
                runCatching {
                    database.usageDao().incrementCloudLlmUsage(
                        logicalDate = logicalDate,
                        inputTokens = resp.promptTokens,
                        outputTokens = resp.completionTokens,
                    )
                }
                return DualGenerateOutcome(text = resp.text, fallbackToLocal = false, error = null)
            } else {
                cloudErr = cloudRes.exceptionOrNull()?.message ?: "云端调用失败"
            }
        }

        if (localModelFile == null) {
            return DualGenerateOutcome(
                text = null,
                fallbackToLocal = false,
                error = cloudErr ?: "未安装本机 GGUF 模型",
            )
        }

        val remote = ensureBoundService()
            ?: return DualGenerateOutcome(
                text = null,
                fallbackToLocal = cloudErr != null,
                error = cloudErr ?: "无法连接 :local_llm 独立推理进程",
            )

        val localText = callRemoteGenerate(
            remote = remote,
            modelPath = localModelFile.absolutePath,
            systemPrompt = systemPrompt,
            userPrompt = userPrompt,
            gbnfGrammar = gbnfGrammar,
            enableThinking = false,
            maxTokens = maxTokens,
            contextSize = 4096,
            temperature = temperature,
        )
        return DualGenerateOutcome(
            text = localText,
            fallbackToLocal = cloudErr != null,
            error = if (localText == null) _state.value.lastError ?: cloudErr else null,
        )
    }

    private suspend fun callRemoteGenerate(
        remote: Messenger,
        modelPath: String,
        systemPrompt: String,
        userPrompt: String,
        gbnfGrammar: String?,
        enableThinking: Boolean,
        maxTokens: Int,
        contextSize: Int,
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
                if (gbnfGrammar != null) putString("gbnfGrammar", gbnfGrammar)
                putBoolean("enableThinking", enableThinking)
                putInt("maxTokens", maxTokens)
                putInt("contextSize", contextSize)
                putFloat("temperature", temperature)
            }
        }

        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            inFlight.remove(reqId)
            return null
        }

        val reply = withTimeoutOrNull(300_000L) { deferred.await() }
        inFlight.remove(reqId)
        if (reply == null || !reply.getBoolean("ok", false)) {
            val err = reply?.getString("error") ?: "本机推理超时（已释放）"
            _state.update { it.copy(lastError = "本机推理提示: $err") }
            if (reply == null) {
                runCatching { remote.send(Message.obtain(null, LocalLlmService.MSG_CANCEL_ALL)) }
            }
            return null
        }
        return reply.getString("text")
    }

    private fun isDeviceCharging(): Boolean {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun localTierDisplayLabel(
        preferredTier: LocalModelTier,
        effectiveTier: LocalModelTier?,
    ): String = when (effectiveTier) {
        LocalModelTier.ULTRA_9B -> "本机 9B（插电深度）"
        LocalModelTier.FLAGSHIP_4B -> if (preferredTier == LocalModelTier.ULTRA_9B) {
            "本机 4B（日常疾速·插电切9B）"
        } else {
            "本机 4B"
        }
        LocalModelTier.LITE_1_7B -> "本机 1.7B"
        null -> "本机离线"
    }

    private fun scheduleIdleUnbind() {
        if (serviceConn == null) return
        idleUnbindJob?.cancel()
        idleUnbindJob = scope.launch {
            delay(IDLE_UNBIND_MS)
            if (inFlight.isEmpty() && !runMutex.isLocked) {
                unbindServiceQuietly()
            }
        }
    }

    private suspend fun ensureBoundService(): Messenger? {
        idleUnbindJob?.cancel()
        idleUnbindJob = null
        remoteMessenger?.let { return it }
        val connected = CompletableDeferred<Messenger?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val m = Messenger(service)
                remoteMessenger = m
                connected.complete(m)
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                unbindServiceQuietly()
                inFlight.values.forEach { it.cancel() }
                inFlight.clear()
            }

            override fun onBindingDied(name: ComponentName?) {
                onServiceDisconnected(name)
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

    companion object {
        private const val IDLE_UNBIND_MS = 60_000L
    }
}
