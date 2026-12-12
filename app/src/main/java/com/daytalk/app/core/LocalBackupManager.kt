package com.daytalk.app.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import com.daytalk.app.BuildConfig
import com.daytalk.app.asr.LocalAsrModelCatalog
import com.daytalk.app.asr.LocalAsrService
import com.daytalk.app.audio.CaptureRuntimeConfig
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.llm.LocalLlmModelRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 纯本地零账号备份与换机恢复（SAF ZIP）+ 脱敏排障诊断日志导出：
 * - 备份包含：完整检查点后的 SQLite 数据库（全部原话、复盘、待办、人物、声纹向量、词典、书签）+ 非密钥偏好设置 JSON；
 * - 严禁把 API Key 明文写入备份包（换机后重新粘贴 Key 即可，避免备份文件泄露凭证）。
 */
object LocalBackupManager {
    private const val ENTRY_DB = "daytalk_v3.db"
    private const val ENTRY_PREFS = "settings.json"

    suspend fun exportBackupToUri(
        context: Context,
        database: DayTalkDatabase,
        preferences: PreferencesStore,
        destUri: Uri,
    ): String = withContext(Dispatchers.IO) {
        // 先执行 WAL FULL Checkpoint，确保全部最新事务写入主 db 文件
        runCatching {
            database.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(FULL)").use { it.moveToFirst() }
        }
        val dbFile = context.getDatabasePath(ENTRY_DB)
        require(dbFile.exists()) { "未找到本地数据库文件" }

        val settings = preferences.settings.first()
        val prefsJson = JSONObject().apply {
            put("version", BuildConfig.VERSION_NAME)
            put("exportedAtMs", System.currentTimeMillis())
            put("captureMode", settings.captureMode.name)
            put("playbackPolicy", settings.playbackPolicy.name)
            put("audioInputMode", settings.audioInputMode.name)
            put("asrLanguage", settings.asrLanguage.name)
            put("asrPowerSaveBatch", settings.asrPowerSaveBatch)
            put("streamingCaptionEnabled", settings.streamingCaptionEnabled)
            put("voiceprintEnabled", settings.voiceprintEnabled)
            put("dayBoundaryHour", settings.dayBoundaryHour)
            put("audioRetentionDays", settings.audioRetentionDays)
            put("themeStyle", settings.themeStyle.name)
            put("localModelTier", settings.localModelTier.name)
            put("cloudLlmBaseUrl", settings.cloudLlmBaseUrl)
            put("cloudLlmModel", settings.cloudLlmModel)
            put("cloudAsrProvider", settings.cloudAsrProvider.name)
            put("cloudAsrBaseUrl", settings.cloudAsrBaseUrl)
            put("cloudAsrModel", settings.cloudAsrModel)
            put("autoDigestIntervalHours", settings.autoDigestIntervalHours)
            put("customDigestRules", settings.customDigestRules)
        }.toString(2)

        val outStream = context.contentResolver.openOutputStream(destUri)
            ?: throw IllegalStateException("无法打开目标文件写入流")

        ZipOutputStream(outStream).use { zos ->
            zos.putNextEntry(ZipEntry(ENTRY_DB))
            FileInputStream(dbFile).use { it.copyTo(zos) }
            zos.closeEntry()

            zos.putNextEntry(ZipEntry(ENTRY_PREFS))
            zos.write(prefsJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        "已导出本地备份（数据库 ${AudioRetentionWorker.formatBytes(dbFile.length())} + 全部设置/词典/声纹）"
    }

    suspend fun restoreBackupFromUri(
        context: Context,
        database: DayTalkDatabase,
        preferences: PreferencesStore,
        srcUri: Uri,
    ): String = withContext(Dispatchers.IO) {
        val tempDir = File(context.cacheDir, "restore_tmp_${System.currentTimeMillis()}").apply { mkdirs() }
        val extractedDb = File(tempDir, ENTRY_DB)
        var prefsRaw: String? = null

        try {
            val inStream = context.contentResolver.openInputStream(srcUri)
                ?: throw IllegalStateException("无法读取所选备份文件")
            ZipInputStream(inStream).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    when (entry.name) {
                        ENTRY_DB -> {
                            FileOutputStream(extractedDb).use { zis.copyTo(it) }
                        }
                        ENTRY_PREFS -> {
                            prefsRaw = zis.readBytes().toString(Charsets.UTF_8)
                        }
                    }
                    zis.closeEntry()
                }
            }

            require(extractedDb.exists() && extractedDb.length() >= 4096L) {
                "备份包中缺少有效的 DayTalk 数据库文件"
            }
            val header = extractedDb.inputStream().use { s ->
                val b = ByteArray(16)
                val n = s.read(b)
                if (n > 0) String(b, 0, n, Charsets.US_ASCII) else ""
            }
            require(header.startsWith("SQLite format 3")) { "所选文件不是合法的 SQLite 备份" }

            // 关闭当前数据库并覆盖主库 + 清除残留 wal/shm
            runCatching { database.close() }
            val dbFile = context.getDatabasePath(ENTRY_DB)
            dbFile.parentFile?.mkdirs()
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
            extractedDb.copyTo(dbFile, overwrite = true)

            prefsRaw?.let { raw ->
                runCatching {
                    val obj = JSONObject(raw)
                    obj.optString("captureMode").takeIf { it.isNotBlank() }?.let {
                        runCatching { CaptureMode.valueOf(it) }.getOrNull()?.let { m -> preferences.setCaptureMode(m) }
                    }
                    obj.optString("playbackPolicy").takeIf { it.isNotBlank() }?.let {
                        runCatching { PlaybackPolicy.valueOf(it) }.getOrNull()?.let { p -> preferences.setPlaybackPolicy(p) }
                    }
                    obj.optString("audioInputMode").takeIf { it.isNotBlank() }?.let {
                        runCatching { AudioInputMode.valueOf(it) }.getOrNull()?.let { a -> preferences.setAudioInputMode(a) }
                    }
                    obj.optString("asrLanguage").takeIf { it.isNotBlank() }?.let {
                        runCatching { AsrLanguageMode.valueOf(it) }.getOrNull()?.let { l -> preferences.setAsrLanguage(l) }
                    }
                    if (obj.has("dayBoundaryHour")) preferences.setDayBoundaryHour(obj.optInt("dayBoundaryHour", 4))
                    if (obj.has("audioRetentionDays")) preferences.setAudioRetentionDays(obj.optInt("audioRetentionDays", 7))
                    if (obj.has("customDigestRules")) preferences.setCustomDigestRules(obj.optString("customDigestRules"))
                    if (obj.has("autoDigestIntervalHours")) {
                        preferences.setAutoDigestIntervalHours(obj.optInt("autoDigestIntervalHours", 0))
                    }
                    obj.optString("themeStyle").takeIf { it.isNotBlank() }?.let {
                        runCatching { SogasoThemeStyle.valueOf(it) }.getOrNull()?.let { t -> preferences.setThemeStyle(t) }
                    }
                }
            }

            "已恢复全部历史档案与设置，请彻底退出后重新打开 DayTalk 生效"
        } finally {
            tempDir.deleteRecursively()
        }
    }

