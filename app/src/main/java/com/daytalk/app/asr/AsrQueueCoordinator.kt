package com.daytalk.app.asr

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.icu.text.Transliterator
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import com.daytalk.app.data.AudioChunkEntity
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.data.TranscriptLineEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import java.io.File
import java.util.concurrent.ConcurrentHashMap

data class AsrQueueSnapshot(
    val senseVoiceReady: Boolean = false,
    val streamingReady: Boolean = false,
    val activeEngineName: String = "",
    val pendingCount: Int = 0,
    val processingChunkId: Long? = null,
    val completedSessionCount: Int = 0,
    val lastRtf: Float = 0f,
    val lastError: String? = null,
)

/**
 * 引擎 B 后台高精度离线转写协调器（运行在主进程，IPC 驱动独立隔离进程 `:local_asr`）：
 * - 监听 audio_chunks 中的 PENDING 队列；
 * - 串行投递给 `:local_asr`（SenseVoice-Small int8）解码转写；
 * - 收到结果后使用个人热词词典（0.4ms HomophoneCorrector + Android ICU Han-Latin 拼音）纠错并写入 transcript_lines
 *   （自动触发 SQLite Bigram FTS4 索引，立即可搜）；
 * - 队列排空后主动解绑 `:local_asr`，由独立进程 360 秒后自毁归还 100% 原生堆。
 */
