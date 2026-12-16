package com.daytalk.app.core

import android.app.ActivityManager
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.daytalk.app.llm.CloudLlmCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dayTalkDataStore by preferencesDataStore(name = "daytalk_prefs")

/**
 * 24h 采集模式：
 * - VAD_ECO：全天默认校准 Silero VAD 省电监听档（-54 dBFS + 240ms 批读 + 1s 预缓冲）
 * - CONTINUOUS_HIFI：重要会议/面试一键高保真连录档（30s 连续封装，零裁剪）
 */
enum class CaptureMode(val label: String) {
    VAD_ECO("日常监听"),
    CONTINUOUS_HIFI("会议连录"),
}

/**
 * 本机外放策略：
 * - DIGEST：默认照常录 + 句级标「外放」+ 不从中提待办/承诺
 * - SKIP_TRANSCRIBE：照常录但不自动转写外放占比 ≥50% 的块
 * - NO_RECORD：检测到外放立即暂停收音并释放 WakeLock
 */
enum class PlaybackPolicy(val label: String) {
    DIGEST("智能识别外放"),
    SKIP_TRANSCRIBE("外放不转写"),
    NO_RECORD("外放不录音"),
}

/**
 * 音源输入策略：
 * - AUTO_EXTERNAL：自动优先使用已连接的 USB / 有线外接麦，蓝牙耳机默认不抢麦（走手机内置麦，可单独开启）
 * - BUILTIN_ONLY：强制仅使用手机内置麦克风
 */
enum class AudioInputMode(val label: String) {
    AUTO_EXTERNAL("USB/有线外接麦优先"),
    BUILTIN_ONLY("仅手机内置麦"),
}

/**
 * 本地离线转写语种策略（传给 SenseVoice，默认 auto 同时兼容普通话、粤语、中英混读）：
 */
enum class AsrLanguageMode(val label: String, val code: String) {
    AUTO("自动（中/粤/英）", "auto"),
    ZH("普通话", "zh"),
    YUE("粤语优先", "yue"),
    EN("英语优先", "en"),
}

/**
 * 可选云端 ASR 服务类型（默认关闭，用户显式开启并自填 Key 后生效）：
 */
enum class CloudAsrProvider(val label: String) {
    OPENAI_COMPAT("OpenAI / Whisper 兼容"),
    BAIDU_PRO("百度短语音极速版"),
}

/**
 * 极简编辑风三套主题（保留原有枚举名兼容已持久化的 DataStore 配置）：
 * - HEADTHING_PORCELAIN：暖纸墨（默认，浅色高可读编辑纸感）
 * - GLYVA_AMBER：炭墨黑（深色克制炭墨工作台）
 * - OMOX_LIME：森屿青（深色青灰静谧风）
 */
enum class SogasoThemeStyle(val label: String, val isDark: Boolean) {
    HEADTHING_PORCELAIN("暖纸墨", false),
    GLYVA_AMBER("炭墨黑", true),
    OMOX_LIME("森屿青", true),
}

/**
 * 两级精度 / 功耗日常转写档位：
 * - ECO_NPU：默认智能省电档（高通 NPU SenseVoice 优先，失败或切 CPU 自动回退 Fun-ASR-Nano / Qwen3-ASR / SenseVoice CPU）
 * - DIALECT_FUNASR：粤语 & 多方言强化档（优先 Fun-ASR-Nano int8，覆盖粤语等 7 大方言 + 26 种口音）
 * - QUALITY_QWEN3：语义高精度档（优先 Qwen3-ASR-0.6B int8，支持原生热词）
 * 注：任意档位下均可在时间轴对单句按需触发「本地深度精校（Qwen3-ASR-1.7B）」。
 */
enum class AsrDailyProfile(val label: String, val shortHint: String) {
    ECO_NPU("智能省电（NPU 优先）", "SenseVoice QNN NPU 省电扫全天，支持 1.7B 自动精校"),
    DIALECT_FUNASR("粤语/方言强化", "优先 Fun-ASR-Nano int8（粤语/7大方言/26口音 + 动态热词）"),
    QUALITY_QWEN3("语义高精度", "优先 Qwen3-ASR-0.6B int8（远场/中英混读/22方言 + 动态热词）"),
    MANDARIN_FIRERED("普通话旗舰", "优先 FireRedASR-L 1.1B（普通话/中英混读低幻觉高准率）"),
}

