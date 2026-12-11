package com.daytalk.app.audio

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.daytalk.app.MainActivity

/**
 * 系统下拉控制中心「DayTalk 伴随」快捷磁贴：
 * - 无需打开 App，下拉通知栏 1 秒查看是否正在记录并一键开关；
 * - 若因未授麦权或锁屏期 Android 14+ 限制无法直接拉起麦克风前台服务，自动平滑打开主界面一键恢复。
 */
class DayTalkTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTileVisual()
    }

    override fun onClick() {
        super.onClick()
        val rt = CaptureRuntimeConfig.read(this)
        if (rt.liveRunning && rt.liveRunState != CaptureRunState.STOPPED) {
            CaptureService.stop(this)
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                label = "DayTalk 伴随"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    subtitle = "点击开启"
                }
                updateTile()
            }
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            val started = runCatching {
                CaptureService.start(this)
                true
            }.getOrDefault(false)
            if (started) {
                qsTile?.apply {
                    state = Tile.STATE_ACTIVE
                    label = "DayTalk 伴随中"
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        subtitle = rt.captureMode.label
                    }
                    updateTile()
                }
                return
            }
        }

        openMainToStartCapture()
    }

    private fun refreshTileVisual() {
        val tile = qsTile ?: return
        val rt = CaptureRuntimeConfig.read(this)
        val active = rt.liveRunning && rt.liveRunState != CaptureRunState.STOPPED
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (active) "DayTalk 伴随中" else "DayTalk 伴随"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (active) {
                "${rt.liveRunState.label} · ${rt.captureMode.label}"
            } else {
                "点击开启"
            }
        }
        tile.updateTile()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openMainToStartCapture() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_AUTO_START_CAPTURE, true)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this,
                2001,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            runCatching { startActivityAndCollapse(pi) }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startActivityAndCollapse(intent) }
        }
    }

    companion object {
        fun requestTileSync(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, DayTalkTileService::class.java),
                )
            }
        }
    }
}