    /**
     * 生成严格脱敏的排障诊断报告（绝不含任何原话、事件、人名或密钥），用于快速定位机型/功耗/模型问题。
     */
    suspend fun buildAndShareSanitizedDiagnostics(
        context: Context,
        settings: DayTalkSettings,
        cpuTelemetry: ThreadCpuTelemetry,
        lastAsrError: String?,
        lastDigestError: String?,
    ): String = withContext(Dispatchers.IO) {
        val storage = AudioRetentionWorker.inspectStorage(context)
        val rt = CaptureRuntimeConfig.read(context)
        val soc = LocalAsrService.normalizedSocModel()
        val report = buildString {
            appendLine("=== DayTalk 脱敏排障诊断报告 ===")
            appendLine("版本: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("设备: ${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("SoC: $soc -> ${LocalAsrService.htpArchForSoc(soc)}")
            appendLine("采集状态: runState=${rt.liveRunState} mode=${rt.captureMode} input=${rt.audioInputMode} playback=${rt.playbackPolicy}")
            appendLine("识别设置: lang=${settings.asrLanguage.code} powerSaveBatch=${settings.asrPowerSaveBatch} voiceprint=${settings.voiceprintEnabled}")
            appendLine("双模开关: cloudLlm=${settings.cloudLlmEnabled} cloudAsr=${settings.cloudAsrEnabled} autoDigestH=${settings.autoDigestIntervalHours}")
            appendLine("已装 ASR: ${LocalAsrModelCatalog.allSpecs().filter { LocalAsrModelCatalog.isInstalled(context, it) }.joinToString { it.id }.ifEmpty { "无" }}")
            appendLine("已装 LLM: ${LocalLlmModelRegistry.resolveInstalledModelFile(context, settings.localModelTier)?.name ?: "无"}")
            appendLine("磁盘占用: 音频=${AudioRetentionWorker.formatBytes(storage.audioBytes)}, ASR模型=${AudioRetentionWorker.formatBytes(storage.asrModelsBytes)}, LLM模型=${AudioRetentionWorker.formatBytes(storage.llmModelsBytes)}, DB=${AudioRetentionWorker.formatBytes(storage.dbBytes)}, 剩余=${AudioRetentionWorker.formatBytes(storage.freeBytes)}")
            appendLine("最近 ASR 错误: ${lastAsrError ?: "无"}")
            appendLine("最近复盘错误: ${lastDigestError ?: "无"}")
            appendLine("--- 最近线程 CPU 采样 ---")
            cpuTelemetry.readRecentLines(12).forEach { appendLine(it) }
        }

        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "DayTalk 脱敏诊断日志")
            putExtra(Intent.EXTRA_TEXT, report)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching {
            context.startActivity(Intent.createChooser(send, "分享脱敏诊断日志").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        report
    }
}

