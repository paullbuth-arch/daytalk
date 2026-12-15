package com.daytalk.app.audio

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.daytalk.app.DayTalkApp
import com.daytalk.app.MainActivity

/**
 * 100% 合规的开机 / 升级恢复提醒接收器：
 * - Android 14+ 严格禁止从 `BOOT_COMPLETED` 后台直接静默拉起 `microphone` 前台服务；
 * - 若重启前 DayTalk 处于伴随记录状态 (`wasActive == true`)，本接收器立即发送一条高优恢复通知，
 *   用户点一下即可一键无缝续录，绝不出现「以为在录其实重启后断了」的静默失效。
 */
class BootRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        val rt = CaptureRuntimeConfig.read(context)
        // 清理残留的 liveRunning 标记（重启后进程已不存在），但保留 wasActive 与 lastHeartbeatMs 供补记缺口
        if (rt.liveRunning) {
            CaptureRuntimeConfig.update(context) {
                it.copy(liveRunning = false, liveRunState = CaptureRunState.STOPPED)
            }
        }
        DayTalkTileService.requestTileSync(context)

        if (!rt.wasActive) return

        DayTalkApp.ensureNotificationChannels(context)
        val resumeIntent = Intent(context, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_AUTO_START_CAPTURE, true)
        }
        val pi = PendingIntent.getActivity(
            context,
            3001,
            resumeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(context, DayTalkApp.CHANNEL_ALERT)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("DayTalk · 手机已重启，点此恢复今日伴随")
            .setContentText("上次处于「${rt.captureMode.label}」状态 · 点击通知或打开 App 自动继续本地记录")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setOngoing(true)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .addAction(0, "一键恢复监听", pi)
            .build()

        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID_BOOT_RECOVERY, notif)
        }
    }

    companion object {
        private const val NOTIFICATION_ID_BOOT_RECOVERY = 1003
    }
}