/**
 * 100% 本地模型自动分级档位（基于设备物理 RAM）：
 */
enum class LocalModelTier(val label: String, val llmName: String, val sizeHint: String) {
    ULTRA_9B("智能双档 (日常4B·插电9B)", "Qwen3.5-9B (插电) + 4B (日常)", "日常4B疾速 · 插电自动切9B深度精炼"),
    FLAGSHIP_4B("4B 离线保底（推荐）", "Qwen3-4B (GGUF Q4_K_M)", "2.3 GB · 云端断网自动兜底，疾速低发热"),
    LITE_1_7B("轻量 1.7B", "Qwen3-1.7B (GGUF Q4_K_M)", "1.1 GB · 20+ tok/s 极速保底"),
}

data class DayTalkSettings(
    val captureMode: CaptureMode = CaptureMode.VAD_ECO,
    val playbackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST,
    val audioInputMode: AudioInputMode = AudioInputMode.AUTO_EXTERNAL,
    val allowBluetoothMic: Boolean = false,
    val asrLanguage: AsrLanguageMode = AsrLanguageMode.AUTO,
    val asrDailyProfile: AsrDailyProfile = AsrDailyProfile.ECO_NPU,
    val asrPowerSaveBatch: Boolean = true,
    val autoLocalRefineEnabled: Boolean = true,
    val streamingCaptionEnabled: Boolean = false,
    val voiceprintEnabled: Boolean = true,
    val diarizationEnabled: Boolean = true,
    val gtcrnDenoiseEnabled: Boolean = true,
    val dayBoundaryHour: Int = 4,
    val baiduDailyLimit: Int = 30,
    val audioRetentionDays: Int = 7,
    val preferQnnNpu: Boolean = true,
    val themeStyle: SogasoThemeStyle = SogasoThemeStyle.HEADTHING_PORCELAIN,
    val heroBackdropEnabled: Boolean = false,
    val localModelTier: LocalModelTier = LocalModelTier.FLAGSHIP_4B,
    val cloudPluginEnabled: Boolean = true,
    val cloudLlmEnabled: Boolean = true,
    val cloudLlmProviderId: String = PreferencesStore.DEFAULT_CLOUD_LLM_PROVIDER_ID,
    val cloudLlmBaseUrl: String = PreferencesStore.DEFAULT_CLOUD_LLM_BASE_URL,
    val cloudLlmModel: String = PreferencesStore.DEFAULT_CLOUD_LLM_MODEL,
    val cloudAsrEnabled: Boolean = false,
    val cloudAsrProvider: CloudAsrProvider = CloudAsrProvider.OPENAI_COMPAT,
    val cloudAsrBaseUrl: String = "https://api.siliconflow.cn/v1/audio/transcriptions",
    val cloudAsrModel: String = "FunAudioLLM/SenseVoiceSmall",
    val autoDigestIntervalHours: Int = 0, // 0 = 仅手动，2/4/8/24 = 定期后台自动整理
    val customDigestRules: String = "",
    val excludeFromRecents: Boolean = false,
)

class PreferencesStore(private val context: Context) {

    private val defaultTier: LocalModelTier by lazy {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalGb = memInfo.totalMem / (1024L * 1024L * 1024L)
        if (totalGb >= 8L) LocalModelTier.FLAGSHIP_4B else LocalModelTier.LITE_1_7B
    }

