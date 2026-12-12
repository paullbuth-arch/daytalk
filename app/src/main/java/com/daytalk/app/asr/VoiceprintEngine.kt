package com.daytalk.app.asr

import android.content.Context
import android.util.Log
import com.daytalk.app.data.SpeakerEntity
import com.daytalk.app.data.VoiceprintSampleEntity
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 纯 JVM 可测的本机声纹向量匹配引擎（匹配 CAM++ 192 维 float32 向量）：
 * - 按 sourceId 优先隔离匹配（手机麦 / 蓝牙麦 / 外接麦），跨音源时自动抬高阈值防误认；
 * - 强制最佳相似度阈值 + 与次佳候选间隔（margin），宁可不认绝不把别人误标成「我」。
 */
object VoiceprintMatcher {

    const val SAME_SOURCE_THRESHOLD = 0.62f
    const val CROSS_SOURCE_THRESHOLD = 0.68f
    const val MIN_MARGIN = 0.06f

    data class MatchDecision(
        val speakerId: Long,
        val speakerName: String,
        val isOwner: Boolean,
        val score: Float,
        val crossSource: Boolean,
    )

    fun l2Normalize(vec: FloatArray): FloatArray {
        if (vec.isEmpty()) return vec
        var sumSq = 0.0
        for (v in vec) sumSq += v.toDouble() * v.toDouble()
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 1e-8f) return FloatArray(vec.size)
        return FloatArray(vec.size) { i -> vec[i] / norm }
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return -1f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            na += va * va
            nb += vb * vb
        }
        val denom = sqrt(na) * sqrt(nb)
        return if (denom <= 1e-10) 0f else (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    fun encodeEmbedding(vec: FloatArray): ByteArray {
        val norm = l2Normalize(vec)
        val buf = ByteBuffer.allocate(norm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in norm) buf.putFloat(v)
        return buf.array()
    }

    fun decodeEmbedding(blob: ByteArray): FloatArray {
        if (blob.size < 4 || blob.size % 4 != 0) return FloatArray(0)
        val buf = ByteBuffer.wrap(blob).order(ByteOrder.LITTLE_ENDIAN)
        val count = blob.size / 4
        return FloatArray(count) { buf.float }
    }

    fun averageNormalized(vectors: List<FloatArray>): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        val dim = vectors[0].size
        val acc = FloatArray(dim)
        var valid = 0
        for (v in vectors) {
            if (v.size != dim) continue
            val n = l2Normalize(v)
            for (i in 0 until dim) acc[i] += n[i]
            valid++
        }
        if (valid == 0) return FloatArray(0)
        return l2Normalize(acc)
    }

    fun match(
        queryEmbedding: FloatArray,
        trustedSamples: List<VoiceprintSampleEntity>,
        speakersById: Map<Long, SpeakerEntity>,
        sourceId: String,
    ): MatchDecision? {
        if (queryEmbedding.isEmpty() || trustedSamples.isEmpty()) return null
        val qNorm = l2Normalize(queryEmbedding)

        val sameSource = trustedSamples.filter { it.trustedManual && it.sourceId == sourceId }
        val sameMatch = scoreAgainstPool(qNorm, sameSource, speakersById, SAME_SOURCE_THRESHOLD, crossSource = false)
        if (sameMatch != null) return sameMatch

        val allTrusted = trustedSamples.filter { it.trustedManual }
        return scoreAgainstPool(qNorm, allTrusted, speakersById, CROSS_SOURCE_THRESHOLD, crossSource = true)
    }

    private fun scoreAgainstPool(
        qNorm: FloatArray,
        samples: List<VoiceprintSampleEntity>,
        speakersById: Map<Long, SpeakerEntity>,
        threshold: Float,
        crossSource: Boolean,
    ): MatchDecision? {
        if (samples.isEmpty()) return null
        val bySpeaker = samples.groupBy { it.speakerId }
        val scored = mutableListOf<Pair<SpeakerEntity, Float>>()

        for ((speakerId, spSamples) in bySpeaker) {
            val sp = speakersById[speakerId] ?: continue
            val vecs = spSamples.map { decodeEmbedding(it.embeddingBlob) }.filter { it.size == qNorm.size }
            if (vecs.isEmpty()) continue
            val centroid = averageNormalized(vecs)
            val centroidSim = cosineSimilarity(qNorm, centroid)
            val bestSampleSim = vecs.maxOf { cosineSimilarity(qNorm, it) }
            // 兼顾中心稳定性与多场景样本召回
            val combined = 0.65f * centroidSim + 0.35f * bestSampleSim
            scored.add(sp to combined)
        }

        if (scored.isEmpty()) return null
        scored.sortByDescending { it.second }
        val (bestSp, bestScore) = scored[0]
        if (bestScore < threshold) return null

        if (scored.size >= 2) {
            val secondScore = scored[1].second
            if (bestScore - secondScore < MIN_MARGIN) return null
        }

        return MatchDecision(
            speakerId = bestSp.id,
            speakerName = bestSp.name,
            isOwner = bestSp.isOwner,
            score = bestScore,
            crossSource = crossSource,
        )
    }
}

