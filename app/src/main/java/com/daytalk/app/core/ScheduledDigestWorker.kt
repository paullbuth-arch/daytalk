package com.daytalk.app.core

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.daytalk.app.DayTalkApp
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * 定时自动复盘后台任务（WorkManager，默认关闭，用户设置 2/4/8/24 小时间隔后自动启用）：
 * 仅在当日存在未消化的有效原话时执行，无新原话零消耗。
 */
class ScheduledDigestWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = runCatching {
        val app = applicationContext as? DayTalkApp ?: return Result.success()
        val settings = app.container.preferences.settings.first()
        if (settings.autoDigestIntervalHours <= 0) return Result.success()

        val today = LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
        val undigested = app.container.database.transcriptDao().listUndigestedByDate(today)
        if (undigested.isEmpty()) return Result.success()

        app.container.localDigest.runDailyDigestSuspend(
            logicalDate = today,
            preferredTier = settings.localModelTier,
            forceFullDay = false,
        )
        Result.success()
    }.getOrElse {
        Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "daytalk_scheduled_digest"

        fun syncSchedule(context: Context, intervalHours: Int) {
            val wm = WorkManager.getInstance(context.applicationContext)
            if (intervalHours <= 0) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }
            val safeHours = intervalHours.coerceIn(2, 24).toLong()
            val req = PeriodicWorkRequestBuilder<ScheduledDigestWorker>(safeHours, TimeUnit.HOURS).build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req,
            )
        }
    }
}

