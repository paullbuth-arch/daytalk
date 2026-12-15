package com.daytalk.app.core

import android.content.Context
import androidx.work.Constraints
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
 * - 强制设置 initialDelay = 周期时长 + requiresBatteryNotLow，彻底杜绝打开 App 时误立刻触发重型推理；
 * - 仅在周期实际变化时才 UPDATE，避免每次打开 App 重置计时器；
 * - 仅在当日存在未消化的有效原话时执行，无新原话零消耗。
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
        private const val PREF_NAME = "daytalk_digest_schedule_state"
        private const val KEY_INTERVAL_HOURS = "applied_interval_hours"

        fun syncSchedule(context: Context, intervalHours: Int) {
            val appCtx = context.applicationContext
            val wm = WorkManager.getInstance(appCtx)
            val prefs = appCtx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            val prevHours = prefs.getInt(KEY_INTERVAL_HOURS, -1)

            if (intervalHours <= 0) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                if (prevHours != 0) {
                    prefs.edit().putInt(KEY_INTERVAL_HOURS, 0).apply()
                }
                return
            }

            val safeHours = intervalHours.coerceIn(2, 24)
            val policy = if (prevHours == safeHours) {
                ExistingPeriodicWorkPolicy.KEEP
            } else {
                ExistingPeriodicWorkPolicy.UPDATE
            }
            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()
            val req = PeriodicWorkRequestBuilder<ScheduledDigestWorker>(safeHours.toLong(), TimeUnit.HOURS)
                .setInitialDelay(safeHours.toLong(), TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                policy,
                req,
            )
            if (prevHours != safeHours) {
                prefs.edit().putInt(KEY_INTERVAL_HOURS, safeHours).apply()
            }
        }
    }
}

