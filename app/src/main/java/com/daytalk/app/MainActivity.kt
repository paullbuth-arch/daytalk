package com.daytalk.app

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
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
import androidx.lifecycle.lifecycleScope
import com.daytalk.app.asr.ExternalAudioImporter
import com.daytalk.app.audio.CaptureBridge
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.KeepAliveHelper
import com.daytalk.app.core.ScheduledDigestWorker
import com.daytalk.app.ui.DayTalkAppScreen
import com.daytalk.app.ui.theme.DayTalkTheme
import com.daytalk.app.ui.theme.paletteFor
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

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
        if (BuildConfig.DEBUG && intent?.getBooleanExtra("run_live_verify", false) == true) {
            val setTier9B = intent.getBooleanExtra("set_tier_9b", false)
            lifecycleScope.launch {
                com.daytalk.app.diagnostics.DebugLiveVerifier.runAll(applicationContext, container, setTier9B)
            }
        }
        if (intent?.getBooleanExtra(EXTRA_AUTO_START_CAPTURE, false) == true) {
            autoStartCaptureSignal++
        }
        handleIncomingAudioShare(intent, container)
        CaptureBridge.connect(applicationContext)

        setContent {
            val settings by container.preferences.settings.collectAsState(initial = DayTalkSettings())
            val isDark = paletteFor(settings.themeStyle).isDark

            LaunchedEffect(settings.excludeFromRecents) {
                excludeFromRecentsFlag = settings.excludeFromRecents
                KeepAliveHelper.applyExcludeFromRecents(this@MainActivity, settings.excludeFromRecents)
            }

            LaunchedEffect(
                settings.captureMode,
                settings.playbackPolicy,
                settings.audioInputMode,
                settings.streamingCaptionEnabled,
                settings.dayBoundaryHour,
            ) {
                CaptureBridge.syncConfig(applicationContext, settings)
            }

            LaunchedEffect(settings.autoDigestIntervalHours) {
                ScheduledDigestWorker.syncSchedule(applicationContext, settings.autoDigestIntervalHours)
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
        val container = (application as DayTalkApp).container
        handleIncomingAudioShare(intent, container)
    }

    private fun handleIncomingAudioShare(intent: Intent?, container: AppContainer) {
        if (intent?.action != Intent.ACTION_SEND) return
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        } ?: return
        lifecycleScope.launch {
            runCatching {
                val boundary = container.preferences.settings.first().dayBoundaryHour
                val res = ExternalAudioImporter.importFromUri(applicationContext, container.database, uri, boundary)
                container.asrQueue.kick(forceImmediate = true)
                Toast.makeText(
                    this@MainActivity,
                    "已导入外部录音「${res.fileName}」，正在排队转写",
                    Toast.LENGTH_LONG,
                ).show()
            }.onFailure { err ->
                Toast.makeText(this@MainActivity, "导入录音失败：${err.message}", Toast.LENGTH_LONG).show()
            }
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
