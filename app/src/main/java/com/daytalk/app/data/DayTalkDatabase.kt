package com.daytalk.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * DayTalk V3 精简数据库（13 张常规实体表 + 2 张纯 SQLite Bigram FTS4 虚拟表 = 15 张表，
 * 对比涛声 v50 的 58 张表瘦身近 4 倍）。
 */
@Database(
    entities = [
        AudioChunkEntity::class,
        CaptureGapEntity::class,
        DailyUsageEntity::class,
        TranscriptLineEntity::class,
        SpeakerEntity::class,
        VoiceprintSampleEntity::class,
        HotwordEntity::class,
        MemoryEventEntity::class,
        MemoryItemEntity::class,
        BookmarkEntity::class,
        DailyBriefingEntity::class,
        DigestPendingEntity::class,
        HistoryBoundsEntity::class,
    ],
    version = 1,
    exportSchema = true,
)
abstract class DayTalkDatabase : RoomDatabase() {
    abstract fun audioChunkDao(): AudioChunkDao
    abstract fun transcriptDao(): TranscriptDao
    abstract fun memoryDao(): MemoryDao
    abstract fun usageDao(): UsageDao

    companion object {
        private const val DB_NAME = "daytalk_v3.db"

        fun build(context: Context): DayTalkDatabase =
            Room.databaseBuilder(context.applicationContext, DayTalkDatabase::class.java, DB_NAME)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .enableMultiInstanceInvalidation()
                .addCallback(FtsAndBoundsCallback)
                .build()

        private val FtsAndBoundsCallback = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                super.onCreate(db)
                installFtsAndBounds(db)
                // 默认种子「我」机主人物档案
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO speakers(name, isOwner, relationshipNote, createdAtMs)
                    VALUES ('我', 1, '机主本人', ${System.currentTimeMillis()})
                    """.trimIndent(),
                )
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                // 幂等校验触发器存在，避免迁移或备份恢复后丢失 Bigram/bounds 触发器
                installFtsAndBounds(db)
            }

            private fun installFtsAndBounds(db: SupportSQLiteDatabase) {
                for (sql in FtsSqlBuilder.installSchemaSqlStatements()) {
                    db.execSQL(sql)
                }
            }
        }
    }
}