/**
 * 纯 JVM 可测的单人快速预检器：
 * - 若整段录音 < 4.5s，跳过 Pyannote 多人分离；
 * - 若按 3s 切窗提取的 CAM++ 声纹两两余弦相似度均 ≥ 0.55，说明极大概率是单人自语/单人汇报，跳过 Pyannote 省电提速。
 */
object SpeakerPrecheck {
    const val MIN_DURATION_FOR_DIARIZATION_MS = 4_500L
    const val SINGLE_SPEAKER_SIMILARITY_THRESHOLD = 0.55f

    fun shouldRunDiarization(
        audioDurationMs: Long,
        windowEmbeddings: List<FloatArray>,
    ): Boolean {
        if (audioDurationMs < MIN_DURATION_FOR_DIARIZATION_MS) return false
        if (windowEmbeddings.isEmpty()) return false
        if (windowEmbeddings.size < 2) return false
        for (i in 0 until windowEmbeddings.size) {
            for (j in i + 1 until windowEmbeddings.size) {
                val sim = VoiceprintMatcher.cosineSimilarity(windowEmbeddings[i], windowEmbeddings[j])
                if (sim < SINGLE_SPEAKER_SIMILARITY_THRESHOLD) {
                    return true
                }
            }
        }
        return false
    }
}

data class DiarizationTurn(
    val startMs: Long,
    val endMs: Long,
    val clusterId: Int,
)

data class ResolvedClusterSpeaker(
    val speakerId: Long?,
    val speakerName: String,
)

/**
 * 纯 JVM 可测的多人聚类轮次 → 时间轴句子对齐与命名工具：
 * - 优先把每个聚类簇的聚合声纹匹配到熟人声纹库（如「我」「张三」）；
 * - 若整段识别出 ≥2 个不同说话人，未注册的聚类自动命名为「对话人 A」「对话人 B」区分发言轮次。
 */
object DiarizationMatcher {
    private val anonLetters = listOf("A", "B", "C", "D", "E", "F", "G", "H")

    fun dominantClusterForWindow(
        turns: List<DiarizationTurn>,
        windowStartMs: Long,
        windowEndMs: Long,
    ): Int? {
        if (turns.isEmpty() || windowEndMs <= windowStartMs) return null
        val overlapByCluster = HashMap<Int, Long>()
        for (t in turns) {
            val ovStart = max(t.startMs, windowStartMs)
            val ovEnd = min(t.endMs, windowEndMs)
            val ov = ovEnd - ovStart
            if (ov > 0L) {
                overlapByCluster[t.clusterId] = (overlapByCluster[t.clusterId] ?: 0L) + ov
            }
        }
        return overlapByCluster.maxByOrNull { it.value }?.key
    }

    fun resolveClusterLabels(
        clusterEmbeddings: Map<Int, FloatArray>,
        trustedSamples: List<VoiceprintSampleEntity>,
        speakersById: Map<Long, SpeakerEntity>,
        sourceId: String,
    ): Map<Int, ResolvedClusterSpeaker> {
        if (clusterEmbeddings.isEmpty()) return emptyMap()
        val out = LinkedHashMap<Int, ResolvedClusterSpeaker>()
        val isMultiSpeaker = clusterEmbeddings.size >= 2
        var anonIndex = 0
        for (clusterId in clusterEmbeddings.keys.sorted()) {
            val emb = clusterEmbeddings[clusterId] ?: continue
            val decision = VoiceprintMatcher.match(emb, trustedSamples, speakersById, sourceId)
            if (decision != null) {
                out[clusterId] = ResolvedClusterSpeaker(
                    speakerId = decision.speakerId,
                    speakerName = decision.speakerName,
                )
            } else if (isMultiSpeaker) {
                val tag = anonLetters.getOrElse(anonIndex) { "${anonIndex + 1}" }
                anonIndex++
                out[clusterId] = ResolvedClusterSpeaker(
                    speakerId = null,
                    speakerName = "对话人 $tag",
                )
            }
        }
        return out
    }
}

data class DiarizationFileResult(
    val multiSpeaker: Boolean,
    val turns: List<DiarizationTurn>,
    val clusterEmbeddings: Map<Int, ByteArray>,
)

/**
 * 本机 CAM++ 声纹特征提取器（运行于独立进程 `:local_asr`，零主进程常驻内存开销）：
 * 复用已打包的 sherpa-onnx `SpeakerEmbeddingExtractor`。
 */
