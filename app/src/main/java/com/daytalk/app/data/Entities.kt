package com.daytalk.app.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 1. 音频块表（含 reGlasses 预留的 sourceId 槽位）
 */
@Entity(
    tableName = "audio_chunks",
    indices = [
        Index(value = ["logicalDate", "startAtMs"]),
        Index(value = ["startAtMs"]),
        Index(value = ["asrStatus"]),
        Index(value = ["voiceprintStatus"]),
    ],
)
data class AudioChunkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val startAtMs: Long,
    val endAtMs: Long,
    val durationMs: Long,
    val logicalDate: String,
    val captureMode: String,          // VAD_ECO | CONTINUOUS_HIFI
    val sourceId: String,             // phone_builtin_mic | reglasses:<device_id>
    val codec: String,                // OPUS_OGG | AAC_M4A
    val filePath: String,
    val fileSizeBytes: Long,
    val playbackMs: Long = 0L,
    val asrStatus: String = "PENDING",// PENDING | RUNNING | DONE | EMPTY | FAILED | SKIPPED_PLAYBACK
    val voiceprintStatus: String = "PENDING", // PENDING | DONE | SKIPPED
    val audioDeleted: Boolean = false,
)

/**
 * 2. 断录/心跳缺口记录表
 */
@Entity(
    tableName = "capture_gaps",
    indices = [Index(value = ["logicalDate", "startAtMs"])],
)
data class CaptureGapEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val logicalDate: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val reason: String, // KILLED | SILENT_MIC | PLAYBACK_PAUSED | USER_PAUSED | SILENCED
)

/**
 * 3. 每日额度与功耗遥测表（持久化百度日次数熔断 + DeepSeek Token + 自测 CPU）
 */
@Entity(tableName = "daily_usage")
data class DailyUsageEntity(
    @PrimaryKey val logicalDate: String,
    val baiduCalls: Int = 0,
    val baiduAudioSec: Int = 0,
    val deepseekInputTokens: Long = 0L,
    val deepseekOutputTokens: Long = 0L,
    val totalCpuMs: Long = 0L,
    val micOpenMs: Long = 0L,
)

/**
 * 4. 句级转写原话表（首页统一「原话即时间轴」核心数据）
 */
@Entity(
    tableName = "transcript_lines",
    indices = [
        Index(value = ["chunkId"]),
        Index(value = ["logicalDate", "startAtMs"]),
        Index(value = ["startAtMs"]),
        Index(value = ["eventId"]),
        Index(value = ["speakerId"]),
    ],
)
data class TranscriptLineEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val chunkId: Long,
    val logicalDate: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val text: String,                  // 当前展示文本（经同音词典纠错或云端精校）
    val originalText: String? = null,  // 同音纠错前原端侧文本（可追溯）
    val cloudText: String? = null,     // 百度极速版精校文本
    val confidence: Float = 1.0f,
    val unreliable: Boolean = false,
    val isPlayback: Boolean = false,
    val speakerId: Long? = null,
    val speakerName: String = "未识别",
    val speakerManual: Boolean = false,
    val eventId: Long? = null,
    val digestedAtMs: Long? = null,
    val deleted: Boolean = false,
)

/**
 * 5. 人物档案表（敲板 6A：「我」+ 重点命名人物 + 关系备注）
 */
@Entity(
    tableName = "speakers",
    indices = [Index(value = ["name"], unique = true)],
)
data class SpeakerEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val isOwner: Boolean = false,
    val relationshipNote: String = "",
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * 6. 声纹样本表（按 sourceId 分设备隔离模板，严禁 auto 样本污染 trustedManual）
 */
