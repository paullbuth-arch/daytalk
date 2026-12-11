package com.daytalk.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daytalk.app.AppContainer
import com.daytalk.app.asr.LocalAsrModelCatalog
import com.daytalk.app.asr.ModelInstallStatus
import com.daytalk.app.audio.CaptureRunState
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LocalModelTier
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.llm.LocalLlmModelRegistry
import com.daytalk.app.ui.components.DotMatrixText
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.MiniLyricsPlayerBar
import com.daytalk.app.ui.components.SogasoAtmosphericBackground
import com.daytalk.app.ui.components.SogasoCircularDock
import com.daytalk.app.ui.components.SogasoTriModePill
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayTalkAppScreen(
    container: AppContainer,
    settings: DayTalkSettings,
    initialTab: Int = 0,
    autoTriggerDigest: Boolean = false,
    autoStartCaptureSignal: Int = 0,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current

    var selectedTabIndex by rememberSaveable { mutableIntStateOf(initialTab) }
    var reviewInitialSubTab by rememberSaveable { mutableIntStateOf(0) }
    var showPrivacySheet by remember { mutableStateOf(false) }
    var showQuickNoteInput by remember { mutableStateOf(false) }
    var pendingBookmarkId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(autoTriggerDigest) {
        if (autoTriggerDigest) {
            selectedTabIndex = 1
            val today = LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
            container.localDigest.triggerDailyDigest(today, settings.localModelTier)
        }
    }

    val playerState by container.player.state.collectAsState()
    val captureSnap by CaptureService.snapshot.collectAsState()

    var hasMicPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { result ->
        hasMicPermission = result[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasMicPermission) {
            CaptureService.start(context)
        }
    }

    // 仅在前台且停留在「今天」页时开启 60ms 实时波形；其余时刻回落 240ms 低功耗批读
    DisposableEffect(lifecycleOwner, selectedTabIndex) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    hasMicPermission = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                    CaptureService.setWaveformObserved(context, selectedTabIndex == 0)
                }
                Lifecycle.Event.ON_PAUSE -> CaptureService.setWaveformObserved(context, false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        CaptureService.setWaveformObserved(context, selectedTabIndex == 0)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            CaptureService.setWaveformObserved(context, false)
        }
    }

    fun requestPermissionsAndStart() {
        val needed = buildList {
            if (!hasMicPermission) add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) {
            CaptureService.start(context)
        } else {
            permLauncher.launch(needed.toTypedArray())
        }
    }

    LaunchedEffect(autoStartCaptureSignal) {
        if (autoStartCaptureSignal > 0) {
            selectedTabIndex = 0
            requestPermissionsAndStart()
        }
    }

    fun triggerCenterOrbMark() {
        val now = System.currentTimeMillis()
        val logicalDate = LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
        scope.launch {
            val id = container.database.memoryDao().insertBookmark(
                BookmarkEntity(
                    createdAtMs = now,
                    logicalDate = logicalDate,
                    windowStartMs = now - 30_000L,
                    windowEndMs = now + 30_000L,
                    note = "",
                    source = "CENTER_ORB",
                ),
            )
            pendingBookmarkId = id
        }
        selectedTabIndex = 0
        showQuickNoteInput = true
    }

    Box(modifier = Modifier.fillMaxSize()) {
        SogasoAtmosphericBackground()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding(),
        ) {
            when (selectedTabIndex) {
                0 -> TimelineScreen(
                    container = container,
                    settings = settings,
                    hasMicPermission = hasMicPermission,
                    showQuickNoteInput = showQuickNoteInput,
                    pendingBookmarkId = pendingBookmarkId,
                    onDismissQuickNote = { showQuickNoteInput = false },
                    onStartCapture = ::requestPermissionsAndStart,
                    onOpenPrivacySheet = { showPrivacySheet = true },
                    onJumpToPromises = {
                        reviewInitialSubTab = 1
                        selectedTabIndex = 1
                    },
                )
                1 -> ReviewScreen(
                    container = container,
                    settings = settings,
                    initialSubTab = reviewInitialSubTab,
                    onOpenPrivacySheet = { showPrivacySheet = true },
                )
                2 -> RecallScreen(
                    container = container,
                    onOpenPrivacySheet = { showPrivacySheet = true },
                )
                else -> SettingsScreen(
                    container = container,
                    settings = settings,
                    onOpenPrivacySheet = { showPrivacySheet = true },
                )
            }
        }

        // 悬浮小宇宙歌词条 + Sogaso 5 孔圆形毛玻璃底栏（配柔和底部渐隐遮罩防文字穿帮）
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            palette.canvas.copy(alpha = 0.84f),
                            palette.canvas.copy(alpha = 0.96f),
                        ),
                    ),
                )
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, top = 22.dp, bottom = 12.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (playerState.active) {
                    MiniLyricsPlayerBar(
                        titleLine = playerState.titleLine,
                        subtitle = "${playerState.subtitle} · ${playerState.speed}×",
                        isPlaying = playerState.isPlaying,
                        progress = playerState.progress,
                        onTogglePlay = { container.player.togglePlayPause() },
                        onQuickMark = ::triggerCenterOrbMark,
                        onOpenDetail = { container.player.cycleSpeed() },
                    )
                }

                SogasoCircularDock(
                    selectedTabIndex = selectedTabIndex,
                    onSelectTab = { selectedTabIndex = it },
                    onCenterOrbClick = ::triggerCenterOrbMark,
                    isRecordingSpeech = captureSnap.runState == CaptureRunState.RECORDING_SPEECH,
                )
            }
        }

        if (showPrivacySheet) {
            ModalBottomSheet(
                onDismissRequest = { showPrivacySheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = palette.sheetBg,
            ) {
                LocalPrivacyAndModelSheet(
                    container = container,
                    settings = settings,
                    onClose = { showPrivacySheet = false },
                )
            }
        }
    }
}

