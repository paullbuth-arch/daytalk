package com.daytalk.app.asr

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.Os
import android.util.Log
import com.daytalk.app.core.AsrDailyProfile
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineFireRedAsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineFunAsrNanoModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserDpdfNetModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File
import java.util.Properties

/**
 * 纯 JVM 可测的离线 ASR 输出净化、防复读幻觉与重叠边界合并工具。
 */
object SenseVoiceTextCleaner {
    private val specialTagRegex = Regex("<\\|[^|>]+\\|>")
    private val asrTextPrefixRegex = Regex("^.*?<asr_text>\\s*", RegexOption.DOT_MATCHES_ALL)
    private val multiSpaceRegex = Regex("\\s{2,}")
    private val shortNoiseFillers = setOf(
        "yeah", "yes", "okay", "ok", "the", "oh", "uh", "um", "mm", "hmm", "ah", "a", "i",
        "嗯", "啊", "哦", "呃", "唉", "ooo",
    )

    fun clean(raw: String, spanDurationMs: Long = Long.MAX_VALUE): String {
        val withoutPrefix = asrTextPrefixRegex.replace(raw, "")
        val noTags = specialTagRegex.replace(withoutPrefix, " ")
        val normalized = StreamingTextFormatter.cleanBilingualText(multiSpaceRegex.replace(noTags, " "))
        val deduped = stripRepetitionLoop(normalized)
        if (deduped.isEmpty()) return ""
        val bare = deduped.filter { it.isLetterOrDigit() }
        if (bare.isEmpty()) return ""
        if (bare.length <= 1) return ""
        if (spanDurationMs < 1_500L && bare.lowercase() in shortNoiseFillers) {
            return ""
        }
        if (bare.lowercase().toSet().size == 1 && bare.length >= 2) {
            return ""
        }
        return deduped
    }

    fun stripRepetitionLoop(text: String): String {
        val s = text.trim()
        if (s.length < 8) return s
        val n = s.length
        for (start in 0..(n - 6)) {
            val maxU = minOf(24, (n - start) / 3)
            for (u in 2..maxU) {
                var repeats = 1
                var pos = start + u
                while (pos + u <= n && s.regionMatches(pos, s, start, u)) {
                    repeats++
                    pos += u
                }
                val isLoop = (u >= 3 && repeats >= 3) || (u == 2 && repeats >= 4)
                if (!isLoop) continue

                val unit = s.substring(start, start + u)
                if (unit.none { it.isLetterOrDigit() }) continue

                var tailPos = pos
                var unitIdx = 0
                while (tailPos < n && unitIdx < u && s[tailPos] == unit[unitIdx]) {
                    tailPos++
                    unitIdx++
                }
                val loopChars = tailPos - start
                if (loopChars * 100 >= n * 55) {
                    return ""
                }
                if (start == 0) {
                    val rest = s.substring(tailPos).trimStart(' ', '，', ',', '、', '；', ';', '。', '！', '!')
                    val bareRest = rest.count { it.isLetterOrDigit() }
                    return if (bareRest >= 2) rest else ""
                }
                val keepEnd = if (repeats >= 4) start else start + u
                return s.substring(0, keepEnd).trimEnd(' ', '，', ',', '、', '；', ';')
            }
        }
        return s
    }

    fun trimLeadingOverlap(prevText: String, nextText: String): String {
        val prev = prevText.trim()
        val next = nextText.trim()
        if (prev.isEmpty() || next.isEmpty()) return next
        val maxCheck = minOf(6, prev.length, next.length)
        for (len in maxCheck downTo 2) {
            val suffix = prev.substring(prev.length - len)
            if (next.startsWith(suffix)) {
                return next.substring(len).trimStart()
            }
        }
        return next
    }
}

data class TranscribedSegment(
    val startOffsetMs: Long,
    val endOffsetMs: Long,
    val text: String,
    val lang: String,
    val emotion: String,
)

