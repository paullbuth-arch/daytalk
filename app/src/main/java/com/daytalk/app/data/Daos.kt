package com.daytalk.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface AudioChunkDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(chunk: AudioChunkEntity): Long

    @Query("SELECT * FROM audio_chunks WHERE logicalDate = :logicalDate ORDER BY startAtMs DESC")
    fun observeByLogicalDate(logicalDate: String): Flow<List<AudioChunkEntity>>

    @Query("SELECT * FROM audio_chunks WHERE logicalDate = :logicalDate ORDER BY startAtMs ASC")
    suspend fun listByLogicalDate(logicalDate: String): List<AudioChunkEntity>

    @Query("SELECT * FROM audio_chunks WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): AudioChunkEntity?

    @Query("SELECT * FROM audio_chunks WHERE asrStatus = 'PENDING' ORDER BY startAtMs ASC LIMIT :limit")
    suspend fun nextPendingForAsr(limit: Int = 10): List<AudioChunkEntity>

    @Query("SELECT COUNT(*) FROM audio_chunks WHERE asrStatus IN ('PENDING', 'RUNNING')")
    fun observePendingCount(): Flow<Int>

    @Query("UPDATE audio_chunks SET asrStatus = 'PENDING' WHERE asrStatus = 'RUNNING'")
    suspend fun resetStaleRunningToPending()

    @Query("UPDATE audio_chunks SET asrStatus = :status WHERE id = :id")
    suspend fun updateAsrStatus(id: Long, status: String)

    @Query("SELECT DISTINCT logicalDate FROM audio_chunks ORDER BY logicalDate DESC LIMIT 90")
    fun observeDistinctLogicalDates(): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM audio_chunks")
    suspend fun totalCount(): Int

    /**
     * 利用 history_bounds 触发器表将区间重叠查询转化为紧密 B-tree 范围扫。
     */
    @Query(
        """
        SELECT * FROM audio_chunks
        WHERE startAtMs >= :rangeStartMs - COALESCE(
            (SELECT maxDurationMs FROM history_bounds WHERE sourceTable = 'audio_chunks'),
            86400000
        )
        AND startAtMs < :rangeEndMs
        AND endAtMs > :rangeStartMs
        ORDER BY startAtMs ASC
        """,
    )
    suspend fun overlappingRange(rangeStartMs: Long, rangeEndMs: Long): List<AudioChunkEntity>
}

@Dao
interface TranscriptDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(line: TranscriptLineEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(lines: List<TranscriptLineEntity>): List<Long>

    @Query("SELECT * FROM transcript_lines WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY startAtMs DESC")
    fun observeByLogicalDate(logicalDate: String): Flow<List<TranscriptLineEntity>>

    @Query("SELECT * FROM transcript_lines WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY startAtMs ASC")
    suspend fun listByLogicalDateAsc(logicalDate: String): List<TranscriptLineEntity>

    @Query("SELECT * FROM transcript_lines WHERE logicalDate = :logicalDate AND deleted = 0 AND isPlayback = 0 AND digestedAtMs IS NULL ORDER BY startAtMs ASC")
    suspend fun listUndigestedByDate(logicalDate: String): List<TranscriptLineEntity>

    @Query("UPDATE transcript_lines SET originalText = COALESCE(originalText, text), text = :newText, cloudText = NULL WHERE id = :id")
    suspend fun updateLineText(id: Long, newText: String)

    @Query("UPDATE transcript_lines SET deleted = 1 WHERE id = :id")
    suspend fun softDelete(id: Long)

    @Query("UPDATE transcript_lines SET digestedAtMs = :digestedAtMs WHERE id IN (:ids)")
    suspend fun markDigested(ids: List<Long>, digestedAtMs: Long)

    @Query("UPDATE transcript_lines SET cloudText = :cloudText, text = :cloudText, unreliable = 0 WHERE id = :id")
    suspend fun updateCloudText(id: Long, cloudText: String)

    @Query("SELECT * FROM transcript_lines WHERE deleted = 0 AND instr(lower(COALESCE(cloudText, text)), lower(:needle)) > 0 ORDER BY startAtMs DESC LIMIT :limit")
    suspend fun searchFallbackSubstring(needle: String, limit: Int = 100): List<TranscriptLineEntity>

    @RawQuery
    suspend fun searchRaw(query: SupportSQLiteQuery): List<TranscriptLineEntity>

    suspend fun searchLinesFtsWithExactFilter(rawQuery: String, limit: Int = 60): List<TranscriptLineEntity> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()
        val ftsMatch = FtsSqlBuilder.buildSafeFtsMatchQuery(trimmed)
            ?: return searchFallbackSubstring(trimmed, limit)

        // BATCH=256 分批拉取候选并用精确子串后过滤，消除 Bigram 假阳性且避免截断真命中
        val matched = mutableListOf<TranscriptLineEntity>()
        var cursorStart = Long.MAX_VALUE
        var cursorId = Long.MAX_VALUE

        while (matched.size < limit) {
            val sql = """
                SELECT t.* FROM transcript_lines t
                JOIN lines_fts f ON f.docid = t.id
                WHERE t.deleted = 0
                  AND lines_fts MATCH ?
                  AND (t.startAtMs < ? OR (t.startAtMs = ? AND t.id < ?))
                ORDER BY t.startAtMs DESC, t.id DESC
                LIMIT 256
            """.trimIndent()
            val batch = searchRaw(SimpleSQLiteQuery(sql, arrayOf<Any>(ftsMatch, cursorStart, cursorStart, cursorId)))
            if (batch.isEmpty()) break
            for (row in batch) {
                val effective = row.cloudText ?: row.text
                if (FtsSqlBuilder.matchesAllTermsExact(effective, trimmed)) {
                    matched.add(row)
                    if (matched.size >= limit) break
                }
            }
            val last = batch.last()
            cursorStart = last.startAtMs
            cursorId = last.id
            if (batch.size < 256) break
        }
        return matched
    }
}

