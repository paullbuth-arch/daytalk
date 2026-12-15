package com.daytalk.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.daytalk.app.asr.AsrModelManager
import com.daytalk.app.asr.AsrQueueCoordinator
import com.daytalk.app.asr.BaiduProAsrClient
import com.daytalk.app.asr.OpenAiCompatAsrClient
import com.daytalk.app.audio.CaptureBridge
import com.daytalk.app.audio.DayTalkPlayer
import com.daytalk.app.audio.OggCrashGuard
import com.daytalk.app.core.AudioRetentionWorker
import com.daytalk.app.core.PreferencesStore
import com.daytalk.app.core.SecretStore
import com.daytalk.app.core.ThreadCpuTelemetry
import com.daytalk.app.data.DayTalkDatabase
import com.daytalk.app.diagnostics.M0BenchRunner
import com.daytalk.app.llm.DigestJournal
import com.daytalk.app.llm.LocalDigestCoordinator
import com.daytalk.app.llm.OpenAiCompatibleLlmClient

/**
 * 清晰轻量的单模块依赖容器（仅在主进程初始化，独立 `:capture` / `:local_asr` / `:local_llm` 进程零冗余开销）。
 */
class AppContainer(context: Context) {
    val database: DayTalkDatabase = DayTalkDatabase.build(context)
    val preferences: PreferencesStore = PreferencesStore(context)
    val secretStore: SecretStore = SecretStore(context)
    val oggCrashGuard: OggCrashGuard = OggCrashGuard(context)
    val cpuTelemetry: ThreadCpuTelemetry = ThreadCpuTelemetry(context)
    val player: DayTalkPlayer = DayTalkPlayer(context)
    val asrModelManager: AsrModelManager = AsrModelManager(context)
    val baiduAsrClient: BaiduProAsrClient = BaiduProAsrClient(secretStore, database.usageDao())
    val openAiAsrClient: OpenAiCompatAsrClient = OpenAiCompatAsrClient()
    val openAiLlmClient: OpenAiCompatibleLlmClient = OpenAiCompatibleLlmClient()
    val asrQueue: AsrQueueCoordinator = AsrQueueCoordinator(
        context = context,
        database = database,
        preferences = preferences,
        secretStore = secretStore,
        baiduAsrClient = baiduAsrClient,
        openAiAsrClient = openAiAsrClient,
    )
    val digestJournal: DigestJournal = DigestJournal(database.memoryDao())
    val localDigest: LocalDigestCoordinator = LocalDigestCoordinator(
        context = context,
        database = database,
        digestJournal = digestJournal,
        preferences = preferences,
        secretStore = secretStore,
        cloudClient = openAiLlmClient,
    )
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
        if (getProcessName() != packageName) return

        container = AppContainer(this)
        // 注意：OggCrashGuard 哨兵巡检仅在 `:capture` 进程独占执行，防止主进程冷启动误删正在编码的活哨兵！
        ensureNotificationChannels(this)
        CaptureBridge.connect(this)
        container.asrQueue.start()
        AudioRetentionWorker.schedulePeriodic(this)
    }

    companion object {
        const val CHANNEL_CAPTURE = "daytalk_capture_ongoing_v2"
        const val CHANNEL_ALERT = "daytalk_capture_alert"

        fun ensureNotificationChannels(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // 清理旧版 IMPORTANCE_MIN 渠道，升级为 IMPORTANCE_LOW 提升 ColorOS/国产 ROM 前台服务存活权重
            runCatching { nm.deleteNotificationChannel("daytalk_capture_ongoing") }
            val ongoing = NotificationChannel(
                CHANNEL_CAPTURE,
                context.getString(R.string.channel_capture_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = context.getString(R.string.channel_capture_desc)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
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