data class FileTranscriptionResult(
    val segments: List<TranscribedSegment>,
    val audioDurationMs: Long,
    val elapsedMs: Long,
    val engineName: String = "",
    val npuActive: Boolean = false,
    val denoised: Boolean = false,
) {
    val rtf: Float
        get() = if (audioDurationMs > 0L) elapsedMs.toFloat() / audioDurationMs.toFloat() else 0f
}

/**
 * 自适应远场语音降噪器（优先 DPDFNet-4 11MB 去混响增强，未装时自动回退内置 GTCRN 535KB）：
 * - DPDFNet-4 采用 15 dB 温和衰减上限，抑制环境噪声同时尽量保留远场轻声辅音；
 * - 仅在音频 SNR < 18 dB 时由上层门控触发，安静室内零失真跳过。
 */
class GtcrnSpeechDenoiser(private val context: Context) {
    private var denoiser: OfflineSpeechDenoiser? = null
    private var loadedPath: String? = null
    var activeBackendName: String = ""
        private set

    fun isModelAvailable(): Boolean =
        LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.DPDFNET_DENOISER) ||
            LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.GTCRN_DENOISER)

    fun ensureLoaded(): Boolean {
        val useDpdf = LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.DPDFNET_DENOISER)
        val spec = if (useDpdf) LocalAsrModelCatalog.DPDFNET_DENOISER else LocalAsrModelCatalog.GTCRN_DENOISER
        if (!LocalAsrModelCatalog.isInstalled(context, spec)) return false
        val modelFile = LocalAsrModelCatalog.fileFor(context, spec.files.first().relativePath)
        if (denoiser != null && loadedPath == modelFile.absolutePath) return true
        release()
        val ok = runCatching {
            val modelCfg = if (useDpdf) {
                OfflineSpeechDenoiserModelConfig(
                    dpdfnet = OfflineSpeechDenoiserDpdfNetModelConfig(
                        model = modelFile.absolutePath,
                        attenuationLimitDb = 15.0f,
                    ),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                )
            } else {
                OfflineSpeechDenoiserModelConfig(
                    gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = modelFile.absolutePath),
                    numThreads = 2,
                    debug = false,
                    provider = "cpu",
                )
            }
            denoiser = OfflineSpeechDenoiser(assetManager = null, config = OfflineSpeechDenoiserConfig(model = modelCfg))
            loadedPath = modelFile.absolutePath
            activeBackendName = if (useDpdf) "DPDFNet-4" else "GTCRN"
            Log.i("DayTalkDenoiser", "Loaded speech denoiser: $activeBackendName")
            true
        }.onFailure { err ->
            Log.w("DayTalkDenoiser", "Denoiser init failed (${spec.id}): ${err.message}")
        }.getOrDefault(false)
        if (!ok && useDpdf && LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.GTCRN_DENOISER)) {
            // DPDFNet 若初始化失败，安全回退内置 GTCRN
            val gtcrnFile = LocalAsrModelCatalog.fileFor(
                context,
                LocalAsrModelCatalog.GTCRN_DENOISER.files.first().relativePath,
            )
            return runCatching {
                val cfg = OfflineSpeechDenoiserConfig(
                    model = OfflineSpeechDenoiserModelConfig(
                        gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = gtcrnFile.absolutePath),
                        numThreads = 2,
                        debug = false,
                        provider = "cpu",
                    ),
                )
                denoiser = OfflineSpeechDenoiser(assetManager = null, config = cfg)
                loadedPath = gtcrnFile.absolutePath
                activeBackendName = "GTCRN"
                true
            }.getOrDefault(false)
        }
        return ok
    }

    fun denoise16k(floats: FloatArray): FloatArray? {
        if (floats.isEmpty() || !ensureLoaded()) return null
        val engine = denoiser ?: return null
        return runCatching {
            val out = engine.run(floats, PauseChunker.SAMPLE_RATE)
            if (out.samples.isNotEmpty()) out.samples else null
        }.onFailure { err ->
            Log.w("DayTalkDenoiser", "Denoiser run failed ($activeBackendName): ${err.message}")
        }.getOrNull()
    }

    fun release() {
        runCatching { denoiser?.release() }
        denoiser = null
        loadedPath = null
        activeBackendName = ""
    }
}