    val settings: Flow<DayTalkSettings> = context.dayTalkDataStore.data.map { p ->
        val legacyCloud = p[K_CLOUD_PLUGIN] ?: false
        val resolvedBaseUrl = p[K_CLOUD_LLM_BASE_URL]?.ifBlank { DEFAULT_CLOUD_LLM_BASE_URL } ?: DEFAULT_CLOUD_LLM_BASE_URL
        val resolvedProviderId = p[K_CLOUD_LLM_PROVIDER_ID]?.ifBlank { null }
            ?: CloudLlmCatalog.matchByBaseUrl(resolvedBaseUrl).id
        val resolvedCloudLlmEnabled = p[K_CLOUD_LLM_ENABLED] ?: true
        DayTalkSettings(
            captureMode = p[K_CAPTURE_MODE]?.let { runCatching { CaptureMode.valueOf(it) }.getOrNull() }
                ?: CaptureMode.VAD_ECO,
            playbackPolicy = p[K_PLAYBACK_POLICY]?.let { runCatching { PlaybackPolicy.valueOf(it) }.getOrNull() }
                ?: PlaybackPolicy.DIGEST,
            audioInputMode = p[K_AUDIO_INPUT_MODE]?.let { runCatching { AudioInputMode.valueOf(it) }.getOrNull() }
                ?: AudioInputMode.AUTO_EXTERNAL,
            allowBluetoothMic = p[K_ALLOW_BT_MIC] ?: false,
            asrLanguage = p[K_ASR_LANGUAGE]?.let { runCatching { AsrLanguageMode.valueOf(it) }.getOrNull() }
                ?: AsrLanguageMode.AUTO,
            asrDailyProfile = p[K_ASR_DAILY_PROFILE]?.let { runCatching { AsrDailyProfile.valueOf(it) }.getOrNull() }
                ?: AsrDailyProfile.ECO_NPU,
            asrPowerSaveBatch = p[K_ASR_POWER_SAVE_BATCH] ?: true,
            autoLocalRefineEnabled = p[K_AUTO_LOCAL_REFINE] ?: true,
            streamingCaptionEnabled = p[K_STREAMING_CAPTION] ?: false,
            voiceprintEnabled = p[K_VOICEPRINT_ENABLED] ?: true,
            diarizationEnabled = p[K_DIARIZATION_ENABLED] ?: true,
            gtcrnDenoiseEnabled = p[K_GTCRN_DENOISE_ENABLED] ?: true,
            dayBoundaryHour = (p[K_DAY_BOUNDARY] ?: 4).coerceIn(0, 12),
            baiduDailyLimit = (p[K_BAIDU_LIMIT] ?: 30).coerceIn(1, 500),
            audioRetentionDays = (p[K_RETENTION_DAYS] ?: 7).coerceIn(1, 365),
            preferQnnNpu = p[K_PREFER_NPU] ?: true,
            themeStyle = p[K_THEME_STYLE]?.let { runCatching { SogasoThemeStyle.valueOf(it) }.getOrNull() }
                ?: SogasoThemeStyle.HEADTHING_PORCELAIN,
            heroBackdropEnabled = p[K_HERO_BACKDROP] ?: false,
            localModelTier = p[K_MODEL_TIER]?.let { runCatching { LocalModelTier.valueOf(it) }.getOrNull() }
                ?: defaultTier,
            cloudPluginEnabled = legacyCloud || resolvedCloudLlmEnabled || (p[K_CLOUD_ASR_ENABLED] ?: false),
            cloudLlmEnabled = resolvedCloudLlmEnabled,
            cloudLlmProviderId = resolvedProviderId,
            cloudLlmBaseUrl = resolvedBaseUrl,
            cloudLlmModel = p[K_CLOUD_LLM_MODEL]?.ifBlank { DEFAULT_CLOUD_LLM_MODEL } ?: DEFAULT_CLOUD_LLM_MODEL,
            cloudAsrEnabled = p[K_CLOUD_ASR_ENABLED] ?: false,
            cloudAsrProvider = p[K_CLOUD_ASR_PROVIDER]?.let { runCatching { CloudAsrProvider.valueOf(it) }.getOrNull() }
                ?: CloudAsrProvider.OPENAI_COMPAT,
            cloudAsrBaseUrl = p[K_CLOUD_ASR_BASE_URL]?.ifBlank { DEFAULT_CLOUD_ASR_BASE_URL } ?: DEFAULT_CLOUD_ASR_BASE_URL,
            cloudAsrModel = p[K_CLOUD_ASR_MODEL]?.ifBlank { DEFAULT_CLOUD_ASR_MODEL } ?: DEFAULT_CLOUD_ASR_MODEL,
            autoDigestIntervalHours = (p[K_AUTO_DIGEST_HOURS] ?: 0).coerceIn(0, 24),
            customDigestRules = p[K_CUSTOM_DIGEST_RULES].orEmpty().take(500),
            excludeFromRecents = p[K_EXCLUDE_RECENTS] ?: false,
        )
    }

    suspend fun setCaptureMode(mode: CaptureMode) {
        context.dayTalkDataStore.edit { it[K_CAPTURE_MODE] = mode.name }
    }