@Dao
interface MemoryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEvent(event: MemoryEventEntity): Long

    @Query("SELECT * FROM memory_events WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY startAtMs DESC")
    fun observeEventsByDate(logicalDate: String): Flow<List<MemoryEventEntity>>

    @Query("SELECT * FROM memory_events WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY startAtMs ASC")
    suspend fun listEventsByDateAsc(logicalDate: String): List<MemoryEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: MemoryItemEntity): Long

    @Query("SELECT * FROM memory_items WHERE deleted = 0 ORDER BY createdAtMs DESC LIMIT 200")
    fun observeAllItems(): Flow<List<MemoryItemEntity>>

    @Query("SELECT * FROM memory_items WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY createdAtMs ASC")
    suspend fun listItemsByDateAsc(logicalDate: String): List<MemoryItemEntity>

    @Query("UPDATE memory_items SET status = :status, doneAtMs = :doneAtMs WHERE id = :id")
    suspend fun updateItemStatus(id: Long, status: String, doneAtMs: Long?)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long

    @Query("SELECT * FROM bookmarks WHERE logicalDate = :logicalDate ORDER BY createdAtMs DESC")
    fun observeBookmarksByDate(logicalDate: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE logicalDate = :logicalDate ORDER BY createdAtMs ASC")
    suspend fun listBookmarksByDateAsc(logicalDate: String): List<BookmarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBriefing(briefing: DailyBriefingEntity)

    @Query("SELECT * FROM daily_briefings WHERE logicalDate = :logicalDate")
    fun observeBriefing(logicalDate: String): Flow<DailyBriefingEntity?>

    @Query("SELECT * FROM daily_briefings WHERE logicalDate = :logicalDate")
    suspend fun getBriefing(logicalDate: String): DailyBriefingEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSpeaker(speaker: SpeakerEntity): Long

    @Query("SELECT * FROM speakers ORDER BY isOwner DESC, name ASC")
    fun observeSpeakers(): Flow<List<SpeakerEntity>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertHotword(hotword: HotwordEntity): Long

    @Query("SELECT * FROM hotword_dict ORDER BY hitCount DESC, createdAtMs DESC")
    fun observeHotwords(): Flow<List<HotwordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPendingDigest(pending: DigestPendingEntity)

    @Query("DELETE FROM digest_pending WHERE batchKey = :batchKey")
    suspend fun removePendingDigest(batchKey: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertCaptureGap(gap: CaptureGapEntity): Long

    @Query("SELECT * FROM capture_gaps WHERE logicalDate = :logicalDate ORDER BY startAtMs DESC LIMIT 20")
    fun observeCaptureGapsByDate(logicalDate: String): Flow<List<CaptureGapEntity>>
}

@Dao
interface UsageDao {
    @Query("SELECT * FROM daily_usage WHERE logicalDate = :logicalDate")
    suspend fun getByDate(logicalDate: String): DailyUsageEntity?

    @Query("SELECT * FROM daily_usage WHERE logicalDate = :logicalDate")
    fun observeByDate(logicalDate: String): Flow<DailyUsageEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(usage: DailyUsageEntity)

    suspend fun incrementBaiduCall(logicalDate: String, audioSeconds: Int) {
        val cur = getByDate(logicalDate) ?: DailyUsageEntity(logicalDate = logicalDate)
        upsert(cur.copy(baiduCalls = cur.baiduCalls + 1, baiduAudioSec = cur.baiduAudioSec + audioSeconds))
    }
}
