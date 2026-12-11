package com.daytalk.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.daytalk.app.asr.AsrModelManager
import com.daytalk.app.asr.AsrQueueCoordinator
import com.daytalk.app.asr.BaiduProAsrClient
import com.daytalk.app.audio.CaptureBridge
import com.daytalk.app.audio.DayTalkPlayer
import com.daytalk.app.audio.OggCrashGuard
import com.daytalk.app.core.PreferencesStore
import com.daytalk.app.core.SecretStore
import com.daytalk.app.core.ThreadCpuTelemetry
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.diagnostics.M0BenchRunner
import com.daytalk.app.llm.DigestJournal
import com.daytalk.app.llm.LocalDigestCoordinator

/**
 * 清晰轻量的单模块依赖容器（仅在主进程初始化，独立 `:local_asr` / `:local_llm` 进程零冗余开销）。
 */
class AppContainer(context: Context) {
    val database: DayTalkDatabase = DayTalkDatabase.build(context)
    val preferences: PreferencesStore = PreferencesStore(context)
    val secretStore: SecretStore = SecretStore(context)
    val oggCrashGuard: OggCrashGuard = OggCrashGuard(context)
    val cpuTelemetry: ThreadCpuTelemetry = ThreadCpuTelemetry(context)
    val player: DayTalkPlayer = DayTalkPlayer(context)
    val asrModelManager: AsrModelManager = AsrModelManager(context)
    val asrQueue: AsrQueueCoordinator = AsrQueueCoordinator(context, database)
    val digestJournal: DigestJournal = DigestJournal(database.memoryDao())
    val localDigest: LocalDigestCoordinator = LocalDigestCoordinator(context, database, digestJournal)
    val baiduAsrClient: BaiduProAsrClient = BaiduProAsrClient(secretStore, database.usageDao())
    val m0BenchRunner: M0BenchRunner = M0BenchRunner(
        context = context,
        database = database,
        crashGuard = oggCrashGuard,
        baiduClient = baiduAsrClient,
        cpuTelemetry = cpuTelemetry,
    )
}

class DayTalkApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        // 独立子进程 (:capture / :local_asr / :local_llm) 绝不重复拉起 UI 主容器与 DataStore
        if (getProcessName() != packageName) return

        container = AppContainer(this)
        // 启动第一时间检查上次是否死于 Opus 原生崩溃，若是则自动熔断切 AAC 24h
        container.oggCrashGuard.inspectPreviousCrashOnStartup()
        ensureNotificationChannels(this)
        // 自动挂接已在后台持续录制的独立 `:capture` 进程（若未在录则静默零拉起）
        CaptureBridge.connect(this)
        // 启动离线高精度 ASR 队列（自动消化已有 PENDING 录音块）
        container.asrQueue.start()
    }

    companion object {
        const val CHANNEL_CAPTURE = "daytalk_capture_ongoing"
        const val CHANNEL_ALERT = "daytalk_capture_alert"

        fun ensureNotificationChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ongoing = NotificationChannel(
                CHANNEL_CAPTURE,
                context.getString(R.string.channel_capture_name),
                NotificationManager.IMPORTANCE_MIN, // 隐藏状态栏冗余图标，保持系统绿色麦克风点与前台保活
            ).apply {
                description = context.getString(R.string.channel_capture_desc)
                setShowBadge(false)
            }

            val alert = NotificationChannel(
                CHANNEL_ALERT,
                context.getString(R.string.channel_alert_name),
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = context.getString(R.string.channel_alert_desc)
            }

            nm.createNotificationChannel(ongoing)
            nm.createNotificationChannel(alert)
        }
    }
}