class CamPlusVoiceprintExtractor(private val context: Context) {
    private var extractor: SpeakerEmbeddingExtractor? = null
    private var loadedPath: String? = null

    fun isModelAvailable(): Boolean =
        LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT)

    fun ensureLoaded(): Boolean {
        val spec = LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT
        if (!LocalAsrModelCatalog.isInstalled(context, spec)) return false
        val modelFile = LocalAsrModelCatalog.fileFor(context, spec.files.first().relativePath)
        if (extractor != null && loadedPath == modelFile.absolutePath) return true
        release()
        return runCatching {
            val cfg = SpeakerEmbeddingExtractorConfig(
                model = modelFile.absolutePath,
                numThreads = 2,
                debug = false,
                provider = "cpu",
            )
            extractor = SpeakerEmbeddingExtractor(assetManager = null, config = cfg)
            loadedPath = modelFile.absolutePath
            true
        }.getOrDefault(false)
    }

    /**
     * 从音频文件指定时间窗（或整段）提取归一化后的 192 维 float32 声纹向量。
     */
    fun extractFromAudioFile(
        file: File,
        startOffsetMs: Long = 0L,
        endOffsetMs: Long = Long.MAX_VALUE,
    ): FloatArray? {
        if (!file.exists() || !ensureLoaded()) return null
        val pcm = runCatching { AudioFileDecoder.decodeToMono16k(file) }.getOrNull() ?: return null
        if (pcm.isEmpty()) return null

        val startSample = ((startOffsetMs.coerceAtLeast(0L) * 16_000L) / 1000L).toInt().coerceIn(0, pcm.lastIndex)
        val rawEnd = if (endOffsetMs == Long.MAX_VALUE) {
            pcm.size
        } else {
            ((endOffsetMs * 16_000L) / 1000L).toInt().coerceIn(startSample, pcm.size)
        }
        val sliceLen = (rawEnd - startSample).coerceAtMost(15 * 16_000) // 最长取 15 秒足够稳定
        if (sliceLen < 12_000) return null // 至少 0.75 秒有效语音

        if (!PcmResampler.hasUsableSpeech(pcm, startSample, sliceLen)) return null
        val floats = PcmResampler.normalizeSpeechForAsr(pcm, startSample, sliceLen)
        return extractFromFloats(floats)
    }

    fun extractFromFloats(floats: FloatArray): FloatArray? {
        if (floats.size < 12_000 || !ensureLoaded()) return null
        val ext = extractor ?: return null
        val stream = ext.createStream()
        return try {
            stream.acceptWaveform(floats, 16_000)
            stream.inputFinished()
            if (!ext.isReady(stream)) return null
            val raw = ext.compute(stream)
            if (raw.isEmpty()) null else VoiceprintMatcher.l2Normalize(raw)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { stream.release() }
        }
    }

    fun release() {
        runCatching { extractor?.release() }
        extractor = null
        loadedPath = null
    }
}

/**
 * Pyannote Segmentation 3.0 + CAM++ 多人说话人分离器（运行在 `:local_asr` 隔离进程）：
 * - 先经 SpeakerPrecheck 做 3s 窗快速单人预检，单人语音直接跳过，几乎零额外开销；
 * - 检测到多人对话时运行 Pyannote 3.0 切分轮次，并为每个聚类簇聚合提取一条 CAM++ 声纹。
 */
