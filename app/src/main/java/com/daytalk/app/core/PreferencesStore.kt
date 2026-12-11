package com.daytalk.app.core

import android.app.ActivityManager
import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dayTalkDataStore by preferencesDataStore(name = "daytalk_prefs")

/**
 * 24h 采集模式（敲板 3A）：
 * - VAD_ECO：全天默认校准 Silero VAD 省电监听档（-54 dBFS + 240ms 批读 + 1s 预缓冲）
 * - CONTINUOUS_HIFI：重要会议/面试一键高保真连录档（30s 连续封装，零裁剪）
 */
enum class CaptureMode(val label: String) {
    VAD_ECO("省电守候"),
    CONTINUOUS_HIFI("专注会议"),
}

/**
 * 本机外放策略（敲板 2A）：
 * - DIGEST：默认照常录 + 句级标「外放」+ 不从中提待办/承诺
 * - SKIP_TRANSCRIBE：照常录但不自动转写外放占比 ≥50% 的块
 * - NO_RECORD：检测到外放立即暂停收音并释放 WakeLock
 */
enum class PlaybackPolicy(val label: String) {
    DIGEST("照常录标外放"),
    SKIP_TRANSCRIBE("外放不转写"),
    NO_RECORD("外放不录音"),
}

/**
 * V5 Sogaso 高定三皮肤：
 * - GLYVA_AMBER：默认暖琥珀暗黑液态玻璃
 * - OMOX_LIME：极光青柠暗黑液态玻璃
 * - HEADTHING_PORCELAIN：瓷白浅色 + 曜石暗黑撞色 Bento
 */
enum class SogasoThemeStyle(val label: String, val isDark: Boolean) {
    GLYVA_AMBER("暖琥珀暗黑", true),
    OMOX_LIME("极光青柠", true),
    HEADTHING_PORCELAIN("瓷白撞色", false),
}

/**
 * 100% 本地模型自动分级档位（基于设备物理 RAM）：
 * - FLAGSHIP_4B：12GB+ 旗舰（如真我 GT8），运行 Qwen3-4B (GGUF Q4_K_M)
 * - LITE_1_7B：6–8GB 主流机，运行 Qwen3-1.7B (GGUF Q4_K_M)
 */
enum class LocalModelTier(val label: String, val llmName: String, val sizeHint: String) {
    FLAGSHIP_4B("旗舰 12GB+", "Qwen3-4B (GGUF Q4_K_M)", "2.2 GB · llama.cpp + GBNF"),
    LITE_1_7B("轻量 6–8GB", "Qwen3-1.7B (GGUF Q4_K_M)", "1.1 GB · 20+ tok/s"),
}

data class DayTalkSettings(
    val captureMode: CaptureMode = CaptureMode.VAD_ECO,
    val playbackPolicy: PlaybackPolicy = PlaybackPolicy.DIGEST,
    val dayBoundaryHour: Int = 4,
    val baiduDailyLimit: Int = 30,
    val audioRetentionDays: Int = 7,
    val preferQnnNpu: Boolean = true,
    val themeStyle: SogasoThemeStyle = SogasoThemeStyle.GLYVA_AMBER,
    val localModelTier: LocalModelTier = LocalModelTier.FLAGSHIP_4B,
    val cloudPluginEnabled: Boolean = false,
    val excludeFromRecents: Boolean = false,
)

class PreferencesStore(private val context: Context) {

    private val defaultTier: LocalModelTier by lazy {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalGb = memInfo.totalMem / (1024L * 1024L * 1024L)
        if (totalGb >= 10L) LocalModelTier.FLAGSHIP_4B else LocalModelTier.LITE_1_7B
    }

    val settings: Flow<DayTalkSettings> = context.dayTalkDataStore.data.map { p ->
        DayTalkSettings(
            captureMode = p[K_CAPTURE_MODE]?.let { runCatching { CaptureMode.valueOf(it) }.getOrNull() }
                ?: CaptureMode.VAD_ECO,
            playbackPolicy = p[K_PLAYBACK_POLICY]?.let { runCatching { PlaybackPolicy.valueOf(it) }.getOrNull() }
                ?: PlaybackPolicy.DIGEST,
            dayBoundaryHour = (p[K_DAY_BOUNDARY] ?: 4).coerceIn(0, 12),
            baiduDailyLimit = (p[K_BAIDU_LIMIT] ?: 30).coerceIn(1, 500),
            audioRetentionDays = (p[K_RETENTION_DAYS] ?: 7).coerceIn(1, 30),
            preferQnnNpu = p[K_PREFER_NPU] ?: true,
            themeStyle = p[K_THEME_STYLE]?.let { runCatching { SogasoThemeStyle.valueOf(it) }.getOrNull() }
                ?: SogasoThemeStyle.GLYVA_AMBER,
            localModelTier = p[K_MODEL_TIER]?.let { runCatching { LocalModelTier.valueOf(it) }.getOrNull() }
                ?: defaultTier,
            cloudPluginEnabled = p[K_CLOUD_PLUGIN] ?: false,
            excludeFromRecents = p[K_EXCLUDE_RECENTS] ?: false,
        )
    }

    suspend fun setCaptureMode(mode: CaptureMode) {
        context.dayTalkDataStore.edit { it[K_CAPTURE_MODE] = mode.name }
    }

    suspend fun setPlaybackPolicy(policy: PlaybackPolicy) {
        context.dayTalkDataStore.edit { it[K_PLAYBACK_POLICY] = policy.name }
    }

    suspend fun setDayBoundaryHour(hour: Int) {
        context.dayTalkDataStore.edit { it[K_DAY_BOUNDARY] = hour.coerceIn(0, 12) }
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

    suspend fun setLocalModelTier(tier: LocalModelTier) {
        context.dayTalkDataStore.edit { it[K_MODEL_TIER] = tier.name }
    }

    suspend fun setCloudPluginEnabled(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_CLOUD_PLUGIN] = enabled }
    }

    suspend fun setExcludeFromRecents(enabled: Boolean) {
        context.dayTalkDataStore.edit { it[K_EXCLUDE_RECENTS] = enabled }
    }

    companion object {
        private val K_CAPTURE_MODE = stringPreferencesKey("capture_mode")
        private val K_PLAYBACK_POLICY = stringPreferencesKey("playback_policy")
        private val K_DAY_BOUNDARY = intPreferencesKey("day_boundary_hour")
        private val K_BAIDU_LIMIT = intPreferencesKey("baidu_daily_limit")
        private val K_RETENTION_DAYS = intPreferencesKey("audio_retention_days")
        private val K_PREFER_NPU = booleanPreferencesKey("prefer_qnn_npu")
        private val K_THEME_STYLE = stringPreferencesKey("sogaso_theme_style")
        private val K_MODEL_TIER = stringPreferencesKey("local_model_tier")
        private val K_CLOUD_PLUGIN = booleanPreferencesKey("cloud_plugin_enabled")
        private val K_EXCLUDE_RECENTS = booleanPreferencesKey("exclude_from_recents")
    }
}
