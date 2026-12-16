package com.daytalk.app.asr

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.icu.text.Transliterator
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.AsrLanguageMode
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.CloudAsrProvider
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.PreferencesStore
import com.daytalk.app.core.SecretStore
import com.daytalk.app.data.AudioChunkEntity
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.data.TranscriptLineEntity
import com.daytalk.app.data.VoiceprintSampleEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class AsrQueueSnapshot(
    val senseVoiceReady: Boolean = false,
    val streamingReady: Boolean = false,
    val voiceprintReady: Boolean = false,
    val diarizationReady: Boolean = false,
    val denoiserReady: Boolean = false,
    val dpdfnetReady: Boolean = false,
    val npuReady: Boolean = false,
    val lastUsedNpu: Boolean = false,
    val activeEngineName: String = "",
    val refineEngineName: String = "",
    val pendingCount: Int = 0,
    val processingChunkId: Long? = null,
    val completedSessionCount: Int = 0,
    val autoRefinedSessionCount: Int = 0,
    val lastRtf: Float = 0f,
    val lastError: String? = null,
)

/**
 * 纯 JVM 可测的离线二阶段自动精校决策器：
 * - 会议连录模式（CONTINUOUS_HIFI）自动升级 1.7B / FireRedASR；
 * - 远场小声导致轻量引擎漏字或空输出（>=6s 人声却字数密度偏低）自动触发二遍精校。
 */
object AutoRefinePolicy {
    fun isHighTierEngine(specId: String?): Boolean =
        specId == LocalAsrModelCatalog.QWEN3_ASR_1_7B.id ||
            specId == LocalAsrModelCatalog.FIRERED_ASR_L.id

    fun shouldAutoEscalateChunk(
        captureMode: String,
        durationMs: Long,
        transcribedBareChars: Int,
        dailySpecId: String?,
        refineSpecId: String?,
    ): Boolean {
        if (refineSpecId == null || !isHighTierEngine(refineSpecId)) return false
        if (isHighTierEngine(dailySpecId)) return false
        if (captureMode == CaptureMode.CONTINUOUS_HIFI.name) return true
        // 超过 6 秒的已确认语音块若仅产出极少字符（疑似远场小声被轻量引擎漏听），立即升级精校
        val minExpectedChars = (durationMs / 2_500L).toInt().coerceAtLeast(2)
        if (durationMs >= 6_000L && transcribedBareChars < minExpectedChars) return true
        return false
    }
}

/**
 * 双模转写、GTCRN 降噪与 Pyannote+CAM++ 说话人协调器：
 * - 支持高通 QNN HTP NPU（默认）与 CPU 模式切换，以及智能省电 / 粤语方言 / 语义高精度日常档位；
 * - 支持时间轴单段一键「✨ 本地精校」（优先 Qwen3-ASR-1.7B int8，零流量保底）与「云端精校」；
 * - 支持 Pyannote 3.0 + CAM++ 多人说话人分离（先经单人快速预检省电）与熟人声纹认人。
 */