@Composable
private fun LocalPrivacyAndModelSheet(
    container: AppContainer,
    settings: DayTalkSettings,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    val todayUsage by container.database.usageDao()
        .observeByDate(LogicalClock.todayLogicalDate(settings.dayBoundaryHour))
        .collectAsState(initial = null)
    val modelStates by container.asrModelManager.states.collectAsState()
    val asrQueueSnap by container.asrQueue.snapshot.collectAsState()
    val cloudCalls = todayUsage?.baiduCalls ?: 0

    LaunchedEffect(Unit) {
        container.asrModelManager.refreshAll()
        container.asrQueue.refreshModelFlags()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "🛡️ 全本地隐私护盾 & 离线模型中心",
            style = MaterialTheme.typography.titleMedium,
            color = palette.green,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            LiquidGlassCard(modifier = Modifier.weight(1f), cornerRadius = 20.dp) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DotMatrixText(text = cloudCalls.toString(), dotSize = 3.2.dp, color = palette.green)
                    Text("今日云端上传次数", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
            }
            LiquidGlassCard(modifier = Modifier.weight(1f), cornerRadius = 20.dp) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DotMatrixText(text = "02", dotSize = 3.2.dp, color = palette.textPrimary)
                    Text("仅麦 + 通知 2 权限", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
            }
        }

        Text(
            text = "本机 AI 大脑档位（100% 离线复盘与成长洞察）：",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )

        SogasoTriModePill(
            options = listOf("旗舰 12GB+ (Qwen3-4B)", "轻量 8GB (Qwen3-1.7B)"),
            selectedIndex = if (settings.localModelTier == LocalModelTier.FLAGSHIP_4B) 0 else 1,
            onSelect = { idx ->
                val tier = if (idx == 0) LocalModelTier.FLAGSHIP_4B else LocalModelTier.LITE_1_7B
                scope.launch { container.preferences.setLocalModelTier(tier) }
            },
        )

        val llmReady = remember(settings.localModelTier) {
            LocalLlmModelRegistry.resolveInstalledModelFile(context, settings.localModelTier) != null
        }
        val bgeReady = remember { LocalLlmModelRegistry.isBgeInstalled(context) }

        LiquidGlassCard(cornerRadius = 20.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ModelStatusRow(
                    name = "Silero VAD v6.2",
                    sub = "2.2 MB · 前端省电人声唤醒",
                    statusText = "已内置",
                    ready = true,
                    actionLabel = null,
                    onAction = null,
                )
                LocalAsrModelCatalog.allSpecs().forEach { spec ->
                    val st = modelStates[spec.id]
                    val installed = st?.status == ModelInstallStatus.INSTALLED ||
                        LocalAsrModelCatalog.isInstalled(context, spec)
                    val downloading = st?.status == ModelInstallStatus.DOWNLOADING
                    val statusText = when {
                        installed -> "已就绪"
                        downloading -> "${(st!!.progress * 100).toInt()}%"
                        st?.status == ModelInstallStatus.ERROR -> "重试"
                        spec.downloadable -> "下载"
                        else -> "待导入"
                    }
                    ModelStatusRow(
                        name = spec.displayName,
                        sub = if (downloading || st?.status == ModelInstallStatus.ERROR) {
                            st!!.detail
                        } else {
                            "${spec.approxSizeLabel} · ${spec.roleLabel}"
                        },
                        statusText = statusText,
                        ready = installed,
                        actionLabel = if (!installed && !downloading && spec.downloadable) statusText else null,
                        onAction = {
                            container.asrModelManager.downloadModel(spec) {
                                container.asrQueue.refreshModelFlags()
                                container.asrQueue.kick()
                            }
                        },
                    )
                }
                ModelStatusRow(
                    name = settings.localModelTier.llmName,
                    sub = "${settings.localModelTier.sizeHint} · 本机复盘与承诺提炼（闲置自动释内存）",
                    statusText = if (llmReady) "已就绪" else "待导入",
                    ready = llmReady,
                    actionLabel = null,
                    onAction = null,
                )
                ModelStatusRow(
                    name = "本机语义回忆索引",
                    sub = "24 MB · 离线语义检索与同音词飞轮",
                    statusText = if (bgeReady) "已就绪" else "已内置",
                    ready = true,
                    actionLabel = null,
                    onAction = null,
                )
            }
        }

        if (asrQueueSnap.senseVoiceReady && asrQueueSnap.pendingCount > 0) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .clickable { container.asrQueue.kick() }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "⚡ 立即本机转写剩余 ${asrQueueSnap.pendingCount} 段录音",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                )
            }
        }

        Text(
            text = "全链路支持飞行模式离线运行；所有文件存于私有目录（allowBackup=false），推理完独立子进程自动释放内存。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
private fun ModelStatusRow(
    name: String,
    sub: String,
    statusText: String,
    ready: Boolean,
    actionLabel: String?,
    onAction: (() -> Unit)?,
) {
    val palette = LocalSogasoPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
            Text(name, style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
        if (actionLabel != null && onAction != null) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accent, RoundedCornerShape(999.dp))
                    .clickable(onClick = onAction)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text(actionLabel, style = MaterialTheme.typography.labelMedium, color = palette.accent)
            }
        } else {
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium,
                color = if (ready) palette.green else palette.accent,
            )
        }
    }
}
