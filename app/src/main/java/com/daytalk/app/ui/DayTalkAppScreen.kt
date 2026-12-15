package com.daytalk.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daytalk.app.AppContainer
import com.daytalk.app.asr.AsrModelManager
import com.daytalk.app.asr.LocalAsrModelCatalog
import com.daytalk.app.asr.LocalAsrModelSpec
import com.daytalk.app.asr.ModelInstallStatus
import com.daytalk.app.asr.QnnNpuProbeCache
import com.daytalk.app.audio.CaptureRunState
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LocalModelTier
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.llm.LocalLlmModelRegistry
import com.daytalk.app.ui.components.GlyvaLiquidCoralButton
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.MiniLyricsPlayerBar
import com.daytalk.app.ui.components.ModernMetricText
import com.daytalk.app.ui.components.SogasoAtmosphericBackground
import com.daytalk.app.ui.components.SogasoCircularDock
import com.daytalk.app.ui.components.SogasoSparkleIcon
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
    var pendingStartMode by remember { mutableStateOf<CaptureMode?>(null) }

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
            CaptureService.start(context, pendingStartMode)
            pendingStartMode = null
        }
    }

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

    fun requestPermissionsAndStart(mode: CaptureMode? = null) {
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
            CaptureService.start(context, mode)
        } else {
            pendingStartMode = mode
            permLauncher.launch(needed.toTypedArray())
        }
    }

    LaunchedEffect(autoStartCaptureSignal) {
        if (autoStartCaptureSignal > 0) {
            selectedTabIndex = 0
            requestPermissionsAndStart(null)
        }
    }

    fun toggleCaptureFromDock() {
        if (captureSnap.runState == CaptureRunState.STOPPED) {
            requestPermissionsAndStart(settings.captureMode)
        } else {
            CaptureService.togglePause(context)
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
        SogasoAtmosphericBackground(
            showHeroBackdrop = (selectedTabIndex == 0) && settings.heroBackdropEnabled,
            isRecordingSpeech = captureSnap.runState == CaptureRunState.RECORDING_SPEECH,
        )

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
                    onQuickMark = ::triggerCenterOrbMark,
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
                    settings = settings,
                    onOpenPrivacySheet = { showPrivacySheet = true },
                )
                else -> SettingsScreen(
                    container = container,
                    settings = settings,
                    onOpenPrivacySheet = { showPrivacySheet = true },
                )
            }
        }

        // 悬浮精听播放器 + 现代悬浮底栏
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.Transparent,
                            palette.canvas.copy(alpha = 0.88f),
                            palette.canvas.copy(alpha = 0.98f),
                        ),
                    ),
                )
                .navigationBarsPadding()
                .padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 10.dp),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (playerState.active) {
                    MiniLyricsPlayerBar(
                        titleLine = playerState.titleLine,
                        subtitle = playerState.subtitle,
                        isPlaying = playerState.isPlaying,
                        progress = playerState.progress,
                        positionMs = playerState.positionMs,
                        durationMs = playerState.durationMs,
                        speed = playerState.speed,
                        onTogglePlay = { container.player.togglePlayPause() },
                        onSeekFraction = { container.player.seekToFraction(it) },
                        onSeekBack10s = { container.player.seekBy(-10_000L) },
                        onQuickMark = ::triggerCenterOrbMark,
                        onOpenDetail = { container.player.cycleSpeed() },
                        onClose = { container.player.stopAndDismiss() },
                    )
                }

                SogasoCircularDock(
                    selectedTabIndex = selectedTabIndex,
                    onSelectTab = { selectedTabIndex = it },
                    onCenterOrbClick = ::toggleCaptureFromDock,
                    onCenterOrbLongClick = ::triggerCenterOrbMark,
                    isListeningActive = captureSnap.runState == CaptureRunState.LISTENING ||
                        captureSnap.runState == CaptureRunState.RECORDING_SPEECH,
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

    val cloudAsrCalls = todayUsage?.baiduCalls ?: 0
    val cloudTokensK = (((todayUsage?.deepseekInputTokens ?: 0L) + (todayUsage?.deepseekOutputTokens ?: 0L)) / 1000L)
    var importTargetSpec by remember { mutableStateOf<LocalAsrModelSpec?>(null) }

    val asrImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        val target = importTargetSpec
        if (target != null && uris.isNotEmpty()) {
            scope.launch {
                runCatching { container.asrModelManager.importAsrFilesFromUris(target, uris) }
                    .onSuccess { msg ->
                        container.asrQueue.refreshModelFlags()
                        container.asrQueue.kick(forceImmediate = true)
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    val llmImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching { container.asrModelManager.importLlmModelFromUri(settings.localModelTier, uri) }
                    .onSuccess { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
                    .onFailure { err -> Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    LaunchedEffect(Unit) {
        container.asrModelManager.refreshAll()
        container.asrQueue.refreshModelFlags()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "模型中心 & 隐私状态",
            style = MaterialTheme.typography.titleMedium,
            color = palette.textPrimary,
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            LiquidGlassCard(modifier = Modifier.weight(1f), cornerRadius = 16.dp) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ModernMetricText(
                        text = if (settings.cloudLlmEnabled || settings.cloudAsrEnabled) "云+本地" else "纯离线",
                        fontSize = 20.sp,
                        color = if (settings.cloudLlmEnabled || settings.cloudAsrEnabled) palette.accent else palette.green,
                    )
                    Text(
                        text = if (settings.cloudLlmEnabled || settings.cloudAsrEnabled) {
                            "云端今日 ${cloudAsrCalls}次 / ${cloudTokensK}k tok"
                        } else {
                            "今日云端 0 上传 · 飞行模式可用"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
            }
            LiquidGlassCard(modifier = Modifier.weight(1f), cornerRadius = 16.dp) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ModernMetricText(text = "02", fontSize = 22.sp, color = palette.textPrimary)
                    Text("仅麦克风 + 通知 2 权限", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
            }
        }

        val recommendedSpecs = remember { LocalAsrModelCatalog.recommendedSpecs() }
        val bundledSpecs = remember { LocalAsrModelCatalog.bundledSpecs() }
        val advancedSpecs = remember { LocalAsrModelCatalog.advancedSpecs() }
        val experimentalSpecs = remember { LocalAsrModelCatalog.experimentalSpecs() }
        val hasQnnHardware = remember { LocalAsrModelCatalog.hasQnnRuntimeLibs(context) }
        val qnnBlockedOnDevice = remember { QnnNpuProbeCache.isDisabled(context) }
        var showAdvancedAsr by remember { mutableStateOf(false) }
        var showExperimentalQnn by remember { mutableStateOf(false) }

        val missingStarterSpecs = recommendedSpecs.filter { spec ->
            val st = modelStates[spec.id]
            !(st?.status == ModelInstallStatus.INSTALLED || LocalAsrModelCatalog.isInstalled(context, spec))
        }
        val starterDownloading = recommendedSpecs.any { modelStates[it.id]?.status == ModelInstallStatus.DOWNLOADING }

        if (missingStarterSpecs.isNotEmpty()) {
            GlyvaLiquidCoralButton(
                text = if (starterDownloading) "正在下载基础语音包…" else "一键下载推荐基础包（约 257 MB）",
                onClick = {
                    if (!starterDownloading) {
                        container.asrModelManager.downloadStarterPack {
                            container.asrQueue.refreshModelFlags()
                            container.asrQueue.kick(forceImmediate = true)
                        }
                    }
                },
                leadingIcon = { SogasoSparkleIcon(color = Color.White, size = 16.dp) },
            )
        }

        Text(
            text = "推荐必装 & 已内置核心组件（装完即可全离线转写与声纹认人）",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )

        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ModelStatusRow(
                    name = "Silero VAD v6.2",
                    sub = "2.2 MB · 内置组件 · 前端省电人声唤醒",
                    ready = true,
                    statusLabel = "已内置",
                    primaryAction = null,
                    secondaryAction = null,
                )
                bundledSpecs.forEach { spec ->
                    HorizontalDivider(color = palette.rimSoft)
                    ModelStatusRow(
                        name = spec.displayName,
                        sub = "${spec.approxSizeLabel} · ${spec.roleLabel}",
                        ready = true,
                        statusLabel = "已内置",
                        primaryAction = null,
                        secondaryAction = null,
                    )
                }
                recommendedSpecs.forEach { spec ->
                    HorizontalDivider(color = palette.rimSoft)
                    AsrSpecModelRow(
                        spec = spec,
                        state = modelStates[spec.id],
                        isInstalledNow = LocalAsrModelCatalog.isInstalled(context, spec),
                        container = container,
                        onPickImport = {
                            importTargetSpec = spec
                            asrImportLauncher.launch(arrayOf("*/*"))
                        },
                    )
                }
            }
        }

        Text(
            text = "本机离线保底大模型（若已填云端 Key 可不下载；飞行模式离线复盘推荐 4B）",
            style = MaterialTheme.typography.labelMedium,
            color = palette.textSecondary,
        )

        SogasoTriModePill(
            options = listOf("4B 保底(推荐)", "智能 4B/9B", "轻量 1.7B"),
            selectedIndex = when (settings.localModelTier) {
                LocalModelTier.FLAGSHIP_4B -> 0
                LocalModelTier.ULTRA_9B -> 1
                LocalModelTier.LITE_1_7B -> 2
            },
            onSelect = { idx ->
                val tier = when (idx) {
                    0 -> LocalModelTier.FLAGSHIP_4B
                    1 -> LocalModelTier.ULTRA_9B
                    else -> LocalModelTier.LITE_1_7B
                }
                scope.launch { container.preferences.setLocalModelTier(tier) }
            },
        )

        val llmId = AsrModelManager.llmStateId(settings.localModelTier)
        val llmState = modelStates[llmId]
        val llmInstalled = llmState?.status == ModelInstallStatus.INSTALLED ||
            LocalLlmModelRegistry.isTierInstalled(context, settings.localModelTier)
        val llmDownloading = llmState?.status == ModelInstallStatus.DOWNLOADING

        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ModelStatusRow(
                    name = settings.localModelTier.llmName,
                    sub = if (llmDownloading || llmState?.status == ModelInstallStatus.ERROR) {
                        llmState!!.detail
                    } else {
                        "${settings.localModelTier.sizeHint} · 支持断点下载或导入 .gguf"
                    },
                    ready = llmInstalled,
                    statusLabel = if (llmInstalled) "已就绪" else if (llmDownloading) "${(llmState!!.progress * 100).toInt()}%" else "未安装",
                    primaryAction = when {
                        llmDownloading -> "暂停" to { container.asrModelManager.cancelDownload(llmId) }
                        !llmInstalled -> "下载" to { container.asrModelManager.downloadLlmModel(settings.localModelTier) }
                        else -> "删除" to { container.asrModelManager.deleteLlmModel(settings.localModelTier) }
                    },
                    secondaryAction = if (!llmInstalled && !llmDownloading) {
                        "导入 .gguf" to { llmImportLauncher.launch(arrayOf("*/*")) }
                    } else {
                        null
                    },
                )
            }
        }

        // 进阶与方言语音引擎（默认折叠，全部支持在线一键下载）
        val advancedInstalledCount = advancedSpecs.count { spec ->
            modelStates[spec.id]?.status == ModelInstallStatus.INSTALLED || LocalAsrModelCatalog.isInstalled(context, spec)
        }
        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvancedAsr = !showAdvancedAsr },
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "进阶 / 方言 / 精校语音引擎（按需下载）",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "粤语方言 Fun-ASR、语义高精度 0.6B、单句精校 1.7B、实时字幕",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                    Text(
                        text = "已装 $advancedInstalledCount/${advancedSpecs.size} ${if (showAdvancedAsr) "▴" else "▾"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.accent,
                    )
                }
                if (showAdvancedAsr) {
                    advancedSpecs.forEach { spec ->
                        HorizontalDivider(color = palette.rimSoft)
                        AsrSpecModelRow(
                            spec = spec,
                            state = modelStates[spec.id],
                            isInstalledNow = LocalAsrModelCatalog.isInstalled(context, spec),
                            container = container,
                            onPickImport = {
                                importTargetSpec = spec
                                asrImportLauncher.launch(arrayOf("*/*"))
                            },
                        )
                    }
                }
            }
        }

        // 实验性高通 QNN NPU（折叠置于最底部；绝大多数零售 ROM 受 SELinux 限制不可用，不干扰普通用户）
        if (hasQnnHardware) {
            LiquidGlassCard(cornerRadius = 16.dp) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showExperimentalQnn = !showExperimentalQnn },
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "实验性 · 高通 QNN NPU 加速（支持一键下载）",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.textSecondary,
                            )
                            Text(
                                text = if (qnnBlockedOnDevice) {
                                    "已检测到本机系统 SELinux 拦截 DSP，已自动启用 SenseVoice CPU"
                                } else {
                                    "支持从仓库 Release 一键在线下载（仅开放 DSP 权限的骁龙 ROM 可生效）"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textTertiary,
                            )
                        }
                        Text(
                            text = if (showExperimentalQnn) "收起 ▴" else "详情 ▾",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.textTertiary,
                        )
                    }
                    if (showExperimentalQnn) {
                        experimentalSpecs.forEach { spec ->
                            HorizontalDivider(color = palette.rimSoft)
                            AsrSpecModelRow(
                                spec = spec,
                                state = modelStates[spec.id],
                                isInstalledNow = LocalAsrModelCatalog.isInstalled(context, spec),
                                container = container,
                                onPickImport = {
                                    importTargetSpec = spec
                                    asrImportLauncher.launch(arrayOf("*/*"))
                                },
                            )
                        }
                    }
                }
            }
        }

        if ((asrQueueSnap.senseVoiceReady || settings.cloudAsrEnabled) && asrQueueSnap.pendingCount > 0) {
            GlyvaLiquidCoralButton(
                text = "立即转写剩余 ${asrQueueSnap.pendingCount} 段录音",
                onClick = { container.asrQueue.kick(forceImmediate = true) },
                leadingIcon = { SogasoSparkleIcon(color = Color.White, size = 16.dp) },
            )
        }

        Text(
            text = "默认全程支持飞行模式离线运行；所有模型与音频存于私有目录（allowBackup=false），可选云端仅在用户主动开启并填写密钥后触发。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textTertiary,
        )
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
private fun AsrSpecModelRow(
    spec: LocalAsrModelSpec,
    state: com.daytalk.app.asr.ModelDownloadState?,
    isInstalledNow: Boolean,
    container: AppContainer,
    onPickImport: () -> Unit,
) {
    val installed = state?.status == ModelInstallStatus.INSTALLED || isInstalledNow
    val downloading = state?.status == ModelInstallStatus.DOWNLOADING
    ModelStatusRow(
        name = spec.displayName,
        sub = if (downloading || state?.status == ModelInstallStatus.ERROR) {
            state!!.detail
        } else {
            "${spec.approxSizeLabel} · ${spec.roleLabel}"
        },
        ready = installed,
        statusLabel = when {
            installed && spec.bundled -> "已内置"
            installed -> "已就绪"
            downloading -> "${(state!!.progress * 100).toInt()}%"
            else -> "未安装"
        },
        primaryAction = when {
            spec.bundled -> null
            downloading -> "暂停" to { container.asrModelManager.cancelDownload(spec.id) }
            !installed && spec.downloadable -> "下载" to {
                container.asrModelManager.downloadModel(spec) {
                    container.asrQueue.refreshModelFlags()
                    container.asrQueue.kick(forceImmediate = true)
                }
            }
            !installed -> "导入" to onPickImport
            else -> "删除" to {
                container.asrModelManager.deleteAsrModel(spec) {
                    container.asrQueue.refreshModelFlags()
                }
            }
        },
        secondaryAction = if (!spec.bundled && !installed && !downloading && spec.downloadable) {
            "导入" to onPickImport
        } else {
            null
        },
    )
}