/**
 * 持久化高通 QNN HTP NPU 可用性缓存（跨 `:local_asr` 进程重建保留）：
 * 若设备 SELinux 拦截 `/dev/fastrpc-cdsp` 或驱动不兼容，按系统指纹 + App 版本缓存失败状态，
 * 避免每重启一次推理进程都白撞一次 SELinux 并回退；系统 OTA 升级、App 更新或用户重开开关时自动重新探测。
 */
object QnnNpuProbeCache {
    private const val FILE_NAME = "qnn_npu_probe_cache.properties"

    fun cacheFile(context: Context): File = File(context.noBackupFilesDir, FILE_NAME)

    fun currentEnvKey(context: Context): String {
        val vc = runCatching {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        }.getOrDefault(0L)
        return "${Build.FINGERPRINT}|$vc"
    }

    fun isDisabled(context: Context): Boolean = isDisabledInFile(cacheFile(context), currentEnvKey(context))

    fun markDisabled(context: Context, reason: String) {
        markDisabledInFile(cacheFile(context), currentEnvKey(context), reason)
    }

    fun clear(context: Context) {
        runCatching { cacheFile(context).delete() }
    }

    internal fun isDisabledInFile(file: File, envKey: String): Boolean {
        if (!file.exists()) return false
        return runCatching {
            val props = Properties()
            file.inputStream().use { props.load(it) }
            props.getProperty("disabled") == "true" && props.getProperty("envKey") == envKey
        }.getOrDefault(false)
    }

    internal fun markDisabledInFile(file: File, envKey: String, reason: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val props = Properties().apply {
                setProperty("disabled", "true")
                setProperty("envKey", envKey)
                setProperty("reason", reason.take(160))
                setProperty("ts", System.currentTimeMillis().toString())
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.outputStream().use { props.store(it, "DayTalk QNN NPU probe cache") }
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
        }
    }
}

/**
 * 引擎 B：100% 离线整段高精度定稿引擎（运行在独立隔离进程 `:local_asr`）：
 * - 支持高通 Hexagon QNN HTP NPU（SenseVoice 30s）与 CPU 自由切换，NPU 异常自动持久化回退 CPU；
 * - 支持 Fun-ASR-Nano int8（粤语 & 7 大方言 + 原生热词）、Qwen3-ASR-0.6B/1.7B int8、SenseVoice-Small CPU；
 * - 可选前端串联 535 KB GTCRN 远场降噪器过滤背景噪声，若降噪后误吞弱人声自动用原声复核兜底。
 */
class SenseVoiceOfflineEngine(private val context: Context) {

    private var recognizer: OfflineRecognizer? = null
    private var loadedSpecId: String? = null
    private var loadedHotwordsCsv: String = ""
    private var loadedLanguageCode: String = "auto"
    private var loadedWithNpu: Boolean = false
    private var npuSessionDisabled: Boolean = QnnNpuProbeCache.isDisabled(context)
    private var gtcrnDenoiser: GtcrnSpeechDenoiser? = null

    fun isModelAvailable(
        dailyProfile: AsrDailyProfile = AsrDailyProfile.ECO_NPU,
        preferQnnNpu: Boolean = true,
    ): Boolean = LocalAsrModelCatalog.resolveDailyOfflineSpec(
        context = context,
        profile = dailyProfile,
        preferQnnNpu = preferQnnNpu,
        npuFallbackDisabled = npuSessionDisabled,
    ) != null

    fun activeEngineName(
        dailyProfile: AsrDailyProfile = AsrDailyProfile.ECO_NPU,
        preferQnnNpu: Boolean = true,
    ): String {
        val spec = LocalAsrModelCatalog.resolveDailyOfflineSpec(
            context = context,
            profile = dailyProfile,
            preferQnnNpu = preferQnnNpu,
            npuFallbackDisabled = npuSessionDisabled,
        )
        return displayLabelForSpec(spec?.id, "auto")
    }