@Entity(
    tableName = "voiceprint_samples",
    foreignKeys = [
        ForeignKey(
            entity = SpeakerEntity::class,
            parentColumns = ["id"],
            childColumns = ["speakerId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index(value = ["speakerId", "sourceId"])],
)
data class VoiceprintSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val speakerId: Long,
    val sourceId: String,              // phone_builtin_mic | reglasses:<id>
    val embeddingBlob: ByteArray,      // 192 * 4 = 768 bytes LE float32
    val durationMs: Long,
    val trustedManual: Boolean = true, // 只有人工确认样本参与主匹配模板
    val sourceChunkId: Long? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * 7. 个人同音词典表（错题本/人名/手动词条自动反哺 0.4ms 同音纠错引擎）
 */
@Entity(
    tableName = "hotword_dict",
    indices = [Index(value = ["word"], unique = true)],
)
data class HotwordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val word: String,
    val source: String = "MANUAL", // MANUAL | CONFUSION | SPEAKER
    val hitCount: Int = 0,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * 8. AI 富化事件卡片表
 */
@Entity(
    tableName = "memory_events",
    indices = [
        Index(value = ["logicalDate", "startAtMs"]),
        Index(value = ["startAtMs"]),
        Index(value = ["starred"]),
    ],
)
data class MemoryEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val logicalDate: String,
    val startAtMs: Long,
    val endAtMs: Long,
    val scene: String, // 工作 | 会议 | 生活 | 灵感自述 | 媒体 | 其他
    val title: String,
    val summary: String,
    val pointsJson: String = "[]",
    val peopleJson: String = "[]",
    val starred: Boolean = false,
    val editedAtMs: Long? = null,
    val needsRefresh: Boolean = false,
    val deleted: Boolean = false,
)

/**
 * 9. 统一结构化条目表：待办 / 我答应的承诺 / 别人答应的承诺 / 没听懂错题 / 灵感
 */
@Entity(
    tableName = "memory_items",
    indices = [
        Index(value = ["logicalDate", "kind"]),
        Index(value = ["eventId"]),
        Index(value = ["status"]),
        Index(value = ["counterparty"]),
    ],
)
data class MemoryItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val eventId: Long? = null,
    val logicalDate: String,
    val kind: String, // TODO | MY_PROMISE | THEIR_PROMISE | CONFUSION | IDEA
    val content: String,
    val explanation: String = "",        // 错题本解释或补充说明
    val counterparty: String = "",       // 双向承诺债对应人物名（供人物聚合页关联）
    val dueAtMs: Long? = null,
    val status: String = "OPEN",         // PENDING_CONFIRM | OPEN | DONE | IGNORED
    val attributionUncertain: Boolean = false, // 100% 由程序确定性计算，不信 LLM 自报
    val sourceLineId: Long? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val doneAtMs: Long? = null,
    val deleted: Boolean = false,
)

/**
 * 10. 快速打点书签表（📍记一下，保护前后 30s 音频与 Prompt 优先权）
 */
@Entity(
    tableName = "bookmarks",
    indices = [Index(value = ["logicalDate", "createdAtMs"])],
)
data class BookmarkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val createdAtMs: Long,
    val logicalDate: String,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val note: String = "",
    val source: String = "TIMELINE", // NOTIFICATION | TIMELINE | PLAYER
)

/**
 * 11. 每日 3 分钟减负简报 + 纯本地沟通画像快照
 */
@Entity(tableName = "daily_briefings")
data class DailyBriefingEntity(
    @PrimaryKey val logicalDate: String,
    val oneLiner: String,
    val topThreeJson: String = "[]",
    val insight: String = "",
    val commStatsJson: String = "{}", // 纯本地计算：总时长/我发言占比/语速/清醒节奏
    val generatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 12. 崩溃安全 AI 整理日志表（DigestJournal）：
 * 在 HTTP 收到 DeepSeek 原始回复回调内立即原子落盘，绝不丢已付费回复；
 * 异常批次通过 heldUntilMs 单批隔离，绝不阻塞后续批次。
 */
@Entity(tableName = "digest_pending")
data class DigestPendingEntity(
    @PrimaryKey val batchKey: String,
    val logicalDate: String,
    val lineIdsJson: String,
    val rawReply: String?,
    val usageJson: String? = null,
    val heldUntilMs: Long = 0L,
    val failureCount: Int = 0,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 13. 区间跨度加速表（history_bounds）：
 * 由 SQLite AFTER INSERT/UPDATE 触发器自动维护各表最大 (endAtMs - startAtMs)，
 * 将区间重叠查询转化为紧密 B-tree 范围扫，确保 365 天数据量下毫秒级响应。
 */
@Entity(tableName = "history_bounds")
data class HistoryBoundsEntity(
    @PrimaryKey val sourceTable: String,
    val maxDurationMs: Long = 0L,
)