class PyannoteSpeakerDiarizer(
    private val context: Context,
    private val camPlus: CamPlusVoiceprintExtractor,
) {
    private var diarizer: OfflineSpeakerDiarization? = null
    private var loadedSegPath: String? = null

    fun isModelAvailable(): Boolean =
        LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.PYANNOTE_SEG_3_0) &&
            camPlus.isModelAvailable()

    fun ensureLoaded(): Boolean {
        if (!isModelAvailable()) return false
        val segFile = LocalAsrModelCatalog.fileFor(context, LocalAsrModelCatalog.PYANNOTE_SEG_3_0.files.first().relativePath)
        val embFile = LocalAsrModelCatalog.fileFor(context, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT.files.first().relativePath)
        if (diarizer != null && loadedSegPath == segFile.absolutePath) return true
        release()
        return runCatching {
            val cfg = OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = segFile.absolutePath),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
                embedding = SpeakerEmbeddingExtractorConfig(
                    model = embFile.absolutePath,
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                ),
                clustering = FastClusteringConfig(
                    numClusters = -1,
                    threshold = 0.55f,
                ),
                minDurationOn = 0.3f,
                minDurationOff = 0.5f,
            )
            diarizer = OfflineSpeakerDiarization(assetManager = null, config = cfg)
            loadedSegPath = segFile.absolutePath
            true
        }.onFailure { err ->
            Log.w("DayTalkDiarize", "Pyannote init failed: ${err.message}")
        }.getOrDefault(false)
    }

    fun diarizeAudioFile(file: File): DiarizationFileResult? {
        if (!file.exists() || !isModelAvailable()) return null
        val pcm = runCatching { AudioFileDecoder.decodeToMono16k(file) }.getOrNull() ?: return null
        val durationMs = (pcm.size * 1000L) / PauseChunker.SAMPLE_RATE
        if (durationMs < SpeakerPrecheck.MIN_DURATION_FOR_DIARIZATION_MS) {
            return DiarizationFileResult(multiSpeaker = false, turns = emptyList(), clusterEmbeddings = emptyMap())
        }

        // 1) 快速 3s 窗单人预检（最多采样 6 个有效语音窗）
        val windowSamples = 3 * PauseChunker.SAMPLE_RATE
        val stepSamples = max(windowSamples, pcm.size / 6)
        val precheckVecs = ArrayList<FloatArray>(6)
        var pos = 0
        while (pos + windowSamples <= pcm.size && precheckVecs.size < 6) {
            if (PcmResampler.hasUsableSpeech(pcm, pos, windowSamples)) {
                val f = PcmResampler.normalizeSpeechForAsr(pcm, pos, windowSamples)
                camPlus.extractFromFloats(f)?.let { precheckVecs.add(it) }
            }
            pos += stepSamples
        }

        if (!SpeakerPrecheck.shouldRunDiarization(durationMs, precheckVecs)) {
            return DiarizationFileResult(multiSpeaker = false, turns = emptyList(), clusterEmbeddings = emptyMap())
        }

        // 2) 运行 Pyannote 3.0 + CAM++ 多人聚类分离
        if (!ensureLoaded()) return null
        val fullFloats = PcmResampler.normalizeSpeechForAsr(pcm, 0, pcm.size)
        val rawSegments = runCatching { diarizer?.process(fullFloats) }.onFailure { err ->
            Log.w("DayTalkDiarize", "Pyannote process failed: ${err.message}")
        }.getOrNull() ?: return null

        if (rawSegments.isEmpty()) {
            return DiarizationFileResult(multiSpeaker = false, turns = emptyList(), clusterEmbeddings = emptyMap())
        }

        val turns = rawSegments.map { seg ->
            DiarizationTurn(
                startMs = (seg.start * 1000f).toLong().coerceAtLeast(0L),
                endMs = (seg.end * 1000f).toLong().coerceAtLeast(0L),
                clusterId = seg.speaker,
            )
        }.filter { it.endMs > it.startMs }

        val distinctClusters = turns.map { it.clusterId }.distinct()
        if (distinctClusters.isEmpty()) {
            return DiarizationFileResult(multiSpeaker = false, turns = emptyList(), clusterEmbeddings = emptyMap())
        }

        // 3) 为每个聚类簇聚合最多 12 秒音频并提取代表性 CAM++ 声纹向量
        val maxClusterSamples = 12 * PauseChunker.SAMPLE_RATE
        val clusterEmbeddings = LinkedHashMap<Int, ByteArray>()
        for (cid in distinctClusters) {
            val cidTurns = turns.filter { it.clusterId == cid }
            val pieces = ArrayList<FloatArray>(cidTurns.size)
            var totalLen = 0
            for (t in cidTurns) {
                if (totalLen >= maxClusterSamples) break
                val sIdx = ((t.startMs * PauseChunker.SAMPLE_RATE) / 1000L).toInt().coerceIn(0, fullFloats.size)
                val eIdx = ((t.endMs * PauseChunker.SAMPLE_RATE) / 1000L).toInt().coerceIn(sIdx, fullFloats.size)
                val take = min(eIdx - sIdx, maxClusterSamples - totalLen)
                if (take > 0) {
                    pieces.add(fullFloats.copyOfRange(sIdx, sIdx + take))
                    totalLen += take
                }
            }
            if (totalLen >= 12_000) {
                val merged = FloatArray(totalLen)
                var offset = 0
                for (p in pieces) {
                    System.arraycopy(p, 0, merged, offset, p.size)
                    offset += p.size
                }
                camPlus.extractFromFloats(merged)?.let { vec ->
                    clusterEmbeddings[cid] = VoiceprintMatcher.encodeEmbedding(vec)
                }
            }
        }

        return DiarizationFileResult(
            multiSpeaker = distinctClusters.size >= 2,
            turns = turns,
            clusterEmbeddings = clusterEmbeddings,
        )
    }

    fun release() {
        runCatching { diarizer?.release() }
        diarizer = null
        loadedSegPath = null
    }
}