    fun ensureLoaded(
        hotwordsCsv: String = "",
        languageCode: String = "auto",
        dailyProfile: AsrDailyProfile = AsrDailyProfile.ECO_NPU,
        preferQnnNpu: Boolean = true,
        forceRefineTier: Boolean = false,
    ): Boolean {
        val spec = if (forceRefineTier) {
            LocalAsrModelCatalog.resolveLocalRefineSpec(context)
        } else {
            LocalAsrModelCatalog.resolveDailyOfflineSpec(
                context = context,
                profile = dailyProfile,
                preferQnnNpu = preferQnnNpu,
                npuFallbackDisabled = npuSessionDisabled,
            )
        } ?: return false

        val loaded = loadSpec(spec, hotwordsCsv, languageCode)
        if (loaded) return true

        // 若高通 QNN NPU 初始化失败（例如系统 SELinux 拦截 /dev/fastrpc-cdsp 或硬件不支持），持久化禁用并无缝回退 CPU 引擎
        if (spec.id == LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id) {
            npuSessionDisabled = true
            QnnNpuProbeCache.markDisabled(context, "init_failed")
            val fallbackSpec = LocalAsrModelCatalog.resolveDailyOfflineSpec(
                context = context,
                profile = dailyProfile,
                preferQnnNpu = false,
                npuFallbackDisabled = true,
            ) ?: return false
            return loadSpec(fallbackSpec, hotwordsCsv, languageCode)
        }
        return false
    }