class AsrQueueCoordinator(
    private val context: Context,
    private val database: DayTalkDatabase,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val drainMutex = Mutex()
    private val failureCounts = ConcurrentHashMap<Long, Int>()

    private val _snapshot = MutableStateFlow(AsrQueueSnapshot())
    val snapshot: StateFlow<AsrQueueSnapshot> = _snapshot.asStateFlow()

    private val homophoneCorrector: HomophoneCorrector by lazy {
        val transliterator = runCatching { Transliterator.getInstance("Han-Latin") }.getOrNull()
        HomophoneCorrector(
            pinyinLookup = { ch ->
                val raw = runCatching { transliterator?.transliterate(ch.toString()) }.getOrNull().orEmpty()
                val normalized = HomophoneCorrector.normalizePinyin(raw)
                if (normalized.isNotEmpty()) setOf(normalized) else emptySet()
            },
        )
    }

    private val replyThread = HandlerThread("daytalk-asr-ipc-reply").apply { start() }
    private val inFlight = ConcurrentHashMap<Long, CompletableDeferred<Bundle>>()
    private val replyMessenger = Messenger(
        Handler(replyThread.looper) { msg ->
            if (msg.what == LocalAsrService.MSG_TRANSCRIBE_RESULT) {
                val id = msg.data.getLong("chunkId", -1L)
                inFlight.remove(id)?.complete(Bundle(msg.data))
                true
            } else {
                false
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

        scope.launch {
            database.audioChunkDao().resetStaleRunningToPending()
            kick()
        }

        // 实时同步待转写计数，并在有新 PENDING 块入库时自动拉起离线转写
        scope.launch {
            database.audioChunkDao().observePendingCount().collect { count ->
                _snapshot.update { it.copy(pendingCount = count) }
                if (count > 0) {
                    kick()
                }
            }
        }
    }

    fun refreshModelFlags() {
        val offlineSpec = LocalAsrModelCatalog.resolveOfflineSpec(context)
        val streamingSpec = LocalAsrModelCatalog.resolveStreamingSpec(context)
        _snapshot.update {
            it.copy(
                senseVoiceReady = offlineSpec != null,
                streamingReady = streamingSpec != null,
                activeEngineName = when (offlineSpec?.id) {
                    LocalAsrModelCatalog.QWEN3_ASR_0_6B.id -> "Qwen3-ASR"
                    LocalAsrModelCatalog.SENSEVOICE_CPU.id -> "SenseVoice"
                    else -> ""
                },
            )
        }
    }

    fun kick() {
        scope.launch {
            drainPendingQueue()
        }
    }

    private suspend fun drainPendingQueue() {
        if (!drainMutex.tryLock()) return
        try {
            refreshModelFlags()
            if (LocalAsrModelCatalog.resolveOfflineSpec(context) == null) {
                return
            }

            while (true) {
                val batch = database.audioChunkDao().nextPendingForAsr(limit = 6)
                if (batch.isEmpty()) break

                val remote = ensureBoundService()
                if (remote == null) {
                    _snapshot.update { it.copy(lastError = "无法连接 :local_asr 转写服务") }
                    break
                }

                for (chunk in batch) {
                    processOneChunk(remote, chunk)
                }
            }
        } finally {
            _snapshot.update { it.copy(processingChunkId = null) }
            unbindServiceQuietly()
            drainMutex.unlock()
        }
    }

    private suspend fun processOneChunk(remote: Messenger, chunk: AudioChunkEntity) {
        val file = File(chunk.filePath)
        if (!file.exists() || file.length() == 0L) {
            database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
            return
        }

        _snapshot.update { it.copy(processingChunkId = chunk.id, lastError = null) }
        database.audioChunkDao().updateAsrStatus(chunk.id, "RUNNING")

        val deferred = CompletableDeferred<Bundle>()
        inFlight[chunk.id] = deferred

        val hotwordsCsv = runCatching {
            database.memoryDao().observeHotwords().first()
                .map { it.word.trim() }
                .filter { it.length >= 2 }
                .take(30)
                .joinToString(",")
        }.getOrDefault("")

        val msg = Message.obtain(null, LocalAsrService.MSG_TRANSCRIBE_CHUNK).apply {
            replyTo = replyMessenger
            data = Bundle().apply {
                putLong("chunkId", chunk.id)
                putString("filePath", chunk.filePath)
                putString("hotwordsCsv", hotwordsCsv)
            }
        }

        val sent = runCatching { remote.send(msg); true }.getOrDefault(false)
        if (!sent) {
            inFlight.remove(chunk.id)
            database.audioChunkDao().updateAsrStatus(chunk.id, "PENDING")
            unbindServiceQuietly()
            delay(500L)
            return
        }

        val reply = withTimeoutOrNull(180_000L) { deferred.await() }
        inFlight.remove(chunk.id)

        if (reply == null) {
            val fails = (failureCounts[chunk.id] ?: 0) + 1
            failureCounts[chunk.id] = fails
            database.audioChunkDao().updateAsrStatus(chunk.id, if (fails >= 3) "FAILED" else "PENDING")
            _snapshot.update { it.copy(lastError = "段 #${chunk.id} 本地转写超时") }
            return
        }

        val ok = reply.getBoolean("ok", false)
        if (!ok) {
            val err = reply.getString("error") ?: "UNKNOWN"
            if (err == "MODEL_NOT_INSTALLED") {
                database.audioChunkDao().updateAsrStatus(chunk.id, "PENDING")
                refreshModelFlags()
                return
            }
            if (err == "FILE_MISSING") {
                database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
                return
            }
            val fails = (failureCounts[chunk.id] ?: 0) + 1
            failureCounts[chunk.id] = fails
            database.audioChunkDao().updateAsrStatus(chunk.id, if (fails >= 3) "FAILED" else "PENDING")
            _snapshot.update { it.copy(lastError = "段 #${chunk.id}: $err") }
            return
        }

        val segmentsJson = reply.getString("segmentsJson").orEmpty()
        val rtf = reply.getFloat("rtf", 0f)
        val lines = parseAndCorrectLines(chunk, segmentsJson)

        if (lines.isNotEmpty()) {
            database.transcriptDao().insertAll(lines)
            database.audioChunkDao().updateAsrStatus(chunk.id, "DONE")
        } else {
            database.audioChunkDao().updateAsrStatus(chunk.id, "EMPTY")
        }

        failureCounts.remove(chunk.id)
        _snapshot.update {
            it.copy(
                completedSessionCount = it.completedSessionCount + 1,
                lastRtf = rtf,
                lastError = null,
            )
        }
    }

    private suspend fun parseAndCorrectLines(
        chunk: AudioChunkEntity,
        segmentsJson: String,
    ): List<TranscriptLineEntity> {
        if (segmentsJson.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(segmentsJson) }.getOrNull() ?: return emptyList()
        if (arr.length() == 0) return emptyList()

        val hotwords = runCatching {
            database.memoryDao().observeHotwords().first().map { it.word }
        }.getOrDefault(emptyList())

        val isPlaybackHeavy = chunk.durationMs > 0L && chunk.playbackMs * 2L >= chunk.durationMs
        val out = ArrayList<TranscriptLineEntity>(arr.length())

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawText = obj.optString("text").trim()
            if (rawText.isEmpty()) continue
            val startOff = obj.optLong("startOffsetMs", 0L).coerceAtLeast(0L)
            val endOff = obj.optLong("endOffsetMs", chunk.durationMs).coerceAtLeast(startOff)

            val corrected = homophoneCorrector.correct(rawText, hotwords)
            out.add(
                TranscriptLineEntity(
                    chunkId = chunk.id,
                    logicalDate = chunk.logicalDate,
                    startAtMs = chunk.startAtMs + startOff,
                    endAtMs = (chunk.startAtMs + endOff).coerceAtMost(chunk.endAtMs.coerceAtLeast(chunk.startAtMs + startOff)),
                    text = corrected.correctedText,
                    originalText = if (corrected.replacementCount > 0) corrected.originalText else null,
                    isPlayback = isPlaybackHeavy,
                    speakerName = if (isPlaybackHeavy) "本机外放" else "我 / 现场",
                ),
            )
        }
        return out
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
        val intent = Intent(context, LocalAsrService::class.java)
        val bound = runCatching {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
        }.getOrDefault(false)
        if (!bound) {
            serviceConn = null
            return null
        }
        return withTimeoutOrNull(8_000L) { connected.await() }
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
