package com.daytalk.app.asr

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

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
 * 100% 本地 ASR 模型舱管理器：
 * - 管理引擎 A（Zipformer 双语流式）与引擎 B（SenseVoice-Small 整段定稿）的安装状态与按需一键下载；
 * - 下载采用 .part 临时文件 + 校验通过后原子重命名，失败绝不污染完整权重；
 * - 仅在用户主动点击下载时联网拉取开源权重，下载完毕即可全程飞行模式离线运行。
 */
class AsrModelManager(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

    init {
        refreshAll()
    }

    fun refreshAll() {
        val next = LinkedHashMap<String, ModelDownloadState>()
        val cur = _states.value
        for (spec in LocalAsrModelCatalog.allSpecs()) {
            val prev = cur[spec.id]
            if (prev?.status == ModelInstallStatus.DOWNLOADING) {
                next[spec.id] = prev
            } else if (LocalAsrModelCatalog.isInstalled(context, spec)) {
                next[spec.id] = ModelDownloadState(ModelInstallStatus.INSTALLED, 1f, "已就绪 · 100% 离线")
            } else {
                next[spec.id] = ModelDownloadState(
                    status = ModelInstallStatus.NOT_INSTALLED,
                    progress = 0f,
                    detail = if (spec.downloadable) "未下载 · ${spec.approxSizeLabel}" else "规划中",
                )
            }
        }
        _states.value = next
    }

    fun downloadModel(spec: LocalAsrModelSpec, onInstalled: () -> Unit = {}) {
        if (!spec.downloadable || spec.files.isEmpty()) return
        if (_states.value[spec.id]?.status == ModelInstallStatus.DOWNLOADING) return

        scope.launch {
            updateState(spec.id, ModelDownloadState(ModelInstallStatus.DOWNLOADING, 0.01f, "准备下载 ${spec.displayName}…"))
            try {
                val totalFiles = spec.files.size
                spec.files.forEachIndexed { idx, entry ->
                    val dest = LocalAsrModelCatalog.fileFor(context, entry.relativePath)
                    dest.parentFile?.mkdirs()
                    if (dest.exists() && dest.length() >= entry.minBytes) {
                        val frac = (idx + 1).toFloat() / totalFiles
                        updateState(spec.id, ModelDownloadState(ModelInstallStatus.DOWNLOADING, frac, "校验已有文件 (${idx + 1}/$totalFiles)"))
                        return@forEachIndexed
                    }

                    val urls = listOf(entry.mirrorUrl, entry.primaryUrl).filter { it.isNotBlank() }
                    var downloaded = false
                    var lastErr: String? = null
                    for (url in urls) {
                        try {
                            downloadSingleFile(url, dest, entry.minBytes) { fileFrac ->
                                val overall = ((idx + fileFrac) / totalFiles).coerceIn(0.01f, 0.99f)
                                val pct = (overall * 100).toInt()
                                updateState(
                                    spec.id,
                                    ModelDownloadState(
                                        status = ModelInstallStatus.DOWNLOADING,
                                        progress = overall,
                                        detail = "下载中 $pct% (${idx + 1}/$totalFiles)",
                                    ),
                                )
                            }
                            downloaded = true
                            break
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
            } catch (t: Throwable) {
                updateState(
                    spec.id,
                    ModelDownloadState(
                        status = ModelInstallStatus.ERROR,
                        progress = 0f,
                        detail = t.message ?: "下载失败，请检查网络",
                    ),
                )
            }
        }
    }

    private fun downloadSingleFile(
        url: String,
        dest: File,
        minBytes: Long,
        onProgress: (Float) -> Unit,
    ) {
        val part = File(dest.parentFile, "${dest.name}.part")
        val req = Request.Builder().url(url).header("User-Agent", "DayTalk-Android/0.6").build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IllegalStateException("HTTP ${resp.code}")
            }
            val body = resp.body ?: throw IllegalStateException("空响应体")
            val contentLength = body.contentLength()
            var readTotal = 0L
            var lastEmit = 0L

            body.byteStream().use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        readTotal += n
                        if (contentLength > 0L && readTotal - lastEmit >= 256 * 1024L) {
                            lastEmit = readTotal
                            onProgress((readTotal.toFloat() / contentLength.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                    out.flush()
                }
            }
            if (part.length() < minBytes) {
                part.delete()
                throw IllegalStateException("文件体积异常 (${part.length()} B)")
            }
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) {
                part.copyTo(dest, overwrite = true)
                part.delete()
            }
            onProgress(1f)
        }
    }

    private fun updateState(id: String, state: ModelDownloadState) {
        _states.update { cur -> cur + (id to state) }
    }
}