    private fun loadSpec(
        spec: LocalAsrModelSpec,
        hotwordsCsv: String,
        languageCode: String,
    ): Boolean {
        val safeLang = languageCode.trim().ifEmpty { "auto" }
        val supportsHotwords = spec.id == LocalAsrModelCatalog.QWEN3_ASR_0_6B.id ||
            spec.id == LocalAsrModelCatalog.QWEN3_ASR_1_7B.id ||
            spec.id == LocalAsrModelCatalog.FUNASR_NANO_INT8.id
        val normalizedHotwords = if (supportsHotwords) hotwordsCsv.trim() else ""

        if (recognizer != null &&
            loadedSpecId == spec.id &&
            loadedHotwordsCsv == normalizedHotwords &&
            loadedLanguageCode == safeLang
        ) {
            return true
        }
        releaseRecognizerOnly()

        val dir = LocalAsrModelCatalog.modelsDir(context)
        val modelDir = "${dir.absolutePath}/${spec.dirName}"

        return runCatching {
            val isQnn = spec.id == LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id
            val config = when (spec.id) {
                LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id -> {
                    val nativeLibDir = context.applicationInfo.nativeLibraryDir
                    val adspPath = "$nativeLibDir;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/system/lib/rfsa/adsp;/dsp"
                    runCatching { Os.setenv("ADSP_LIBRARY_PATH", adspPath, true) }
                    runCatching { OfflineRecognizer.prependAdspLibraryPath(nativeLibDir) }
                    val socTag = LocalAsrService.normalizedSocModel().replace(Regex("[^A-Za-z0-9_]"), "_")
                    val contextBin = "$modelDir/sensevoice_${socTag}.bin"
                    Log.i(TAG, "Initializing SenseVoice QNN HTP NPU: soc=$socTag contextBin=$contextBin nativeDir=$nativeLibDir")
                    OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            senseVoice = OfflineSenseVoiceModelConfig(
                                model = "$modelDir/libmodel.so",
                                language = safeLang,
                                useInverseTextNormalization = true,
                                qnnConfig = QnnConfig(
                                    backendLib = "$nativeLibDir/libQnnHtp.so",
                                    contextBinary = contextBin,
                                    systemLib = "$nativeLibDir/libQnnSystem.so",
                                    htpPerfMode = true,
                                ),
                            ),
                            tokens = "$modelDir/tokens.txt",
                            numThreads = 2,
                            debug = false,
                            provider = "qnn",
                        ),
                    )
                }

                LocalAsrModelCatalog.FUNASR_NANO_INT8.id -> {
                    val funAsrLang = when (safeLang) {
                        "zh" -> "中文"
                        "yue" -> "粤语"
                        "en" -> "英文"
                        else -> ""
                    }
                    OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            funasrNano = OfflineFunAsrNanoModelConfig(
                                encoderAdaptor = "$modelDir/encoder_adaptor.int8.onnx",
                                llm = "$modelDir/llm.int8.onnx",
                                embedding = "$modelDir/embedding.int8.onnx",
                                tokenizer = "$modelDir/Qwen3-0.6B",
                                maxNewTokens = 320,
                                temperature = 0.0f,
                                topP = 1.0f,
                                seed = 42,
                                language = funAsrLang,
                                itn = true,
                                hotwords = normalizedHotwords,
                            ),
                            tokens = "",
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                        ),
                    )
                }

                LocalAsrModelCatalog.FIRERED_ASR_L.id -> {
                    OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            fireRedAsr = OfflineFireRedAsrModelConfig(
                                encoder = "$modelDir/encoder.int8.onnx",
                                decoder = "$modelDir/decoder.int8.onnx",
                            ),
                            tokens = "$modelDir/tokens.txt",
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                        ),
                    )
                }

                LocalAsrModelCatalog.QWEN3_ASR_1_7B.id,
                LocalAsrModelCatalog.QWEN3_ASR_0_6B.id,
                -> {
                    val isLarge = spec.id == LocalAsrModelCatalog.QWEN3_ASR_1_7B.id
                    OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            qwen3Asr = OfflineQwen3AsrModelConfig(
                                convFrontend = "$modelDir/conv_frontend.onnx",
                                encoder = "$modelDir/encoder.int8.onnx",
                                decoder = "$modelDir/decoder.int8.onnx",
                                tokenizer = "$modelDir/tokenizer",
                                maxTotalLen = if (isLarge) 1024 else 768,
                                maxNewTokens = if (isLarge) 384 else 320,
                                temperature = 0.0f,
                                topP = 1.0f,
                                seed = 42,
                                hotwords = normalizedHotwords,
                            ),
                            tokens = "",
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                        ),
                    )
                }

                else -> {
                    OfflineRecognizerConfig(
                        featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 80),
                        modelConfig = OfflineModelConfig(
                            senseVoice = OfflineSenseVoiceModelConfig(
                                model = "$modelDir/model.int8.onnx",
                                language = safeLang,
                                useInverseTextNormalization = true,
                            ),
                            tokens = "$modelDir/tokens.txt",
                            numThreads = 4,
                            debug = false,
                            provider = "cpu",
                        ),
                    )
                }
            }
            recognizer = OfflineRecognizer(assetManager = null, config = config)
            loadedSpecId = spec.id
            loadedHotwordsCsv = normalizedHotwords
            loadedLanguageCode = safeLang
            loadedWithNpu = isQnn
            Log.i(TAG, "Loaded offline ASR engine: ${spec.id} (npu=$isQnn, lang=$safeLang)")
            true
        }.onFailure { err ->
            Log.w(TAG, "Failed to load offline ASR spec=${spec.id}: ${err.message}", err)
            releaseRecognizerOnly()
        }.getOrDefault(false)
    }

    fun transcribeAudioFile(
        file: File,
        hotwordsCsv: String = "",
        languageCode: String = "auto",
        dailyProfile: AsrDailyProfile = AsrDailyProfile.ECO_NPU,
        preferQnnNpu: Boolean = true,
        gtcrnDenoiseEnabled: Boolean = true,
        forceRefineTier: Boolean = false,
    ): FileTranscriptionResult {
        val t0 = SystemClock.elapsedRealtime()
        require(
            ensureLoaded(
                hotwordsCsv = hotwordsCsv,
                languageCode = languageCode,
                dailyProfile = dailyProfile,
                preferQnnNpu = preferQnnNpu,
                forceRefineTier = forceRefineTier,
            ),
        ) { "本地高精度转写模型尚未就绪" }

        val pcm16 = AudioFileDecoder.decodeToMono16k(file)
        val audioDurationMs = (pcm16.size * 1000L) / PauseChunker.SAMPLE_RATE
        val initialEngineName = displayLabelForSpec(loadedSpecId, loadedLanguageCode)
        if (pcm16.size < PauseChunker.SAMPLE_RATE / 4) {
            return FileTranscriptionResult(
                segments = emptyList(),
                audioDurationMs = audioDurationMs,
                elapsedMs = SystemClock.elapsedRealtime() - t0,
                engineName = initialEngineName,
                npuActive = loadedWithNpu,
                denoised = false,
            )
        }

        val denoiser = if (gtcrnDenoiseEnabled) {
            (gtcrnDenoiser ?: GtcrnSpeechDenoiser(context).also { gtcrnDenoiser = it })
                .takeIf { it.isModelAvailable() }
        } else {
            null
        }

        val spans = PauseChunker.split(pcm16)
        var usedDenoiser = false
        val preparedSpans = ArrayList<PreparedSpan>(spans.size)
        for (span in spans) {
            if (!PcmResampler.hasUsableSpeech(pcm16, span.startSample, span.sampleCount)) {
                continue
            }
            val snrDb = PcmResampler.estimateSpeechSnrDb(pcm16, span.startSample, span.sampleCount)
            val rawFloats = PcmResampler.normalizeSpeechForAsr(pcm16, span.startSample, span.sampleCount)
            val wantDenoise = denoiser != null && PcmResampler.shouldApplyDenoiser(snrDb)
            if (wantDenoise) {
                val cleaned = denoiser!!.denoise16k(rawFloats)
                if (cleaned != null && cleaned.isNotEmpty()) {
                    usedDenoiser = true
                    preparedSpans.add(PreparedSpan(span = span, primaryFloats = cleaned, rawFallbackFloats = rawFloats))
                } else {
                    preparedSpans.add(PreparedSpan(span = span, primaryFloats = rawFloats, rawFallbackFloats = null))
                }
            } else {
                preparedSpans.add(PreparedSpan(span = span, primaryFloats = rawFloats, rawFallbackFloats = null))
            }
        }

        return try {
            val segments = decodePreparedSpans(recognizer!!, preparedSpans)
            FileTranscriptionResult(
                segments = segments,
                audioDurationMs = audioDurationMs,
                elapsedMs = SystemClock.elapsedRealtime() - t0,
                engineName = displayLabelForSpec(loadedSpecId, loadedLanguageCode),
                npuActive = loadedWithNpu,
                denoised = usedDenoiser,
            )
        } catch (t: Throwable) {
            if (loadedWithNpu) {
                Log.w(TAG, "QNN NPU decode threw ${t.message}; retrying on CPU", t)
                npuSessionDisabled = true
                QnnNpuProbeCache.markDisabled(context, t.message ?: "decode_failed")
                require(
                    ensureLoaded(
                        hotwordsCsv = hotwordsCsv,
                        languageCode = languageCode,
                        dailyProfile = dailyProfile,
                        preferQnnNpu = false,
                        forceRefineTier = forceRefineTier,
                    ),
                ) { "NPU 回退 CPU 引擎失败" }
                val segments = decodePreparedSpans(recognizer!!, preparedSpans)
                FileTranscriptionResult(
                    segments = segments,
                    audioDurationMs = audioDurationMs,
                    elapsedMs = SystemClock.elapsedRealtime() - t0,
                    engineName = displayLabelForSpec(loadedSpecId, loadedLanguageCode),
                    npuActive = false,
                    denoised = usedDenoiser,
                )
            } else {
                throw t
            }
        }
    }

    private data class PreparedSpan(
        val span: PauseChunker.ChunkSpan,
        val primaryFloats: FloatArray,
        val rawFallbackFloats: FloatArray?,
    )

    private fun decodeSingleWaveform(
        rec: OfflineRecognizer,
        floats: FloatArray,
        spanDurationMs: Long,
    ): Triple<String, String, String> {
        val stream = rec.createStream()
        return try {
            stream.acceptWaveform(floats, PauseChunker.SAMPLE_RATE)
            rec.decode(stream)
            val res = rec.getResult(stream)
            Triple(
                SenseVoiceTextCleaner.clean(res.text, spanDurationMs),
                res.lang.orEmpty(),
                res.emotion.orEmpty(),
            )
        } finally {
            runCatching { stream.release() }
        }
    }

    private fun decodePreparedSpans(
        rec: OfflineRecognizer,
        preparedSpans: List<PreparedSpan>,
    ): List<TranscribedSegment> {
        val out = mutableListOf<TranscribedSegment>()
        var lastCleanText = ""

        for (item in preparedSpans) {
            val span = item.span
            val spanDurationMs = (span.sampleCount * 1000L) / PauseChunker.SAMPLE_RATE
            var (cleaned, lang, emotion) = decodeSingleWaveform(rec, item.primaryFloats, spanDurationMs)
            // 若降噪把远场轻声人声过度抹平（空输出或字数密度异常偏低），自动用未降噪归一化原声复核并择优
            val bareCount = cleaned.count { it.isLetterOrDigit() }
            val suspiciouslySparse = spanDurationMs >= 4_000L && bareCount < (spanDurationMs / 2_500L).toInt().coerceAtLeast(2)
            if ((cleaned.isEmpty() || suspiciouslySparse) && item.rawFallbackFloats != null) {
                val fallback = decodeSingleWaveform(rec, item.rawFallbackFloats, spanDurationMs)
                val fallbackBare = fallback.first.count { it.isLetterOrDigit() }
                if (fallbackBare > bareCount) {
                    cleaned = fallback.first
                    lang = fallback.second
                    emotion = fallback.third
                }
            }
            if (span.hasOverlapWithPrev && lastCleanText.isNotEmpty() && cleaned.isNotEmpty()) {
                cleaned = SenseVoiceTextCleaner.trimLeadingOverlap(lastCleanText, cleaned)
            }
            if (cleaned.isNotEmpty()) {
                val startOffMs = (span.startSample * 1000L) / PauseChunker.SAMPLE_RATE
                val endOffMs = (span.endSample * 1000L) / PauseChunker.SAMPLE_RATE
                out.add(
                    TranscribedSegment(
                        startOffsetMs = startOffMs,
                        endOffsetMs = endOffMs,
                        text = cleaned,
                        lang = lang,
                        emotion = emotion,
                    ),
                )
                lastCleanText = cleaned
            }
        }
        return out
    }

    private fun releaseRecognizerOnly() {
        runCatching { recognizer?.release() }
        recognizer = null
        loadedSpecId = null
        loadedHotwordsCsv = ""
        loadedLanguageCode = "auto"
        loadedWithNpu = false
    }

    fun release() {
        releaseRecognizerOnly()
        runCatching { gtcrnDenoiser?.release() }
        gtcrnDenoiser = null
    }

    companion object {
        private const val TAG = "DayTalkAsr"

        fun displayLabelForSpec(specId: String?, lang: String = "auto"): String = when (specId) {
            LocalAsrModelCatalog.SENSEVOICE_QNN_30S.id -> "SenseVoice-NPU($lang)"
            LocalAsrModelCatalog.FIRERED_ASR_L.id -> "FireRedASR-L"
            LocalAsrModelCatalog.FUNASR_NANO_INT8.id -> "Fun-ASR-Nano"
            LocalAsrModelCatalog.QWEN3_ASR_1_7B.id -> "Qwen3-ASR-1.7B"
            LocalAsrModelCatalog.QWEN3_ASR_0_6B.id -> "Qwen3-ASR-0.6B"
            LocalAsrModelCatalog.SENSEVOICE_CPU.id -> "SenseVoice-CPU($lang)"
            else -> "未安装"
        }
    }
}
