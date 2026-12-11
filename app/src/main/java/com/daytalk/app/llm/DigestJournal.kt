package com.daytalk.app.llm

import com.daytalk.app.data.DigestPendingEntity
import com.daytalk.app.data.MemoryDao

/**
 * 崩溃安全 AI 整理日志（DigestJournal）：
 * - 在模型推理返回原始文本的瞬间，先原子落盘至 digest_pending，再解析入库，绝不丢已耗算力/已付费回复；
 * - 单批失败仅通过 heldUntilMs 隔离该批次（指数退避），绝不全局死锁阻塞其他正常对话批次！
 */
class DigestJournal(private val memoryDao: MemoryDao) {

    suspend fun recordInFlight(batchKey: String, logicalDate: String, lineIdsJson: String) {
        memoryDao.upsertPendingDigest(
            DigestPendingEntity(
                batchKey = batchKey,
                logicalDate = logicalDate,
                lineIdsJson = lineIdsJson,
                rawReply = null,
                heldUntilMs = 0L,
                failureCount = 0,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun persistRawReplyBeforeParse(
        batchKey: String,
        logicalDate: String,
        lineIdsJson: String,
        rawReply: String,
        usageJson: String? = null,
    ) {
        memoryDao.upsertPendingDigest(
            DigestPendingEntity(
                batchKey = batchKey,
                logicalDate = logicalDate,
                lineIdsJson = lineIdsJson,
                rawReply = rawReply,
                usageJson = usageJson,
                heldUntilMs = 0L,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    suspend fun quarantineBatch(
        batchKey: String,
        logicalDate: String,
        lineIdsJson: String,
        previousFailures: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Long {
        val nextFailures = previousFailures + 1
        val backoffMs = computeQuarantineBackoffMs(nextFailures)
        val heldUntil = nowMs + backoffMs
        memoryDao.upsertPendingDigest(
            DigestPendingEntity(
                batchKey = batchKey,
                logicalDate = logicalDate,
                lineIdsJson = lineIdsJson,
                rawReply = null,
                heldUntilMs = heldUntil,
                failureCount = nextFailures,
                updatedAtMs = nowMs,
            ),
        )
        return heldUntil
    }

    suspend fun markCommitted(batchKey: String) {
        memoryDao.removePendingDigest(batchKey)
    }

    companion object {
        /**
         * 单批隔离退避时长：5m -> 15m -> 60m -> 6h（上限 24h），永不影响其余批次继续整理。
         */
        fun computeQuarantineBackoffMs(failureCount: Int): Long = when {
            failureCount <= 1 -> 5L * 60_000L
            failureCount == 2 -> 15L * 60_000L
            failureCount == 3 -> 60L * 60_000L
            failureCount == 4 -> 6L * 60L * 60_000L
            else -> 24L * 60L * 60_000L
        }
    }
}