class AsrQueueCoordinator(
    private val context: Context,
    private val database: DayTalkDatabase,
    private val preferences: PreferencesStore,
    private val secretStore: SecretStore,
    private val baiduAsrClient: BaiduProAsrClient,
    private val openAiAsrClient: OpenAiCompatAsrClient = OpenAiCompatAsrClient(),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()
    private val failureCounts = ConcurrentHashMap<Long, Int>()
    private val vpReqSeq = AtomicLong(1L)

    private val _snapshot = MutableStateFlow(AsrQueueSnapshot())
    val snapshot: StateFlow<AsrQueueSnapshot> = _snapshot.asStateFlow()

    @Volatile private var lastScreenOffBatchUptimeMs: Long = 0L
    @Volatile private var lastPreferQnnNpu: Boolean? = null
    private var deferredBatchJob: Job? = null
    private var idleUnbindJob: Job? = null

    private val refinedChunkIds: MutableSet<Long> by lazy { loadRefinedChunkIds() }
    private var chargingRefineJob: Job? = null

    private val wakeKickReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_POWER_CONNECTED) {
                kick(forceImmediate = true)
            }
            if (action == Intent.ACTION_POWER_CONNECTED) {
                triggerChargingAutoRefine()
            }
        }
    }

    private val homophoneCorrector: HomophoneCorrector by lazy {
        val transliterator = runCatching { Transliterator.getInstance("Han-Latin") }.getOrNull()
        HomophoneCorrector(
            pinyinLookup = { ch ->
                val readings = LinkedHashSet<String>(4)
                HomophoneCorrector.COMMON_POLYPHONES[ch]?.let { readings.addAll(it) }
                val raw = runCatching { transliterator?.transliterate(ch.toString()) }.getOrNull().orEmpty()
                val normalized = HomophoneCorrector.normalizePinyin(raw)
                if (normalized.isNotEmpty()) readings.add(normalized)
                readings
            },
        )
    }

    private val replyThread = HandlerThread("daytalk-asr-ipc-reply").apply { start() }
    private val inFlight = ConcurrentHashMap<Long, CompletableDeferred<Bundle>>()
    private val vpInFlight = ConcurrentHashMap<Long, CompletableDeferred<Bundle>>()
    private val diarizeInFlight = ConcurrentHashMap<Long, CompletableDeferred<Bundle>>()
    private val replyMessenger = Messenger(
        Handler(replyThread.looper) { msg ->
            when (msg.what) {
                LocalAsrService.MSG_TRANSCRIBE_RESULT -> {
                    val id = msg.data.getLong("chunkId", -1L)
                    inFlight.remove(id)?.complete(Bundle(msg.data))
                    true
                }
                LocalAsrService.MSG_EXTRACT_VOICEPRINT_RESULT -> {
                    val id = msg.data.getLong("reqId", -1L)
                    vpInFlight.remove(id)?.complete(Bundle(msg.data))
                    true
                }
                LocalAsrService.MSG_DIARIZE_RESULT -> {
                    val id = msg.data.getLong("reqId", -1L)
                    diarizeInFlight.remove(id)?.complete(Bundle(msg.data))
                    true
                }
                else -> false
            }
        },
    )

    @Volatile private var remoteMessenger: Messenger? = null
    @Volatile private var serviceConn: ServiceConnection? = null
    @Volatile private var started = false

    fun start() {
        if (started) return
        started = true
        refreshModelFlags()

        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }
            ContextCompat.registerReceiver(context, wakeKickReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }

        scope.launch {
            preferences.settings.collect { settings ->
                if (lastPreferQnnNpu == false && settings.preferQnnNpu) {
                    // 用户手动重新开启 NPU 开关时清除失败缓存，允许重新探测
                    QnnNpuProbeCache.clear(context)
                }
                lastPreferQnnNpu = settings.preferQnnNpu
                refreshModelFlags(settings)
            }
        }

        scope.launch {
            database.audioChunkDao().resetStaleRunningToPending()
            kick(forceImmediate = true)
        }

        scope.launch {
            database.audioChunkDao().observePendingCount().collect { count ->
                _snapshot.update { it.copy(pendingCount = count) }
                if (count > 0) {
                    kick(forceImmediate = false)
                }
            }
        }
    }

    fun refreshModelFlags(settings: DayTalkSettings? = null) {
        val profile = settings?.asrDailyProfile ?: com.daytalk.app.core.AsrDailyProfile.ECO_NPU
        val preferNpu = settings?.preferQnnNpu ?: true
        val npuCachedDisabled = QnnNpuProbeCache.isDisabled(context)
        val offlineSpec = LocalAsrModelCatalog.resolveDailyOfflineSpec(
            context = context,
            profile = profile,
            preferQnnNpu = preferNpu,
            npuFallbackDisabled = npuCachedDisabled,
        )
        val refineSpec = LocalAsrModelCatalog.resolveLocalRefineSpec(context)
        val streamingSpec = LocalAsrModelCatalog.resolveStreamingSpec(context)
        val vpReady = LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT)
        val pyannoteReady = vpReady && LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.PYANNOTE_SEG_3_0)
        val dpdfnetReady = LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.DPDFNET_DENOISER)
        val denoiserReady = dpdfnetReady || LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.GTCRN_DENOISER)
        val npuReady = LocalAsrModelCatalog.hasQnnRuntimeLibs(context) &&
            LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.SENSEVOICE_QNN_30S)
        _snapshot.update {
            it.copy(
                senseVoiceReady = offlineSpec != null,
                streamingReady = streamingSpec != null,
                voiceprintReady = vpReady,
                diarizationReady = pyannoteReady,
                denoiserReady = denoiserReady,
                dpdfnetReady = dpdfnetReady,
                npuReady = npuReady,
                activeEngineName = when (offlineSpec?.id) {
                    LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id -> "SenseVoice NPU"
                    LocalAsrModelCatalog.FIRERED_ASR_L.id -> "FireRedASR-L"
                    LocalAsrModelCatalog.FUNASR_NANO_INT8.id -> "Fun-ASR-Nano"
                    LocalAsrModelCatalog.QWEN3_ASR_0_6B.id -> "Qwen3-ASR-0.6B"
                    LocalAsrModelCatalog.QWEN3_ASR_1_7B.id -> "Qwen3-ASR-1.7B"
                    LocalAsrModelCatalog.SENSEVOICE_CPU.id -> "SenseVoice CPU"
                    else -> ""
                },
                refineEngineName = when (refineSpec?.id) {
                    LocalAsrModelCatalog.QWEN3_ASR_1_7B.id -> "Qwen3-ASR-1.7B"
                    LocalAsrModelCatalog.FIRERED_ASR_L.id -> "FireRedASR-L"
                    LocalAsrModelCatalog.FUNASR_NANO_INT8.id -> "Fun-ASR-Nano"
                    LocalAsrModelCatalog.QWEN3_ASR_0_6B.id -> "Qwen3-ASR-0.6B"
                    LocalAsrModelCatalog.SENSEVOICE_CPU.id -> "SenseVoice CPU"
                    LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id -> "SenseVoice NPU"
                    else -> ""
                },
            )
        }
    }

    fun kick(forceImmediate: Boolean = true) {
        scope.launch {
            drainPendingQueue(forceImmediate)
        }
    }

    /**
     * 对单条/单块录音一键触发「✨ 本地深度精校」（完全离线，优先 Qwen3-ASR-1.7B int8，次选 Fun-ASR-Nano / 0.6B）：
     * 保留 originalText 方便对照，不消耗任何流量。
     */
    suspend fun refineChunkLocally(chunkId: Long): Pair<String, String> = withContext(Dispatchers.IO) {
        val chunk = database.audioChunkDao().getById(chunkId)
            ?: throw IllegalStateException("找不到对应录音片段")
        val file = File(chunk.filePath)
        if (!file.exists()) throw IllegalStateException("原音频文件已清理或不存在")
        if (LocalAsrModelCatalog.resolveLocalRefineSpec(context) == null) {
            throw IllegalStateException("尚未安装本地精校模型，请先在模型中心下载 Qwen3-ASR-1.7B 或 0.6B")
        }

        val settings = preferences.settings.first()
        val hotwords = database.memoryDao().listHotwords().map { it.word }
        val promptHotwords = buildDynamicPromptHotwordsForDate(chunk.logicalDate, hotwords)

        val remote = ensureBoundService()
            ?: throw IllegalStateException("无法连接 :local_asr 本地推理服务")

        val reqKey = -vpReqSeq.getAndIncrement()
        val deferred = CompletableDeferred<Bundle>()
        inFlight[reqKey] = deferred

        val msg = Message.obtain(null, LocalAsrService.MSG_TRANSCRIBE_CHUNK).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong("chunkId", reqKey)
                putString("filePath", chunk.filePath)
                putString("hotwordsCsv", promptHotwords)
                putString("languageCode", settings.asrLanguage.code)
                putString("dailyProfile", settings.asrDailyProfile.name)
                putBoolean("preferQnnNpu", settings.preferQnnNpu)
                putBoolean("gtcrnDenoiseEnabled", settings.gtcrnDenoiseEnabled)
                putBoolean("forceRefineTier", true)
            }
        }
        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            inFlight.remove(reqKey)
            unbindServiceQuietly()
            throw IllegalStateException("本地精校请求发送失败，请重试")
        }

        val reply = withTimeoutOrNull(240_000L) { deferred.await() }
        inFlight.remove(reqKey)
        scheduleIdleUnbind()
        if (reply == null) throw IllegalStateException("本地精校超时")
        if (!reply.getBoolean("ok", false)) {
            throw IllegalStateException(reply.getString("error") ?: "本地精校失败")
        }

        val engineName = reply.getString("engineName").orEmpty().ifBlank { "本地精校" }
        val segmentsJson = reply.getString("segmentsJson").orEmpty()
        val parsed = parseAndCorrectLines(chunk, segmentsJson, hotwords)
        val mergedText = parsed.joinToString(" ") { it.first.text }.trim()
        if (mergedText.isEmpty()) throw IllegalStateException("本地精校未识别到有效语音")

        val existingLines = database.transcriptDao().listByChunkId(chunk.id)
        if (existingLines.size == parsed.size && existingLines.isNotEmpty()) {
            existingLines.forEachIndexed { idx, oldLine ->
                database.transcriptDao().updateLineText(oldLine.id, parsed[idx].first.text)
            }
        } else if (existingLines.isNotEmpty()) {
            database.transcriptDao().updateLineText(existingLines.first().id, mergedText)
            for (extra in existingLines.drop(1)) {
                database.transcriptDao().softDelete(extra.id)
            }
        } else {
            database.transcriptDao().insertAll(parsed.map { it.first })
            database.audioChunkDao().updateAsrStatus(chunk.id, "DONE")
        }
        markChunkRefined(chunk.id)
        mergedText to engineName
    }

    /**
     * 对单条/单块录音一键触发「云端精校」（仅用户主动点击才联网，结果写入 cloudText 保留端侧原文对照）。
     */
    suspend fun refineChunkWithCloud(chunkId: Long): String = withContext(Dispatchers.IO) {
        val chunk = database.audioChunkDao().getById(chunkId)
            ?: throw IllegalStateException("找不到对应录音片段")
        val file = File(chunk.filePath)
        if (!file.exists()) throw IllegalStateException("原音频文件已清理或不存在")

        val settings = preferences.settings.first()
        val hotwords = database.memoryDao().listHotwords().map { it.word }
        val promptTerms = hotwords.map { HomophoneCorrector.extractPromptTerm(it) }
            .filter { it.length >= 2 }
            .distinct()
            .take(50)
            .joinToString(", ")

        val rawCloudText = transcribeViaCloud(file, settings, promptTerms)
        if (rawCloudText.isBlank()) throw IllegalStateException("云端未识别到有效语音")

        val corrected = applyDictionaryAndRecordHits(rawCloudText, hotwords)
        val existingLines = database.transcriptDao().listByChunkId(chunk.id)
        if (existingLines.size == 1) {
            database.transcriptDao().updateCloudText(existingLines[0].id, corrected)
        } else if (existingLines.isNotEmpty()) {
            database.transcriptDao().updateCloudText(existingLines.first().id, corrected)
            for (extra in existingLines.drop(1)) {
                database.transcriptDao().softDelete(extra.id)
            }
        } else {
            val isPlaybackHeavy = chunk.durationMs > 0L && chunk.playbackMs * 2L >= chunk.durationMs
            database.transcriptDao().insert(
                TranscriptLineEntity(
                    chunkId = chunk.id,
                    logicalDate = chunk.logicalDate,
                    startAtMs = chunk.startAtMs,
                    endAtMs = chunk.endAtMs,
                    text = corrected,
                    cloudText = corrected,
                    isPlayback = isPlaybackHeavy,
                    speakerName = if (isPlaybackHeavy) "本机外放" else "未识别",
                ),
            )
            database.audioChunkDao().updateAsrStatus(chunk.id, "DONE")
        }
        corrected
    }

    /**
     * 从历史原话一键标注说话人并同步学习其本机 CAM++ 声纹样本（越标越准）。
     */
    suspend fun tagLineSpeakerAndEnrollVoiceprint(
        line: TranscriptLineEntity,
        speakerId: Long,
        speakerName: String,
    ): String = withContext(Dispatchers.IO) {
        database.transcriptDao().updateLineSpeaker(
            id = line.id,
            speakerId = speakerId,
            speakerName = speakerName,
            manual = true,
        )
        val chunk = database.audioChunkDao().getById(line.chunkId) ?: return@withContext "已标记说话人为「$speakerName」"
        if (chunk.audioDeleted || !File(chunk.filePath).exists()) {
            return@withContext "已标记为「$speakerName」（原声已清理，未提取声纹）"
        }
        if (!LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT)) {
            return@withContext "已标记为「$speakerName」（在模型中心下载 28MB CAM++ 声纹模型后即可自动学习声纹）"
        }

        val startOff = (line.startAtMs - chunk.startAtMs).coerceAtLeast(0L)
        val endOff = (line.endAtMs - chunk.startAtMs).coerceAtLeast(startOff + 1_500L)
        val emb = requestVoiceprintEmbedding(chunk.filePath, startOff, endOff)
        if (emb != null && emb.isNotEmpty()) {
            database.memoryDao().insertVoiceprintSample(
                VoiceprintSampleEntity(
                    speakerId = speakerId,
                    sourceId = chunk.sourceId,
                    embeddingBlob = emb,
                    durationMs = (endOff - startOff).coerceAtLeast(1_000L),
                    trustedManual = true,
                    sourceChunkId = chunk.id,
                ),
            )
            "已标记为「$speakerName」并同步学习本机声纹 ✓"
        } else {
            "已标记为「$speakerName」（该句语音偏短，未能提取有效声纹）"
        }
    }

    /**
     * 从一段主动录制的音频文件直接注册某人物（如机主「我」）的本机 CAM++ 声纹样本。
     */
    suspend fun enrollVoiceprintFromAudioFile(
        audioFile: File,
        speakerId: Long,
        sourceId: String = CaptureService.SOURCE_PHONE_MIC,
        durationMs: Long = 5_000L,
    ): Boolean = withContext(Dispatchers.IO) {
        if (!audioFile.exists()) return@withContext false
        val emb = requestVoiceprintEmbedding(audioFile.absolutePath, 0L, Long.MAX_VALUE) ?: return@withContext false
        if (emb.isEmpty()) return@withContext false
        database.memoryDao().insertVoiceprintSample(
            VoiceprintSampleEntity(
                speakerId = speakerId,
                sourceId = sourceId,
                embeddingBlob = emb,
                durationMs = durationMs,
                trustedManual = true,
                sourceChunkId = null,
            ),
        )
        true
    }

    private suspend fun drainPendingQueue(forceImmediate: Boolean) {
        if (!drainMutex.tryLock()) return
        try {
            val settings = preferences.settings.first()
            refreshModelFlags(settings)
            val canUseCloud = canUseCloudAsr(settings)
            val hasLocalModel = LocalAsrModelCatalog.resolveDailyOfflineSpec(
                context,
                settings.asrDailyProfile,
                settings.preferQnnNpu,
            ) != null
            if (!hasLocalModel && !canUseCloud) {
                return
            }

            // 息屏省电批转策略：若未充电且屏幕熄灭、非手动触发且距上次批转未满 10 分钟，则安排定时唤醒而非永久放弃
            if (!forceImmediate && settings.asrPowerSaveBatch && !isScreenOnOrCharging()) {
                val nowUptime = SystemClock.uptimeMillis()
                val batchPreview = database.audioChunkDao().nextPendingForAsr(limit = 3)
                val hasUrgent = batchPreview.any {
                    it.captureMode == CaptureMode.CONTINUOUS_HIFI.name || it.sourceId == CaptureService.SOURCE_IMPORTED
                }
                val elapsed = nowUptime - lastScreenOffBatchUptimeMs
                if (!hasUrgent && lastScreenOffBatchUptimeMs > 0L && elapsed < SCREEN_OFF_BATCH_INTERVAL_MS) {
                    scheduleDeferredBatch((SCREEN_OFF_BATCH_INTERVAL_MS - elapsed).coerceIn(5_000L, SCREEN_OFF_BATCH_INTERVAL_MS))
                    return
                }
                lastScreenOffBatchUptimeMs = nowUptime
            }
            deferredBatchJob?.cancel()
            deferredBatchJob = null

            while (true) {
                val batch = database.audioChunkDao().nextPendingForAsr(limit = 6)
                if (batch.isEmpty()) break

                val latestSettings = preferences.settings.first()
                var stopLoop = false
                for (chunk in batch) {
                    val outcome = processOneChunk(chunk, latestSettings)
                    if (outcome == ChunkOutcome.ABORT_NO_MODEL) {
                        stopLoop = true
                        break
                    }
                }
                if (stopLoop) break
            }
        } finally {
            _snapshot.update { it.copy(processingChunkId = null) }
            scheduleIdleUnbind()
            drainMutex.unlock()
            if (isDeviceCharging()) {
                triggerChargingAutoRefine()
            }
        }
    }

    private enum class ChunkOutcome { DONE, RETRY_LATER, ABORT_NO_MODEL }

    private suspend fun processOneChunk(chunk: AudioChunkEntity, settings: DayTalkSettings): ChunkOutcome {
        val file = File(chunk.filePath)
        if (!file.exists() || file.length() == 0L) {
            database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
            return ChunkOutcome.DONE
        }

        _snapshot.update { it.copy(processingChunkId = chunk.id, lastError = null) }
        database.audioChunkDao().updateAsrStatus(chunk.id, "RUNNING")

        val hotwordEntries = runCatching { database.memoryDao().listHotwords().map { it.word } }.getOrDefault(emptyList())
        val promptHotwords = buildDynamicPromptHotwordsForDate(chunk.logicalDate, hotwordEntries)

        // 1) 若用户显式开启了全量云端 ASR，则优先走云端；失败自动无感回退本机离线！
        if (canUseCloudAsr(settings)) {
            val cloudAttempt = runCatching { transcribeViaCloud(file, settings, promptHotwords) }
            if (cloudAttempt.isSuccess) {
                val text = cloudAttempt.getOrThrow()
                val isPlaybackHeavy = chunk.durationMs > 0L && chunk.playbackMs * 2L >= chunk.durationMs
                if (text.isNotBlank()) {
                    val corrected = applyDictionaryAndRecordHits(text, hotwordEntries)
                    val lineId = database.transcriptDao().insert(
                        TranscriptLineEntity(
                            chunkId = chunk.id,
                            logicalDate = chunk.logicalDate,
                            startAtMs = chunk.startAtMs,
                            endAtMs = chunk.endAtMs,
                            text = corrected,
                            originalText = if (corrected != text) text else null,
                            cloudText = corrected,
                            isPlayback = isPlaybackHeavy,
                            speakerName = if (isPlaybackHeavy) "本机外放" else "未识别",
                        ),
                    )
                    database.audioChunkDao().updateAsrStatus(chunk.id, "DONE")
                    if (!isPlaybackHeavy && (settings.voiceprintEnabled || settings.diarizationEnabled)) {
                        runVoiceprintMatchingForChunk(chunk, listOf(lineId to (0L to chunk.durationMs)), settings)
                    }
                } else {
                    database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
                }
                failureCounts.remove(chunk.id)
                _snapshot.update { it.copy(completedSessionCount = it.completedSessionCount + 1, lastError = null) }
                return ChunkOutcome.DONE
            } else {
                _snapshot.update {
                    it.copy(lastError = "云端转写失败已回退本机：${cloudAttempt.exceptionOrNull()?.message.orEmpty()}")
                }
            }
        }

        // 2) 本机离线引擎（默认路径 & 云端断网保底）
        val dailySpec = LocalAsrModelCatalog.resolveDailyOfflineSpec(
            context,
            settings.asrDailyProfile,
            settings.preferQnnNpu,
            npuFallbackDisabled = QnnNpuProbeCache.isDisabled(context),
        )
        if (dailySpec == null) {
            database.audioChunkDao().updateAsrStatus(chunk.id, "PENDING")
            refreshModelFlags(settings)
            return ChunkOutcome.ABORT_NO_MODEL
        }
        val refineSpec = LocalAsrModelCatalog.resolveLocalRefineSpec(context)
        val isPlaybackHeavy = chunk.durationMs > 0L && chunk.playbackMs * 2L >= chunk.durationMs
        val startWithRefineTier = settings.autoLocalRefineEnabled &&
            !isPlaybackHeavy &&
            chunk.captureMode == CaptureMode.CONTINUOUS_HIFI.name &&
            AutoRefinePolicy.isHighTierEngine(refineSpec?.id) &&
            !AutoRefinePolicy.isHighTierEngine(dailySpec.id)

        val remote = ensureBoundService()
        if (remote == null) {
            database.audioChunkDao().updateAsrStatus(chunk.id, "PENDING")
            _snapshot.update { it.copy(lastError = "无法连接 :local_asr 转写服务") }
            return ChunkOutcome.ABORT_NO_MODEL
        }

        val deferred = CompletableDeferred<Bundle>()
        inFlight[chunk.id] = deferred

        val msg = Message.obtain(null, LocalAsrService.MSG_TRANSCRIBE_CHUNK).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong("chunkId", chunk.id)
                putString("filePath", chunk.filePath)
                putString("hotwordsCsv", promptHotwords)
                putString("languageCode", settings.asrLanguage.code)
                putString("dailyProfile", settings.asrDailyProfile.name)
                putBoolean("preferQnnNpu", settings.preferQnnNpu)
                putBoolean("gtcrnDenoiseEnabled", settings.gtcrnDenoiseEnabled)
                putBoolean("forceRefineTier", startWithRefineTier)
            }
        }

        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            inFlight.remove(chunk.id)
            database.audioChunkDao().updateAsrStatus(chunk.id, "PENDING")
            unbindServiceQuietly()
            delay(400L)
            return ChunkOutcome.RETRY_LATER
        }

        val reply = withTimeoutOrNull(240_000L) { deferred.await() }
        inFlight.remove(chunk.id)

        if (reply == null) {
            val fails = (failureCounts[chunk.id] ?: 0) + 1
            failureCounts[chunk.id] = fails
            database.audioChunkDao().updateAsrStatus(chunk.id, if (fails >= 3) "FAILED" else "PENDING")
            _snapshot.update { it.copy(lastError = "段 #${chunk.id} 本地转写超时") }
            return ChunkOutcome.RETRY_LATER
        }

        val ok = reply.getBoolean("ok", false)
        if (!ok) {
            val err = reply.getString("error") ?: "UNKNOWN"
            if (err == "MODEL_NOT_INSTALLED") {
                database.audioChunkDao().updateAsrStatus(chunk.id, "PENDING")
                refreshModelFlags(settings)
                return ChunkOutcome.ABORT_NO_MODEL
            }
            if (err == "FILE_MISSING") {
                database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
                return ChunkOutcome.DONE
            }
            val fails = (failureCounts[chunk.id] ?: 0) + 1
            failureCounts[chunk.id] = fails
            database.audioChunkDao().updateAsrStatus(chunk.id, if (fails >= 3) "FAILED" else "PENDING")
            _snapshot.update { it.copy(lastError = "段 #${chunk.id}: $err") }
            return ChunkOutcome.RETRY_LATER
        }

        var segmentsJson = reply.getString("segmentsJson").orEmpty()
        var rtf = reply.getFloat("rtf", 0f)
        var engineName = reply.getString("engineName").orEmpty()
        var npuActive = reply.getBoolean("npuActive", false)
        var parsed = parseAndCorrectLines(chunk, segmentsJson, hotwordEntries)
        var usedHighTier = startWithRefineTier || AutoRefinePolicy.isHighTierEngine(dailySpec.id)

        // 远场小声/疑似漏字自动升级精校：轻量模型对 >=6s 语音块产出字符异常稀少时，离线自动用 1.7B / FireRedASR 复核一次
        val bareChars = parsed.sumOf { p -> p.first.text.count { it.isLetterOrDigit() } }
        if (settings.autoLocalRefineEnabled &&
            !isPlaybackHeavy &&
            !usedHighTier &&
            AutoRefinePolicy.shouldAutoEscalateChunk(
                captureMode = chunk.captureMode,
                durationMs = chunk.durationMs,
                transcribedBareChars = bareChars,
                dailySpecId = dailySpec.id,
                refineSpecId = refineSpec?.id,
            )
        ) {
            val escalateKey = -vpReqSeq.getAndIncrement()
            val escDeferred = CompletableDeferred<Bundle>()
            inFlight[escalateKey] = escDeferred
            val escMsg = Message.obtain(null, LocalAsrService.MSG_TRANSCRIBE_CHUNK).apply {
                replyTo = replyMessenger
                data = Bundle().apply {
                    putLong("chunkId", escalateKey)
                    putString("filePath", chunk.filePath)
                    putString("hotwordsCsv", promptHotwords)
                    putString("languageCode", settings.asrLanguage.code)
                    putString("dailyProfile", settings.asrDailyProfile.name)
                    putBoolean("preferQnnNpu", settings.preferQnnNpu)
                    putBoolean("gtcrnDenoiseEnabled", settings.gtcrnDenoiseEnabled)
                    putBoolean("forceRefineTier", true)
                }
            }
            if (runCatching { remote.send(escMsg); true }.getOrDefault(false)) {
                val escReply = withTimeoutOrNull(240_000L) { escDeferred.await() }
                inFlight.remove(escalateKey)
                if (escReply != null && escReply.getBoolean("ok", false)) {
                    val escJson = escReply.getString("segmentsJson").orEmpty()
                    val escParsed = parseAndCorrectLines(chunk, escJson, hotwordEntries)
                    val escBare = escParsed.sumOf { p -> p.first.text.count { it.isLetterOrDigit() } }
                    if (escBare > bareChars) {
                        parsed = escParsed
                        segmentsJson = escJson
                        rtf = escReply.getFloat("rtf", rtf)
                        engineName = escReply.getString("engineName").orEmpty().ifBlank { engineName }
                        npuActive = false
                    }
                    usedHighTier = true
                }
            } else {
                inFlight.remove(escalateKey)
            }
        }

        if (parsed.isNotEmpty()) {
            val insertedIds = database.transcriptDao().insertAll(parsed.map { it.first })
            database.audioChunkDao().updateAsrStatus(chunk.id, "DONE")
            if (usedHighTier) markChunkRefined(chunk.id)
            if (!isPlaybackHeavy && (settings.voiceprintEnabled || settings.diarizationEnabled)) {
                val segWindows = insertedIds.zip(parsed.map { it.second })
                runVoiceprintMatchingForChunk(chunk, segWindows, settings)
            } else {
                database.audioChunkDao().updateVoiceprintStatus(chunk.id, "SKIPPED")
            }
        } else {
            database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
            database.audioChunkDao().updateVoiceprintStatus(chunk.id, "SKIPPED")
        }

        failureCounts.remove(chunk.id)
        _snapshot.update {
            it.copy(
                completedSessionCount = it.completedSessionCount + 1,
                lastRtf = rtf,
                lastUsedNpu = npuActive,
                activeEngineName = engineName.ifBlank { it.activeEngineName },
                lastError = null,
            )
        }
        return ChunkOutcome.DONE
    }

    private suspend fun runVoiceprintMatchingForChunk(
        chunk: AudioChunkEntity,
        lineWindows: List<Pair<Long, Pair<Long, Long>>>,
        settings: DayTalkSettings,
    ) {
        if (!LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT)) {
            database.audioChunkDao().updateVoiceprintStatus(chunk.id, "SKIPPED")
            return
        }
        val trustedSamples = if (settings.voiceprintEnabled) {
            database.memoryDao().listTrustedVoiceprintSamples()
        } else {
            emptyList()
        }
        val speakersById = database.memoryDao().listSpeakers().associateBy { it.id }

        // 1) 若开启 Pyannote 3.0 多人说话人分离且模型已装：先经单人快速预检，多人对话自动按轮次归类 + 熟人匹配
        if (settings.diarizationEnabled &&
            LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.PYANNOTE_SEG_3_0)
        ) {
            val diarize = requestDiarization(chunk.filePath)
            if (diarize != null && diarize.multiSpeaker && diarize.turns.isNotEmpty()) {
                val clusterVecs = diarize.clusterEmbeddings.mapValues { (_, bytes) ->
                    VoiceprintMatcher.decodeEmbedding(bytes)
                }.filterValues { it.isNotEmpty() }
                val labels = DiarizationMatcher.resolveClusterLabels(
                    clusterEmbeddings = clusterVecs,
                    trustedSamples = trustedSamples,
                    speakersById = speakersById,
                    sourceId = chunk.sourceId,
                )
                for ((lineId, window) in lineWindows) {
                    val clusterId = DiarizationMatcher.dominantClusterForWindow(diarize.turns, window.first, window.second)
                    val resolved = clusterId?.let { labels[it] }
                    if (resolved != null) {
                        database.transcriptDao().updateLineSpeaker(
                            id = lineId,
                            speakerId = resolved.speakerId,
                            speakerName = resolved.speakerName,
                            manual = false,
                        )
                    }
                }
                database.audioChunkDao().updateVoiceprintStatus(chunk.id, "DONE")
                return
            }
        }

        // 2) 单人对话或未开多人分离：走轻量 CAM++ 声纹匹配
        if (!settings.voiceprintEnabled || trustedSamples.isEmpty()) {
            database.audioChunkDao().updateVoiceprintStatus(chunk.id, "SKIPPED")
            return
        }
        for ((lineId, window) in lineWindows) {
            val (startOff, endOff) = window
            val embBytes = requestVoiceprintEmbedding(chunk.filePath, startOff, endOff) ?: continue
            val queryVec = VoiceprintMatcher.decodeEmbedding(embBytes)
            val decision = VoiceprintMatcher.match(
                queryEmbedding = queryVec,
                trustedSamples = trustedSamples,
                speakersById = speakersById,
                sourceId = chunk.sourceId,
            )
            if (decision != null) {
                database.transcriptDao().updateLineSpeaker(
                    id = lineId,
                    speakerId = decision.speakerId,
                    speakerName = decision.speakerName,
                    manual = false,
                )
            }
        }
        database.audioChunkDao().updateVoiceprintStatus(chunk.id, "DONE")
    }

    private suspend fun requestDiarization(filePath: String): DiarizationFileResult? {
        val remote = ensureBoundService() ?: return null
        val reqId = vpReqSeq.getAndIncrement()
        val deferred = CompletableDeferred<Bundle>()
        diarizeInFlight[reqId] = deferred

        val msg = Message.obtain(null, LocalAsrService.MSG_DIARIZE_CHUNK).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong("reqId", reqId)
                putString("filePath", filePath)
            }
        }
        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            diarizeInFlight.remove(reqId)
            return null
        }
        val reply = withTimeoutOrNull(45_000L) { deferred.await() }
        diarizeInFlight.remove(reqId)
        if (reply == null || !reply.getBoolean("ok", false)) return null

        val multiSpeaker = reply.getBoolean("multiSpeaker", false)
        val turnsJson = reply.getString("turnsJson").orEmpty()
        val turns = ArrayList<DiarizationTurn>()
        val arr = runCatching { JSONArray(turnsJson) }.getOrNull()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                turns.add(
                    DiarizationTurn(
                        startMs = obj.optLong("startMs", 0L),
                        endMs = obj.optLong("endMs", 0L),
                        clusterId = obj.optInt("clusterId", 0),
                    ),
                )
            }
        }
        val embBundle = reply.getBundle("clusterEmbeddings")
        val clusterEmbeddings = LinkedHashMap<Int, ByteArray>()
        if (embBundle != null) {
            for (key in embBundle.keySet()) {
                val cid = key.toIntOrNull() ?: continue
                val bytes = embBundle.getByteArray(key) ?: continue
                clusterEmbeddings[cid] = bytes
            }
        }
        return DiarizationFileResult(
            multiSpeaker = multiSpeaker,
            turns = turns,
            clusterEmbeddings = clusterEmbeddings,
        )
    }

    private suspend fun requestVoiceprintEmbedding(
        filePath: String,
        startOffsetMs: Long,
        endOffsetMs: Long,
    ): ByteArray? {
        val remote = ensureBoundService() ?: return null
        val reqId = vpReqSeq.getAndIncrement()
        val deferred = CompletableDeferred<Bundle>()
        vpInFlight[reqId] = deferred

        val msg = Message.obtain(null, LocalAsrService.MSG_EXTRACT_VOICEPRINT).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong("reqId", reqId)
                putString("filePath", filePath)
                putLong("startOffsetMs", startOffsetMs)
                putLong("endOffsetMs", endOffsetMs)
            }
        }
        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            vpInFlight.remove(reqId)
            return null
        }
        val reply = withTimeoutOrNull(30_000L) { deferred.await() }
        vpInFlight.remove(reqId)
        scheduleIdleUnbind()
        if (reply == null || !reply.getBoolean("ok", false)) return null
        return reply.getByteArray("embedding")
    }

    private fun canUseCloudAsr(settings: DayTalkSettings): Boolean {
        if (!settings.cloudAsrEnabled) return false
        return when (settings.cloudAsrProvider) {
            CloudAsrProvider.OPENAI_COMPAT -> secretStore.hasSecret(SecretStore.KEY_CLOUD_ASR_API_KEY)
            CloudAsrProvider.BAIDU_PRO ->
                secretStore.hasSecret(SecretStore.KEY_BAIDU_API_KEY) &&
                    secretStore.hasSecret(SecretStore.KEY_BAIDU_SECRET_KEY)
        }
    }

    private suspend fun transcribeViaCloud(
        file: File,
        settings: DayTalkSettings,
        hotwordPrompt: String,
    ): String {
        return when (settings.cloudAsrProvider) {
            CloudAsrProvider.OPENAI_COMPAT -> {
                val apiKey = secretStore.getSecret(SecretStore.KEY_CLOUD_ASR_API_KEY)
                openAiAsrClient.transcribeFile(
                    endpointUrl = settings.cloudAsrBaseUrl,
                    apiKey = apiKey,
                    model = settings.cloudAsrModel,
                    audioFile = file,
                    languageCode = settings.asrLanguage.code,
                    hotwordPrompt = hotwordPrompt,
                ).text
            }
            CloudAsrProvider.BAIDU_PRO -> {
                val pcm16 = AudioFileDecoder.decodeToMono16k(file)
                val leBytes = ByteBuffer.allocate(pcm16.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
                    for (s in pcm16) putShort(s)
                }.array()
                val devPid = if (settings.asrLanguage == AsrLanguageMode.YUE) {
                    BaiduProAsrClient.DEV_PID_YUE
                } else {
                    BaiduProAsrClient.DEV_PID_PRO_ZH
                }
                baiduAsrClient.transcribePcm16(
                    pcm16LeBytes = leBytes,
                    dailyLimit = settings.baiduDailyLimit,
                    boundaryHour = settings.dayBoundaryHour,
                    devPid = devPid,
                ).text
            }
        }
    }

    private suspend fun parseAndCorrectLines(
        chunk: AudioChunkEntity,
        segmentsJson: String,
        hotwords: List<String>,
    ): List<Pair<TranscriptLineEntity, Pair<Long, Long>>> {
        if (segmentsJson.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(segmentsJson) }.getOrNull() ?: return emptyList()
        val isPlaybackHeavy = chunk.durationMs > 0L && chunk.playbackMs * 2L >= chunk.durationMs
        val out = ArrayList<Pair<TranscriptLineEntity, Pair<Long, Long>>>(arr.length())

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawText = obj.optString("text").trim()
            if (rawText.isEmpty()) continue
            val startOff = obj.optLong("startOffsetMs", 0L).coerceAtLeast(0L)
            val endOff = obj.optLong("endOffsetMs", chunk.durationMs).coerceAtLeast(startOff)
            val corrected = applyDictionaryAndRecordHits(rawText, hotwords)
            val line = TranscriptLineEntity(
                chunkId = chunk.id,
                logicalDate = chunk.logicalDate,
                startAtMs = chunk.startAtMs + startOff,
                endAtMs = chunk.startAtMs + endOff,
                text = corrected,
                originalText = if (corrected != rawText) rawText else null,
                isPlayback = isPlaybackHeavy,
                speakerName = if (isPlaybackHeavy) "本机外放" else "未识别",
            )
            out.add(line to (startOff to endOff))
        }
        return out
    }

    private suspend fun applyDictionaryAndRecordHits(rawText: String, hotwords: List<String>): String {
        if (hotwords.isEmpty()) return rawText
        val res = homophoneCorrector.correct(rawText, hotwords)
        if (res.matchedEntries.isNotEmpty()) {
            for (entry in res.matchedEntries.distinct()) {
                runCatching { database.memoryDao().incrementHotwordHit(entry, 1) }
            }
        }
        return res.correctedText
    }

    private fun isDeviceCharging(): Boolean {
        val batteryIntent = runCatching {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
    }

    private fun isScreenOnOrCharging(): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive == true) return true
        return isDeviceCharging()
    }

    private suspend fun buildDynamicPromptHotwordsForDate(
        logicalDate: String,
        userHotwords: List<String>,
    ): String {
        val speakers = runCatching { database.memoryDao().listSpeakers().map { it.name } }.getOrDefault(emptyList())
        val recentTexts = runCatching {
            database.transcriptDao().listByLogicalDateAsc(logicalDate)
                .takeLast(12)
                .map { it.cloudText ?: it.text }
        }.getOrDefault(emptyList())
        return HomophoneCorrector.buildDynamicPromptHotwords(
            userHotwords = userHotwords,
            speakerNames = speakers,
            recentTranscriptTexts = recentTexts,
            maxTerms = 60,
        )
    }

    /**
     * 充电闲时离线自动精校：
     * 当手机插电充电且用户已安装 Qwen3-ASR-1.7B / FireRedASR-L 时，静默把当天尚未精校的有效语音段升级一遍，
     * 保留 originalText 对照；一旦拔电或有新实时段排队立即让出资源。
     */
    private fun triggerChargingAutoRefine() {
        if (chargingRefineJob?.isActive == true) return
        chargingRefineJob = scope.launch {
            delay(4_000L)
            if (!isDeviceCharging()) return@launch
            val settings = preferences.settings.first()
            if (!settings.autoLocalRefineEnabled) return@launch
            val refineSpec = LocalAsrModelCatalog.resolveLocalRefineSpec(context) ?: return@launch
            if (!AutoRefinePolicy.isHighTierEngine(refineSpec.id)) return@launch

            val today = com.daytalk.app.core.LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
            val candidates = runCatching {
                database.audioChunkDao().listByLogicalDate(today)
            }.getOrDefault(emptyList()).filter { ch ->
                ch.asrStatus == "DONE" &&
                    !ch.audioDeleted &&
                    ch.durationMs >= 2_000L &&
                    ch.playbackMs * 2L < ch.durationMs &&
                    !isChunkRefined(ch.id) &&
                    File(ch.filePath).exists()
            }.take(15)

            for (ch in candidates) {
                if (!isDeviceCharging()) break
                if (database.audioChunkDao().nextPendingForAsr(limit = 1).isNotEmpty()) break
                runCatching { refineChunkLocally(ch.id) }
                    .onSuccess {
                        _snapshot.update { it.copy(autoRefinedSessionCount = it.autoRefinedSessionCount + 1) }
                    }
                    .onFailure {
                        // 标记跳过，避免反复撞坏文件
                        markChunkRefined(ch.id)
                    }
                delay(800L)
            }
        }
    }

    private fun refinedTrackerFile(): File = File(context.noBackupFilesDir, "asr_refined_chunks.txt")

    private fun loadRefinedChunkIds(): MutableSet<Long> = synchronized(this) {
        val f = refinedTrackerFile()
        if (!f.exists()) return@synchronized LinkedHashSet()
        runCatching {
            f.readLines().mapNotNull { it.trim().toLongOrNull() }.toCollection(LinkedHashSet())
        }.getOrDefault(LinkedHashSet())
    }

    private fun isChunkRefined(chunkId: Long): Boolean = synchronized(refinedChunkIds) {
        chunkId in refinedChunkIds
    }

    private fun markChunkRefined(chunkId: Long) {
        synchronized(refinedChunkIds) {
            if (!refinedChunkIds.add(chunkId)) return
            while (refinedChunkIds.size > 500) {
                val it = refinedChunkIds.iterator()
                if (it.hasNext()) {
                    it.next()
                    it.remove()
                } else {
                    break
                }
            }
            val snapshotIds = refinedChunkIds.toList()
            runCatching {
                val f = refinedTrackerFile()
                f.parentFile?.mkdirs()
                f.writeText(snapshotIds.joinToString("\n"))
            }
        }
    }

    private fun scheduleDeferredBatch(delayMs: Long) {
        if (deferredBatchJob?.isActive == true) return
        deferredBatchJob = scope.launch {
            delay(delayMs)
            deferredBatchJob = null
            kick(forceImmediate = false)
        }
    }

    private fun scheduleIdleUnbind() {
        if (serviceConn == null) return
        idleUnbindJob?.cancel()
        idleUnbindJob = scope.launch {
            delay(IDLE_UNBIND_MS)
            if (inFlight.isEmpty() && vpInFlight.isEmpty() && diarizeInFlight.isEmpty() && !drainMutex.isLocked) {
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
                vpInFlight.values.forEach { it.cancel() }
                vpInFlight.clear()
                diarizeInFlight.values.forEach { it.cancel() }
                diarizeInFlight.clear()
            }

            override fun onBindingDied(name: ComponentName?) {
                onServiceDisconnected(name)
            }
        }
        serviceConn = conn
        val intent = Intent(context, LocalAsrService::class.java)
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
        private const val SCREEN_OFF_BATCH_INTERVAL_MS = 10L * 60L * 1000L
        private const val IDLE_UNBIND_MS = 60_000L
    }
}
