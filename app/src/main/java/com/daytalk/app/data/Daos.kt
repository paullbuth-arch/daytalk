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

    @Query("UPDATE audio_chunks SET voiceprintStatus = :status WHERE id = :id")
    suspend fun updateVoiceprintStatus(id: Long, status: String)

    @Query("SELECT * FROM audio_chunks WHERE asrStatus = 'DONE' AND voiceprintStatus = 'PENDING' AND audioDeleted = 0 ORDER BY startAtMs DESC LIMIT :limit")
    suspend fun nextPendingForVoiceprint(limit: Int = 10): List<AudioChunkEntity>

    @Query("SELECT DISTINCT logicalDate FROM audio_chunks ORDER BY logicalDate DESC LIMIT 180")
    fun observeDistinctLogicalDates(): Flow<List<String>>

    @Query("SELECT COUNT(*) FROM audio_chunks")
    suspend fun totalCount(): Int

    @Query("SELECT COALESCE(SUM(fileSizeBytes), 0) FROM audio_chunks WHERE audioDeleted = 0")
    suspend fun totalActiveAudioBytes(): Long

    @Query("SELECT * FROM audio_chunks WHERE audioDeleted = 0 AND endAtMs < :cutoffMs ORDER BY startAtMs ASC")
    suspend fun listExpiredForAudioCleanup(cutoffMs: Long): List<AudioChunkEntity>

    @Query("UPDATE audio_chunks SET audioDeleted = 1, fileSizeBytes = 0 WHERE id = :id")
    suspend fun markAudioDeleted(id: Long)

    @Query("SELECT * FROM audio_chunks WHERE endAtMs >= :sinceMs ORDER BY startAtMs ASC")
    suspend fun listChunksSince(sinceMs: Long): List<AudioChunkEntity>

    @Query("DELETE FROM audio_chunks WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM audio_chunks WHERE logicalDate = :logicalDate")
    suspend fun deleteByLogicalDate(logicalDate: String)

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

    @Query("SELECT * FROM transcript_lines WHERE id = :id LIMIT 1")
    suspend fun getById(id: Long): TranscriptLineEntity?

    @Query("SELECT * FROM transcript_lines WHERE id IN (:ids) AND deleted = 0 ORDER BY startAtMs ASC")
    suspend fun listByIds(ids: List<Long>): List<TranscriptLineEntity>

    @Query("SELECT * FROM transcript_lines WHERE chunkId = :chunkId AND deleted = 0 ORDER BY startAtMs ASC")
    suspend fun listByChunkId(chunkId: Long): List<TranscriptLineEntity>

    @Query("SELECT * FROM transcript_lines WHERE speakerId = :speakerId AND deleted = 0 ORDER BY startAtMs DESC LIMIT :limit")
    suspend fun listBySpeakerId(speakerId: Long, limit: Int = 100): List<TranscriptLineEntity>

    @Query("SELECT * FROM transcript_lines WHERE speakerName = :speakerName AND deleted = 0 ORDER BY startAtMs DESC LIMIT :limit")
    suspend fun listBySpeakerName(speakerName: String, limit: Int = 100): List<TranscriptLineEntity>

    @Query("UPDATE transcript_lines SET originalText = COALESCE(originalText, text), text = :newText, cloudText = NULL WHERE id = :id")
    suspend fun updateLineText(id: Long, newText: String)

    @Query("UPDATE transcript_lines SET speakerId = :speakerId, speakerName = :speakerName, speakerManual = :manual WHERE id = :id")
    suspend fun updateLineSpeaker(id: Long, speakerId: Long?, speakerName: String, manual: Boolean)

    @Query("UPDATE transcript_lines SET speakerId = :speakerId, speakerName = :speakerName WHERE chunkId = :chunkId AND speakerManual = 0")
    suspend fun updateChunkAutoSpeaker(chunkId: Long, speakerId: Long?, speakerName: String)

    @Query("UPDATE transcript_lines SET speakerName = :newName WHERE speakerId = :speakerId")
    suspend fun updateSpeakerNameForSpeaker(speakerId: Long, newName: String)

    @Query("UPDATE transcript_lines SET eventId = :eventId WHERE id IN (:ids)")
    suspend fun bindEventId(ids: List<Long>, eventId: Long)

    @Query("UPDATE transcript_lines SET deleted = 1 WHERE id = :id")
    suspend fun softDelete(id: Long)

    @Query("DELETE FROM transcript_lines WHERE chunkId IN (:chunkIds)")
    suspend fun deleteByChunkIds(chunkIds: List<Long>)

    @Query("DELETE FROM transcript_lines WHERE logicalDate = :logicalDate")
    suspend fun deleteByLogicalDate(logicalDate: String)

    @Query("UPDATE transcript_lines SET digestedAtMs = :digestedAtMs WHERE id IN (:ids)")
    suspend fun markDigested(ids: List<Long>, digestedAtMs: Long)

    @Query("UPDATE transcript_lines SET digestedAtMs = NULL WHERE logicalDate = :logicalDate")
    suspend fun resetDigestedForDate(logicalDate: String)

    @Query("UPDATE transcript_lines SET cloudText = :cloudText, text = :cloudText, unreliable = 0 WHERE id = :id")
    suspend fun updateCloudText(id: Long, cloudText: String)

    @Query("SELECT * FROM transcript_lines WHERE deleted = 0 AND instr(lower(COALESCE(cloudText, text)), lower(:needle)) > 0 ORDER BY startAtMs DESC LIMIT :limit")
    suspend fun searchFallbackSubstring(needle: String, limit: Int = 100): List<TranscriptLineEntity>

    @RawQuery
    suspend fun searchRaw(query: SupportSQLiteQuery): List<TranscriptLineEntity>

    suspend fun searchLinesFtsWithExactFilter(
        rawQuery: String,
        limit: Int = 60,
        fromDate: String? = null,
        toDate: String? = null,
    ): List<TranscriptLineEntity> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()
        val ftsMatch = FtsSqlBuilder.buildSafeFtsMatchQuery(trimmed)
            ?: return searchFallbackSubstring(trimmed, limit * 2).filter { row ->
                (fromDate == null || row.logicalDate >= fromDate) &&
                    (toDate == null || row.logicalDate <= toDate)
            }.take(limit)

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
                if (fromDate != null && row.logicalDate < fromDate) continue
                if (toDate != null && row.logicalDate > toDate) continue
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

    @Query("SELECT * FROM memory_events WHERE deleted = 0 ORDER BY startAtMs DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 8): Flow<List<MemoryEventEntity>>

    @Query("SELECT * FROM memory_events WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY startAtMs ASC")
    suspend fun listEventsByDateAsc(logicalDate: String): List<MemoryEventEntity>

    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND starred = 1 ORDER BY startAtMs DESC")
    suspend fun listStarredEvents(): List<MemoryEventEntity>

    @Query("UPDATE memory_events SET title = :title, summary = :summary, scene = :scene, editedAtMs = :editedAtMs WHERE id = :id")
    suspend fun updateEvent(id: Long, title: String, summary: String, scene: String, editedAtMs: Long)

    @Query("UPDATE memory_events SET starred = :starred WHERE id = :id")
    suspend fun toggleEventStar(id: Long, starred: Boolean)

    @Query("UPDATE memory_events SET deleted = 1 WHERE id = :id")
    suspend fun softDeleteEvent(id: Long)

    @Query("DELETE FROM memory_events WHERE logicalDate = :logicalDate AND editedAtMs IS NULL AND starred = 0")
    suspend fun deleteAutoEventsByDate(logicalDate: String)

    @Query("SELECT * FROM memory_events WHERE deleted = 0 AND (instr(lower(title), lower(:needle)) > 0 OR instr(lower(summary), lower(:needle)) > 0) ORDER BY startAtMs DESC LIMIT :limit")
    suspend fun searchEventsFallback(needle: String, limit: Int = 40): List<MemoryEventEntity>

    @RawQuery
    suspend fun searchEventsRaw(query: SupportSQLiteQuery): List<MemoryEventEntity>

    suspend fun searchEventsFtsWithExactFilter(rawQuery: String, limit: Int = 30): List<MemoryEventEntity> {
        val trimmed = rawQuery.trim()
        if (trimmed.isEmpty()) return emptyList()
        val ftsMatch = FtsSqlBuilder.buildSafeFtsMatchQuery(trimmed)
            ?: return searchEventsFallback(trimmed, limit)
        val sql = """
            SELECT e.* FROM memory_events e
            JOIN events_fts f ON f.docid = e.id
            WHERE e.deleted = 0 AND events_fts MATCH ?
            ORDER BY e.startAtMs DESC
            LIMIT 128
        """.trimIndent()
        val batch = searchEventsRaw(SimpleSQLiteQuery(sql, arrayOf<Any>(ftsMatch)))
        return batch.filter { ev ->
            val combined = "${ev.title} ${ev.summary} ${ev.pointsJson}"
            FtsSqlBuilder.matchesAllTermsExact(combined, trimmed)
        }.take(limit)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertItem(item: MemoryItemEntity): Long

    @Query("SELECT * FROM memory_items WHERE deleted = 0 ORDER BY createdAtMs DESC LIMIT 300")
    fun observeAllItems(): Flow<List<MemoryItemEntity>>

    @Query("SELECT * FROM memory_items WHERE logicalDate = :logicalDate AND deleted = 0 ORDER BY createdAtMs ASC")
    suspend fun listItemsByDateAsc(logicalDate: String): List<MemoryItemEntity>

    @Query("SELECT * FROM memory_items WHERE deleted = 0 AND (instr(lower(content), lower(:needle)) > 0 OR instr(lower(counterparty), lower(:needle)) > 0 OR instr(lower(explanation), lower(:needle)) > 0) ORDER BY createdAtMs DESC LIMIT :limit")
    suspend fun searchItemsSubstring(needle: String, limit: Int = 40): List<MemoryItemEntity>

    @Query("UPDATE memory_items SET status = :status, doneAtMs = :doneAtMs WHERE id = :id")
    suspend fun updateItemStatus(id: Long, status: String, doneAtMs: Long?)

    @Query("UPDATE memory_items SET kind = :kind, content = :content, counterparty = :counterparty, explanation = :explanation, dueAtMs = :dueAtMs WHERE id = :id")
    suspend fun updateItem(id: Long, kind: String, content: String, counterparty: String, explanation: String, dueAtMs: Long?)

    @Query("UPDATE memory_items SET deleted = 1 WHERE id = :id")
    suspend fun softDeleteItem(id: Long)

    @Query("DELETE FROM memory_items WHERE logicalDate = :logicalDate AND status != 'DONE'")
    suspend fun deleteAutoItemsByDate(logicalDate: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBookmark(bookmark: BookmarkEntity): Long

    @Query("UPDATE bookmarks SET note = :note WHERE id = :id")
    suspend fun updateBookmarkNote(id: Long, note: String)

    @Query("DELETE FROM bookmarks WHERE id = :id")
    suspend fun deleteBookmark(id: Long)

    @Query("DELETE FROM bookmarks WHERE createdAtMs >= :sinceMs")
    suspend fun deleteBookmarksSince(sinceMs: Long)

    @Query("DELETE FROM bookmarks WHERE logicalDate = :logicalDate")
    suspend fun deleteBookmarksByDate(logicalDate: String)

    @Query("SELECT * FROM bookmarks WHERE logicalDate = :logicalDate ORDER BY createdAtMs DESC")
    fun observeBookmarksByDate(logicalDate: String): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks ORDER BY createdAtMs DESC LIMIT :limit")
    fun observeAllBookmarks(limit: Int = 200): Flow<List<BookmarkEntity>>

    @Query("SELECT * FROM bookmarks WHERE logicalDate = :logicalDate ORDER BY createdAtMs ASC")
    suspend fun listBookmarksByDateAsc(logicalDate: String): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks ORDER BY createdAtMs ASC")
    suspend fun listAllBookmarks(): List<BookmarkEntity>

    @Query("SELECT * FROM bookmarks WHERE instr(lower(note), lower(:needle)) > 0 ORDER BY createdAtMs DESC LIMIT :limit")
    suspend fun searchBookmarksSubstring(needle: String, limit: Int = 30): List<BookmarkEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBriefing(briefing: DailyBriefingEntity)

    @Query("SELECT * FROM daily_briefings WHERE logicalDate = :logicalDate")
    fun observeBriefing(logicalDate: String): Flow<DailyBriefingEntity?>

    @Query("SELECT * FROM daily_briefings WHERE logicalDate = :logicalDate")
    suspend fun getBriefing(logicalDate: String): DailyBriefingEntity?

    @Query("SELECT DISTINCT logicalDate FROM daily_briefings ORDER BY logicalDate DESC LIMIT 180")
    fun observeDistinctBriefingDates(): Flow<List<String>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSpeaker(speaker: SpeakerEntity): Long

    @Query("SELECT * FROM speakers ORDER BY isOwner DESC, name ASC")
    fun observeSpeakers(): Flow<List<SpeakerEntity>>

    @Query("SELECT * FROM speakers ORDER BY isOwner DESC, name ASC")
    suspend fun listSpeakers(): List<SpeakerEntity>

    @Query("SELECT * FROM speakers WHERE id = :id LIMIT 1")
    suspend fun getSpeakerById(id: Long): SpeakerEntity?

    @Query("SELECT * FROM speakers WHERE isOwner = 1 LIMIT 1")
    suspend fun getOwnerSpeaker(): SpeakerEntity?

    @Query("DELETE FROM speakers WHERE id = :id AND isOwner = 0")
    suspend fun deleteSpeaker(id: Long)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVoiceprintSample(sample: VoiceprintSampleEntity): Long

    @Query("SELECT * FROM voiceprint_samples WHERE trustedManual = 1")
    suspend fun listTrustedVoiceprintSamples(): List<VoiceprintSampleEntity>

    @Query("SELECT * FROM voiceprint_samples WHERE speakerId = :speakerId ORDER BY createdAtMs DESC")
    suspend fun listVoiceprintSamplesBySpeaker(speakerId: Long): List<VoiceprintSampleEntity>

    @Query("SELECT * FROM voiceprint_samples ORDER BY createdAtMs DESC")
    fun observeAllVoiceprintSamples(): Flow<List<VoiceprintSampleEntity>>

    @Query("DELETE FROM voiceprint_samples WHERE id = :id")
    suspend fun deleteVoiceprintSample(id: Long)

    @Query("DELETE FROM voiceprint_samples WHERE speakerId = :speakerId")
    suspend fun deleteVoiceprintSamplesBySpeaker(speakerId: Long)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertHotword(hotword: HotwordEntity): Long

    @Query("DELETE FROM hotword_dict WHERE id = :id")
    suspend fun deleteHotword(id: Long)

    @Query("UPDATE hotword_dict SET hitCount = hitCount + :delta WHERE word = :word")
    suspend fun incrementHotwordHit(word: String, delta: Int = 1)

    @Query("SELECT * FROM hotword_dict ORDER BY hitCount DESC, createdAtMs DESC")
    fun observeHotwords(): Flow<List<HotwordEntity>>

    @Query("SELECT * FROM hotword_dict ORDER BY hitCount DESC, createdAtMs DESC")
    suspend fun listHotwords(): List<HotwordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPendingDigest(pending: DigestPendingEntity)

    @Query("SELECT * FROM digest_pending WHERE batchKey = :batchKey LIMIT 1")
    suspend fun getPendingDigest(batchKey: String): DigestPendingEntity?

    @Query("SELECT * FROM digest_pending WHERE logicalDate = :logicalDate ORDER BY updatedAtMs ASC")
    suspend fun listPendingDigestsByDate(logicalDate: String): List<DigestPendingEntity>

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

    suspend fun incrementCloudLlmUsage(logicalDate: String, inputTokens: Long, outputTokens: Long) {
        val cur = getByDate(logicalDate) ?: DailyUsageEntity(logicalDate = logicalDate)
        upsert(
            cur.copy(
                deepseekInputTokens = cur.deepseekInputTokens + inputTokens.coerceAtLeast(0L),
                deepseekOutputTokens = cur.deepseekOutputTokens + outputTokens.coerceAtLeast(0L),
            ),
        )
    }
}
