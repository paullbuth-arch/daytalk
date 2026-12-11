package com.daytalk.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.daytalk.app.audio.CaptureBridge
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.KeepAliveHelper
import com.daytalk.app.ui.DayTalkAppScreen
import com.daytalk.app.ui.theme.DayTalkTheme
import com.daytalk.app.ui.theme.paletteFor

class MainActivity : ComponentActivity() {
    @Volatile private var excludeFromRecentsFlag: Boolean = false
    private var autoStartCaptureSignal by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        val container = (application as DayTalkApp).container
        val launchDigest = intent?.getBooleanExtra("run_digest", false) == true
        if (intent?.getBooleanExtra(EXTRA_AUTO_START_CAPTURE, false) == true) {
            autoStartCaptureSignal++
        }
        // 秒级重连已在独立 `:capture` 进程持续录音的前台服务（若未开录则静默零拉起）
        CaptureBridge.connect(applicationContext)

        setContent {
            val settings by container.preferences.settings.collectAsState(initial = DayTalkSettings())
            val isDark = paletteFor(settings.themeStyle).isDark

            LaunchedEffect(settings.excludeFromRecents) {
                excludeFromRecentsFlag = settings.excludeFromRecents
                KeepAliveHelper.applyExcludeFromRecents(this@MainActivity, settings.excludeFromRecents)
            }

            LaunchedEffect(settings.captureMode, settings.playbackPolicy, settings.dayBoundaryHour) {
                CaptureBridge.syncConfig(applicationContext, settings)
            }

            DisposableEffect(isDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (isDark) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                    },
                )
                onDispose {}
            }
            DayTalkTheme(style = settings.themeStyle) {
                DayTalkAppScreen(
                    container = container,
                    settings = settings,
                    initialTab = if (launchDigest) 1 else 0,
                    autoTriggerDigest = launchDigest,
                    autoStartCaptureSignal = autoStartCaptureSignal,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_START_CAPTURE, false)) {
            autoStartCaptureSignal++
        }
    }

    override fun onResume() {
        super.onResume()
        CaptureBridge.connect(applicationContext)
        KeepAliveHelper.applyExcludeFromRecents(this, excludeFromRecentsFlag)
    }

    override fun onPause() {
        KeepAliveHelper.applyExcludeFromRecents(this, excludeFromRecentsFlag)
        super.onPause()
    }

    companion object {
        const val EXTRA_AUTO_START_CAPTURE = "auto_start_capture"
    }
}