@Composable
private fun ModelStatusRow(
    name: String,
    sub: String,
    ready: Boolean,
    statusLabel: String,
    primaryAction: Pair<String, () -> Unit>?,
    secondaryAction: Pair<String, () -> Unit>?,
) {
    val palette = LocalSogasoPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(name, style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                Text(
                    text = statusLabel,
                    fontSize = 10.5.sp,
                    color = if (ready) palette.green else palette.textTertiary,
                )
            }
            Text(sub, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (secondaryAction != null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(palette.glassElevated)
                        .border(1.dp, palette.rimSoft, RoundedCornerShape(9.dp))
                        .clickable(onClick = secondaryAction.second)
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                ) {
                    Text(secondaryAction.first, fontSize = 11.sp, color = palette.textPrimary)
                }
            }
            if (primaryAction != null) {
                val isDestructive = primaryAction.first == "删除"
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (isDestructive) palette.glassElevated else palette.accentSoft)
                        .border(
                            1.dp,
                            if (isDestructive) palette.rose.copy(alpha = 0.4f) else palette.accent.copy(alpha = 0.6f),
                            RoundedCornerShape(9.dp),
                        )
                        .clickable(onClick = primaryAction.second)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = primaryAction.first,
                        fontSize = 11.sp,
                        color = if (isDestructive) palette.rose else palette.accent,
                    )
                }
            }
        }
    }
}