    suspend fun setPlaybackPolicy(policy: PlaybackPolicy) {
        context.dayTalkDataStore.edit { it[K_PLAYBACK_POLICY] = policy.name }
    }

    suspend fun setAudioInputMode(mode: AudioInputMode) {
        context.dayTalkDataStore.edit { it[K_AUDIO_INPUT_MODE] = mode.name }
    }

    suspend fun setAllowBluetoothMic(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_ALLOW_BT_MIC] = enabled }
    }

    suspend fun setAsrLanguage(lang: AsrLanguageMode) {
        context.dayTalkDataStore.edit { it[K_ASR_LANGUAGE] = lang.name }
    }

    suspend fun setAsrDailyProfile(profile: AsrDailyProfile) {
        context.dayTalkDataStore.edit { it[K_ASR_DAILY_PROFILE] = profile.name }
    }

    suspend fun setAsrPowerSaveBatch(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_ASR_POWER_SAVE_BATCH] = enabled }
    }

    suspend fun setAutoLocalRefineEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_AUTO_LOCAL_REFINE] = enabled }
    }

    suspend fun setStreamingCaptionEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_STREAMING_CAPTION] = enabled }
    }

    suspend fun setVoiceprintEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_VOICEPRINT_ENABLED] = enabled }
    }

    suspend fun setDiarizationEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_DIARIZATION_ENABLED] = enabled }
    }

    suspend fun setGtcrnDenoiseEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_GTCRN_DENOISE_ENABLED] = enabled }
    }

    suspend fun setDayBoundaryHour(hour: Int) {
        context.dayTalkDataStore.edit { it[K_DAY_BOUNDARY] = hour.coerceIn(0, 12) }
    }

    suspend fun setAudioRetentionDays(days: Int) {
        context.dayTalkDataStore.edit { it[K_RETENTION_DAYS] = days.coerceIn(1, 365) }
    }

    suspend fun setBaiduDailyLimit(limit: Int) {
        context.dayTalkDataStore.edit { it[K_BAIDU_LIMIT] = limit.coerceIn(1, 500) }
    }

    suspend fun setPreferQnnNpu(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_PREFER_NPU] = enabled }
    }

    suspend fun setThemeStyle(style: SogasoThemeStyle) {
        context.dayTalkDataStore.edit { it[K_THEME_STYLE] = style.name }
    }

    suspend fun setHeroBackdropEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_HERO_BACKDROP] = enabled }
    }

    suspend fun setLocalModelTier(tier: LocalModelTier) {
        context.dayTalkDataStore.edit { it[K_MODEL_TIER] = tier.name }
    }

    suspend fun setCloudPluginEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_CLOUD_PLUGIN] = enabled }
    }

    suspend fun setCloudLlmConfig(
        enabled: Boolean,
        baseUrl: String,
        model: String,
        providerId: String = CloudLlmCatalog.matchByBaseUrl(baseUrl).id,
    ) {
        context.dayTalkDataStore.edit {
            it[K_CLOUD_LLM_ENABLED] = enabled
            it[K_CLOUD_LLM_PROVIDER_ID] = providerId.trim().ifBlank { DEFAULT_CLOUD_LLM_PROVIDER_ID }
            it[K_CLOUD_LLM_BASE_URL] = baseUrl.trim().ifBlank { DEFAULT_CLOUD_LLM_BASE_URL }
            it[K_CLOUD_LLM_MODEL] = model.trim().ifBlank { DEFAULT_CLOUD_LLM_MODEL }
            it[K_CLOUD_PLUGIN] = enabled || (it[K_CLOUD_ASR_ENABLED] ?: false)
        }
    }

    suspend fun setCloudAsrConfig(
        enabled: Boolean,
        provider: CloudAsrProvider,
        baseUrl: String,
        model: String,
    ) {
        context.dayTalkDataStore.edit {
            it[K_CLOUD_ASR_ENABLED] = enabled
            it[K_CLOUD_ASR_PROVIDER] = provider.name
            it[K_CLOUD_ASR_BASE_URL] = baseUrl.trim().ifBlank { DEFAULT_CLOUD_ASR_BASE_URL }
            it[K_CLOUD_ASR_MODEL] = model.trim().ifBlank { DEFAULT_CLOUD_ASR_MODEL }
            it[K_CLOUD_PLUGIN] = enabled || (it[K_CLOUD_LLM_ENABLED] ?: false)
        }
    }

    suspend fun setAutoDigestIntervalHours(hours: Int) {
        context.dayTalkDataStore.edit { it[K_AUTO_DIGEST_HOURS] = hours.coerceIn(0, 24) }
    }

    suspend fun setCustomDigestRules(rules: String) {
        context.dayTalkDataStore.edit { it[K_CUSTOM_DIGEST_RULES] = rules.trim().take(500) }
    }

    suspend fun setExcludeFromRecents(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_EXCLUDE_RECENTS] = enabled }
    }

    companion object {
        const val DEFAULT_CLOUD_LLM_PROVIDER_ID = "deepseek"
        const val DEFAULT_CLOUD_LLM_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_CLOUD_LLM_MODEL = "deepseek-flash"
        const val DEFAULT_CLOUD_ASR_BASE_URL = "https://api.siliconflow.cn/v1/audio/transcriptions"
        const val DEFAULT_CLOUD_ASR_MODEL = "FunAudioLLM/SenseVoiceSmall"

        private val K_CAPTURE_MODE = stringPreferencesKey("capture_mode")
        private val K_PLAYBACK_POLICY = stringPreferencesKey("playback_policy")
        private val K_AUDIO_INPUT_MODE = stringPreferencesKey("audio_input_mode")
        private val K_ALLOW_BT_MIC = booleanPreferencesKey("allow_bluetooth_mic")
        private val K_ASR_LANGUAGE = stringPreferencesKey("asr_language")
        private val K_ASR_DAILY_PROFILE = stringPreferencesKey("asr_daily_profile")
        private val K_ASR_POWER_SAVE_BATCH = booleanPreferencesKey("asr_power_save_batch")
        private val K_AUTO_LOCAL_REFINE = booleanPreferencesKey("auto_local_refine_enabled")
        private val K_STREAMING_CAPTION = booleanPreferencesKey("streaming_caption_enabled")
        private val K_VOICEPRINT_ENABLED = booleanPreferencesKey("voiceprint_enabled")
        private val K_DIARIZATION_ENABLED = booleanPreferencesKey("diarization_enabled")
        private val K_GTCRN_DENOISE_ENABLED = booleanPreferencesKey("gtcrn_denoise_enabled")
        private val K_DAY_BOUNDARY = intPreferencesKey("day_boundary_hour")
        private val K_BAIDU_LIMIT = intPreferencesKey("baidu_daily_limit")
        private val K_RETENTION_DAYS = intPreferencesKey("audio_retention_days")
        private val K_PREFER_NPU = booleanPreferencesKey("prefer_qnn_npu")
        private val K_THEME_STYLE = stringPreferencesKey("sogaso_theme_style")
        private val K_HERO_BACKDROP = booleanPreferencesKey("hero_backdrop_enabled")
        private val K_MODEL_TIER = stringPreferencesKey("local_model_tier")
        private val K_CLOUD_PLUGIN = booleanPreferencesKey("cloud_plugin_enabled")
        private val K_CLOUD_LLM_ENABLED = booleanPreferencesKey("cloud_llm_enabled")
        private val K_CLOUD_LLM_PROVIDER_ID = stringPreferencesKey("cloud_llm_provider_id")
        private val K_CLOUD_LLM_BASE_URL = stringPreferencesKey("cloud_llm_base_url")
        private val K_CLOUD_LLM_MODEL = stringPreferencesKey("cloud_llm_model")
        private val K_CLOUD_ASR_ENABLED = booleanPreferencesKey("cloud_asr_enabled")
        private val K_CLOUD_ASR_PROVIDER = stringPreferencesKey("cloud_asr_provider")
        private val K_CLOUD_ASR_BASE_URL = stringPreferencesKey("cloud_asr_base_url")
        private val K_CLOUD_ASR_MODEL = stringPreferencesKey("cloud_asr_model")
        private val K_AUTO_DIGEST_HOURS = intPreferencesKey("auto_digest_interval_hours")
        private val K_CUSTOM_DIGEST_RULES = stringPreferencesKey("custom_digest_rules")
        private val K_EXCLUDE_RECENTS = booleanPreferencesKey("exclude_from_recents")
    }
}
