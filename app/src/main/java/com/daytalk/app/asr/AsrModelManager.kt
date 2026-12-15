package com.daytalk.app.asr

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.daytalk.app.core.LocalModelTier
import com.daytalk.app.llm.LocalLlmModelRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

enum class ModelInstallStatus {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED,
    ERROR,
}

data class ModelDownloadState(
    val status: ModelInstallStatus = ModelInstallStatus.NOT_INSTALLED,
    val progress: Float = 0f,
    val detail: String = "",
)

/**
 * 100% 本地模型舱统一管理器（ASR 引擎 + CAM++ 声纹 + Qwen3 GGUF 大脑）：
 * - 支持 HTTP Range `.part` 断点续传下载与镜像源自动回退；
 * - 支持随时取消下载与一键删除模型释放存储；
 * - 支持 Android SAF 本地文件导入（告别必须连电脑 adb push！）。
 */
class AsrModelManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

    init {
        refreshAll()
        scope.launch {
            LocalAsrModelCatalog.ensureAllBundledExtracted(context)
            refreshAll()
        }
    }

    fun refreshAll() {
        val next = LinkedHashMap<String, ModelDownloadState>()
        val cur = _states.value
        for (spec in LocalAsrModelCatalog.allSpecs()) {
            val prev = cur[spec.id]
            if (prev?.status == ModelInstallStatus.DOWNLOADING) {
                next[spec.id] = prev
            } else if (LocalAsrModelCatalog.isInstalled(context, spec)) {
                next[spec.id] = ModelDownloadState(
                    status = ModelInstallStatus.INSTALLED,
                    progress = 1f,
                    detail = if (spec.bundled) "已内置 · 100% 离线免下载" else "已就绪 · 100% 离线",
                )
            } else {
                next[spec.id] = ModelDownloadState(
                    status = ModelInstallStatus.NOT_INSTALLED,
                    progress = 0f,
                    detail = if (spec.downloadable) "可一键下载 · ${spec.approxSizeLabel}" else "实验性 · 需手动导入 · ${spec.approxSizeLabel}",
                )
            }
        }
        for (tier in LocalModelTier.entries) {
            val id = llmStateId(tier)
            val prev = cur[id]
            if (prev?.status == ModelInstallStatus.DOWNLOADING) {
                next[id] = prev
            } else if (LocalLlmModelRegistry.isTierInstalled(context, tier)) {
                next[id] = ModelDownloadState(ModelInstallStatus.INSTALLED, 1f, "已就绪 · 100% 离线")
            } else {
                next[id] = ModelDownloadState(ModelInstallStatus.NOT_INSTALLED, 0f, "支持在线下载或导入 .gguf")
            }
        }
        _states.value = next
    }

    fun cancelDownload(modelId: String) {
        activeJobs.remove(modelId)?.cancel()
        updateState(modelId, ModelDownloadState(ModelInstallStatus.NOT_INSTALLED, 0f, "已暂停（保留断点）"))
    }

    fun deleteAsrModel(spec: LocalAsrModelSpec, onDone: () -> Unit = {}) {
        cancelDownload(spec.id)
        scope.launch {
            val dir = File(LocalAsrModelCatalog.modelsDir(context), spec.dirName)
            runCatching { dir.deleteRecursively() }
            refreshAll()
            onDone()
        }
    }

    fun deleteLlmModel(tier: LocalModelTier, onDone: () -> Unit = {}) {
        val id = llmStateId(tier)
        cancelDownload(id)
        scope.launch {
            val f = LocalLlmModelRegistry.fileForTier(context, tier)
            runCatching {
                f.delete()
                File(f.parentFile, "${f.name}.part").delete()
            }
            refreshAll()
            onDone()
        }
    }

    /**
     * 一键下载推荐基础语音包（SenseVoice 离线语音引擎 229 MB + CAM++ 声纹 28 MB），
     * 配合内置的 Silero VAD + GTCRN 降噪 + Pyannote 3.0 多人分离，装完立即可用。
     */
    fun downloadStarterPack(onEachInstalled: () -> Unit = {}) {
        for (spec in LocalAsrModelCatalog.recommendedSpecs()) {
            if (!LocalAsrModelCatalog.isInstalled(context, spec) &&
                _states.value[spec.id]?.status != ModelInstallStatus.DOWNLOADING
            ) {
                downloadModel(spec, onInstalled = onEachInstalled)
            }
        }
    }

    fun downloadModel(spec: LocalAsrModelSpec, onInstalled: () -> Unit = {}) {
        if (!spec.downloadable || spec.files.isEmpty()) return
        if (_states.value[spec.id]?.status == ModelInstallStatus.DOWNLOADING) return

        val job = scope.launch {
            updateState(spec.id, ModelDownloadState(ModelInstallStatus.DOWNLOADING, 0.01f, "准备下载 ${spec.displayName}…"))
            try {
                val totalFiles = spec.files.size
                spec.files.forEachIndexed { idx, entry ->
                    coroutineContext.ensureActive()
                    val dest = LocalAsrModelCatalog.fileFor(context, entry.relativePath)
                    dest.parentFile?.mkdirs()
                    if (dest.exists() && dest.length() >= entry.minBytes) {
                        val frac = (idx + 1).toFloat() / totalFiles
                        updateState(spec.id, ModelDownloadState(ModelInstallStatus.DOWNLOADING, frac, "校验已有文件 (${idx + 1}/$totalFiles)"))
                        return@forEachIndexed
                    }

                    val urls = entry.candidateUrls()
                    var downloaded = false
                    var lastErr: String? = null
                    urls.forEachIndexed { mirrorIdx, url ->
                        if (downloaded) return@forEachIndexed
                        coroutineContext.ensureActive()
                        try {
                            downloadSingleFileResumable(
                                url = url,
                                dest = dest,
                                minBytes = entry.minBytes,
                                allowResume = mirrorIdx == 0,
                            ) { fileFrac, mbRead ->
                                val overall = ((idx + fileFrac) / totalFiles).coerceIn(0.01f, 0.99f)
                                val pct = (overall * 100).toInt()
                                updateState(
                                    spec.id,
                                    ModelDownloadState(
                                        status = ModelInstallStatus.DOWNLOADING,
                                        progress = overall,
                                        detail = "下载中 $pct% · ${"%.1f".format(mbRead)} MB (${idx + 1}/$totalFiles)",
                                    ),
                                )
                            }
                            downloaded = true
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            lastErr = t.message ?: t.javaClass.simpleName
                        }
                    }
                    if (!downloaded) {
                        throw IllegalStateException("文件下载失败: ${dest.name} (${lastErr ?: "网络异常"})")
                    }
                }

                if (LocalAsrModelCatalog.isInstalled(context, spec)) {
                    updateState(spec.id, ModelDownloadState(ModelInstallStatus.INSTALLED, 1f, "已就绪 · 100% 离线"))
                    onInstalled()
                } else {
                    updateState(spec.id, ModelDownloadState(ModelInstallStatus.ERROR, 0f, "校验未通过，请重试"))
                }
            } catch (_: CancellationException) {
                updateState(spec.id, ModelDownloadState(ModelInstallStatus.NOT_INSTALLED, 0f, "已暂停（保留断点）"))
            } catch (t: Throwable) {
                updateState(
                    spec.id,
                    ModelDownloadState(
                        status = ModelInstallStatus.ERROR,
                        progress = 0f,
                        detail = t.message ?: "下载失败，请检查网络",
                    ),
                )
            } finally {
                activeJobs.remove(spec.id)
            }
        }
        activeJobs[spec.id] = job
    }

    fun downloadLlmModel(tier: LocalModelTier, onInstalled: () -> Unit = {}) {
        val id = llmStateId(tier)
        if (_states.value[id]?.status == ModelInstallStatus.DOWNLOADING) return
        val dest = LocalLlmModelRegistry.fileForTier(context, tier)
        val urls = when (tier) {
            LocalModelTier.ULTRA_9B -> listOf(LocalLlmModelRegistry.URL_QWEN35_9B_MIRROR, LocalLlmModelRegistry.URL_QWEN35_9B_HF)
            LocalModelTier.FLAGSHIP_4B -> listOf(LocalLlmModelRegistry.URL_QWEN3_4B_MIRROR, LocalLlmModelRegistry.URL_QWEN3_4B_HF)
            LocalModelTier.LITE_1_7B -> listOf(LocalLlmModelRegistry.URL_QWEN3_1_7B_MIRROR, LocalLlmModelRegistry.URL_QWEN3_1_7B_HF)
        }

        val job = scope.launch {
            updateState(id, ModelDownloadState(ModelInstallStatus.DOWNLOADING, 0.01f, "准备下载 ${tier.llmName}…"))
            try {
                dest.parentFile?.mkdirs()
                var ok = false
                var lastErr: String? = null
                for (url in urls) {
                    coroutineContext.ensureActive()
                    try {
                        downloadSingleFileResumable(url, dest, 100L * 1024L * 1024L) { frac, mbRead ->
                            val pct = (frac * 100).toInt()
                            updateState(
                                id,
                                ModelDownloadState(
                                    status = ModelInstallStatus.DOWNLOADING,
                                    progress = frac.coerceIn(0.01f, 0.99f),
                                    detail = "断点续传中 $pct% · ${"%.0f".format(mbRead)} MB",
                                ),
                            )
                        }
                        ok = true
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        lastErr = t.message ?: t.javaClass.simpleName
                    }
                }
                if (ok && LocalLlmModelRegistry.isTierInstalled(context, tier)) {
                    updateState(id, ModelDownloadState(ModelInstallStatus.INSTALLED, 1f, "已就绪 · 100% 离线"))
                    onInstalled()
                } else {
                    throw IllegalStateException(lastErr ?: "下载未完成")
                }
            } catch (_: CancellationException) {
                updateState(id, ModelDownloadState(ModelInstallStatus.NOT_INSTALLED, 0f, "已暂停（保留断点）"))
            } catch (t: Throwable) {
                updateState(id, ModelDownloadState(ModelInstallStatus.ERROR, 0f, t.message ?: "下载失败"))
            } finally {
                activeJobs.remove(id)
            }
        }
        activeJobs[id] = job
    }

    /**
     * 通过系统 SAF 文件选择器本地导入 GGUF 大模型（告别 adb push）。
     */
    suspend fun importLlmModelFromUri(tier: LocalModelTier, uri: Uri): String = withContext(Dispatchers.IO) {
        val id = llmStateId(tier)
        updateState(id, ModelDownloadState(ModelInstallStatus.DOWNLOADING, 0.25f, "正在导入本地 GGUF…"))
        try {
            val dest = LocalLlmModelRegistry.fileForTier(context, tier)
            dest.parentFile?.mkdirs()
            val part = File(dest.parentFile, "${dest.name}.import.part")
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IllegalStateException("无法打开所选 GGUF 文件")
            input.use { ins ->
                FileOutputStream(part).use { out -> ins.copyTo(out, 64 * 1024) }
            }
            if (part.length() < 100L * 1024L * 1024L) {
                part.delete()
                throw IllegalStateException("文件体积过小，请确认选择的是完整 Qwen3 .gguf 文件")
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            refreshAll()
            "已导入 ${tier.llmName}"
        } catch (t: Throwable) {
            updateState(id, ModelDownloadState(ModelInstallStatus.ERROR, 0f, t.message ?: "导入失败"))
            throw t
        }
    }

    /**
     * 通过系统 SAF 多选文件导入任意 ASR / 声纹模型文件（按文件名自动落位到对应子目录）。
     */
    suspend fun importAsrFilesFromUris(spec: LocalAsrModelSpec, uris: List<Uri>): String = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext "未选择文件"
        var imported = 0
        val expectedByBaseName = spec.files.associateBy { File(it.relativePath).name }

        for (uri in uris) {
            val displayName = queryDisplayName(uri) ?: continue
            val targetEntry = expectedByBaseName[displayName]
                ?: if (spec.files.size == 1 && displayName.endsWith(".onnx", ignoreCase = true)) {
                    spec.files.first()
                } else {
                    null
                }
                ?: continue

            val dest = LocalAsrModelCatalog.fileFor(context, targetEntry.relativePath)
            dest.parentFile?.mkdirs()
            val part = File(dest.parentFile, "${dest.name}.import.part")
            context.contentResolver.openInputStream(uri)?.use { ins ->
                FileOutputStream(part).use { out -> ins.copyTo(out, 64 * 1024) }
            } ?: continue
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            imported++
        }
        refreshAll()
        val ready = LocalAsrModelCatalog.isInstalled(context, spec)
        if (ready) {
            "${spec.displayName} 已全部导入就绪"
        } else {
            val missing = spec.files.filter {
                val f = LocalAsrModelCatalog.fileFor(context, it.relativePath)
                !f.exists() || f.length() < it.minBytes
            }.joinToString(", ") { File(it.relativePath).name }
            "已导入 $imported 个文件，还缺少：$missing"
        }
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private suspend fun downloadSingleFileResumable(
        url: String,
        dest: File,
        minBytes: Long,
        allowResume: Boolean = true,
        onProgress: (Float, Float) -> Unit,
    ) {
        val part = File(dest.parentFile, "${dest.name}.part")
        if (!allowResume && part.exists()) {
            part.delete()
        }
        val existingBytes = if (allowResume && part.exists()) part.length() else 0L

        val reqBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "DayTalk-Android/1.0")
        if (existingBytes > 0L) {
            reqBuilder.header("Range", "bytes=$existingBytes-")
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val resumed = resp.code == 206 && existingBytes > 0L
            if (!resp.isSuccessful && resp.code != 416) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            if (resp.code == 416) {
                if (part.exists() && part.length() >= minBytes) {
                    finalizePart(part, dest)
                    onProgress(1f, dest.length() / 1_048_576f)
                    return
                }
                part.delete()
                throw IllegalStateException("断点已失效，已自动重置，请重试")
            }
            val body = resp.body ?: throw IllegalStateException("空响应体")
            val contentLen = body.contentLength()
            val baseOffset = if (resumed) existingBytes else 0L
            val totalExpected = if (contentLen > 0L) baseOffset + contentLen else -1L
            var readTotal = baseOffset
            var lastEmit = baseOffset

            body.byteStream().use { input ->
                FileOutputStream(part, resumed).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        if (readTotal - lastEmit >= 256 * 1024L) {
                            lastEmit = readTotal
                            val frac = if (totalExpected > 0L) {
                                (readTotal.toFloat() / totalExpected.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0.5f
                            }
                            onProgress(frac, readTotal / 1_048_576f)
                        }
                    }
                    out.flush()
                }
            }
            if (part.length() < minBytes) {
                throw IllegalStateException("文件未下完整（当前 ${part.length() / 1024} KB），可点重试续传")
            }
            finalizePart(part, dest)
            onProgress(1f, dest.length() / 1_048_576f)
        }
    }

    private fun finalizePart(part: File, dest: File) {
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
    }

    private fun updateState(id: String, state: ModelDownloadState) {
        _states.update { cur -> cur + (id to state) }
    }

    companion object {
        fun llmStateId(tier: LocalModelTier): String = "llm_${tier.name.lowercase()}"
    }
}
