package com.daytalk.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.AppContainer
import com.daytalk.app.asr.ExternalAudioImporter
import com.daytalk.app.audio.CaptureRunState
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.core.MarkdownDiaryExporter
import com.daytalk.app.core.PrivacyQuickEraser
import com.daytalk.app.data.AudioChunkEntity
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.HotwordEntity
import com.daytalk.app.data.SpeakerEntity
import com.daytalk.app.data.TranscriptLineEntity
import com.daytalk.app.ui.components.DotMatrixText
import com.daytalk.app.ui.components.GlyvaBellIcon
import com.daytalk.app.ui.components.GlyvaGlassIconButton
import com.daytalk.app.ui.components.GlyvaLiquidCoralButton
import com.daytalk.app.ui.components.GlyvaLuminousRulerCard
import com.daytalk.app.ui.components.GlyvaMultiTrackEqualizer
import com.daytalk.app.ui.components.GlyvaOpticalDotsIcon
import com.daytalk.app.ui.components.GlyvaQuarterRadarCard
import com.daytalk.app.ui.components.GlyvaStatusPill
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.LuminousAcousticCurve
import com.daytalk.app.ui.components.SogasoSparkleIcon
import com.daytalk.app.ui.components.SogasoTriModePill
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimelineScreen(
    container: AppContainer,
    settings: DayTalkSettings,
    hasMicPermission: Boolean,
    showQuickNoteInput: Boolean,
    pendingBookmarkId: Long?,
    onDismissQuickNote: () -> Unit,
    onStartCapture: (CaptureMode?) -> Unit,
    onOpenPrivacySheet: () -> Unit,
    onJumpToPromises: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    val captureSnap by CaptureService.snapshot.collectAsState()
    val todayDate = remember(settings.dayBoundaryHour) {
        LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
    }
    val recordedDates by container.database.audioChunkDao()
        .observeDistinctLogicalDates()
        .collectAsState(initial = emptyList())
    val availableDates = remember(todayDate, recordedDates) {
        (listOf(todayDate) + recordedDates).distinct()
    }
    var selectedDate by remember(todayDate) { mutableStateOf(todayDate) }
    val logicalDate = if (selectedDate in availableDates) selectedDate else todayDate
    val currentDateIdx = availableDates.indexOf(logicalDate).coerceAtLeast(0)
    val isViewingToday = logicalDate == todayDate

    val chunks by container.database.audioChunkDao()
        .observeByLogicalDate(logicalDate)
        .collectAsState(initial = emptyList())
    val lines by container.database.transcriptDao()
        .observeByLogicalDate(logicalDate)
        .collectAsState(initial = emptyList())
    val conversationGroups = remember(lines) { TimelineGrouper.groupLines(lines) }
    val events by container.database.memoryDao()
        .observeEventsByDate(logicalDate)
        .collectAsState(initial = emptyList())
    val allItems by container.database.memoryDao()
        .observeAllItems()
        .collectAsState(initial = emptyList())
    val dayBookmarks by container.database.memoryDao()
        .observeBookmarksByDate(logicalDate)
        .collectAsState(initial = emptyList())
    val speakers by container.database.memoryDao()
        .observeSpeakers()
        .collectAsState(initial = emptyList())
    val captureGaps by container.database.memoryDao()
        .observeCaptureGapsByDate(logicalDate)
        .collectAsState(initial = emptyList())
    val todayUsage by container.database.usageDao()
        .observeByDate(todayDate)
        .collectAsState(initial = null)
    val asrQueueSnap by container.asrQueue.snapshot.collectAsState()

    var showEventsView by remember { mutableStateOf(false) }
    var selectedSlot by remember { mutableIntStateOf(3) }
    var quickNoteText by remember { mutableStateOf("") }
    var editingLine by remember { mutableStateOf<TranscriptLineEntity?>(null) }
    var showBookmarksSheet by remember { mutableStateOf(false) }
    var showQuickEraseSheet by remember { mutableStateOf(false) }

    val importAudioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    ExternalAudioImporter.importFromUri(context, container.database, uri, settings.dayBoundaryHour)
                }.onSuccess { res ->
                    container.asrQueue.kick(forceImmediate = true)
                    Toast.makeText(context, "已导入「${res.fileName}」，正在排队转写", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val slotLabels = remember { listOf("06:00", "09:00", "12:00", "15:00", "18:00", "21:00", "00:00") }
    val slotMinutes = remember(chunks) {
        val bins = FloatArray(7)
        for (c in chunks) {
            val h = LogicalClock.hourOf(c.startAtMs)
            val idx = when (h) {
                in 4..7 -> 0
                in 8..10 -> 1
                in 11..13 -> 2
                in 14..16 -> 3
                in 17..19 -> 4
                in 20..22 -> 5
                else -> 6
            }
            bins[idx] += c.durationMs / 60_000f
        }
        bins.toList()
    }
    val totalMinutes = remember(chunks) {
        val totalMs = chunks.sumOf { it.durationMs }
        if (totalMs <= 0L) 0 else ((totalMs + 30_000L) / 60_000L).toInt().coerceAtLeast(1)
    }
    val selectedMinDisplay = remember(slotMinutes, selectedSlot, totalMinutes) {
        val v = slotMinutes.getOrElse(selectedSlot) { 0f }
        if (v > 0f) kotlin.math.round(v).toInt().coerceAtLeast(1) else totalMinutes
    }

    val openPromises = remember(allItems) {
        allItems.count { (it.kind == "MY_PROMISE" || it.kind == "THEIR_PROMISE" || it.kind == "TODO") && it.status != "DONE" }
    }
    val openConfusions = remember(allItems) {
        allItems.count { it.kind == "CONFUSION" && it.status != "DONE" }
    }

    val singleBanner: String? = when {
        !hasMicPermission -> "点下方「省电守候」授予麦克风权限，即可开启全天候安静守护"
        captureSnap.warningBanner != null -> captureSnap.warningBanner
        else -> null
    }

    val isServiceActive = captureSnap.runState != CaptureRunState.STOPPED
    val isListeningLive = captureSnap.runState == CaptureRunState.RECORDING_SPEECH ||
        captureSnap.runState == CaptureRunState.LISTENING

    val triSelectedIdx = when {
        captureSnap.runState == CaptureRunState.STOPPED || captureSnap.runState == CaptureRunState.PAUSED_USER -> 2
        settings.captureMode == CaptureMode.CONTINUOUS_HIFI -> 1
        else -> 0
    }

    val statusHeadline = when (captureSnap.runState) {
        CaptureRunState.RECORDING_SPEECH -> "正在收音"
        CaptureRunState.LISTENING -> "静默守候中"
        CaptureRunState.PAUSED_USER -> "已暂停"
        CaptureRunState.PAUSED_PLAYBACK -> "外放暂停"
        CaptureRunState.PAUSED_CALL -> "通话中已让麦"
        CaptureRunState.PAUSED_SELF_PLAYBACK -> "回放中暂停"
        CaptureRunState.SILENCED_SYSTEM -> "麦被系统占用"
        CaptureRunState.STOPPED -> "未开启守护"
    }

    val isDualCloudEnabled = settings.cloudLlmEnabled || settings.cloudAsrEnabled
    val todayCloudCalls = (todayUsage?.baiduCalls ?: 0) + if ((todayUsage?.deepseekOutputTokens ?: 0L) > 0L) 1 else 0
    val transcribedPct = remember(chunks, asrQueueSnap.senseVoiceReady, settings.cloudAsrEnabled) {
        if (chunks.isEmpty()) {
            if (asrQueueSnap.senseVoiceReady || settings.cloudAsrEnabled) 100 else 0
        } else {
            val done = chunks.count { it.asrStatus == "DONE" || it.asrStatus == "SKIPPED_PLAYBACK" }
            ((done * 100f) / chunks.size).toInt().coerceIn(0, 100)
        }
    }
    val statusDotColor = when (captureSnap.runState) {
        CaptureRunState.RECORDING_SPEECH -> palette.accent
        CaptureRunState.LISTENING -> palette.green
        CaptureRunState.PAUSED_USER,
        CaptureRunState.PAUSED_PLAYBACK,
        CaptureRunState.PAUSED_CALL,
        CaptureRunState.PAUSED_SELF_PLAYBACK,
        -> palette.accentSecondary
        else -> palette.textTertiary
    }

    fun playLineAtExactOffset(line: TranscriptLineEntity, subtitleSuffix: String) {
        scope.launch {
            val chunk = container.database.audioChunkDao().getById(line.chunkId)
            if (chunk == null || chunk.audioDeleted) {
                Toast.makeText(context, "该段原声已按保留策略清理（文字已永久留存）", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val offsetMs = (line.startAtMs - chunk.startAtMs).coerceAtLeast(0L)
            container.player.playFile(
                filePath = chunk.filePath,
                titleLine = (line.cloudText ?: line.text).take(32),
                subtitle = "${LogicalClock.formatHms(line.startAtMs)} · $subtitleSuffix",
                seekToMs = offsetMs,
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 180.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Glyva 风格顶部悬浮圆形玻璃镜片栏（左：模型/隐私中枢，中：日期胶囊，右：待办与队列角标）
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlyvaGlassIconButton(onClick = onOpenPrivacySheet) {
                    GlyvaOpticalDotsIcon(color = palette.textPrimary, size = 18.dp)
                }

                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(if (palette.isDark) Color(0x661C1C22) else Color(0xE8FFFFFF))
                        .border(1.dp, palette.rimSoft, RoundedCornerShape(999.dp))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val hasOlder = currentDateIdx + 1 < availableDates.size
                    val hasNewer = currentDateIdx > 0
                    Text(
                        text = "‹",
                        fontSize = 15.sp,
                        color = if (hasOlder) palette.textPrimary else palette.textTertiary,
                        modifier = Modifier.clickable(enabled = hasOlder) {
                            selectedDate = availableDates[currentDateIdx + 1]
                        },
                    )
                    Text(
                        text = if (isViewingToday) "$logicalDate · 今天" else logicalDate,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Light,
                        color = palette.textPrimary,
                        modifier = Modifier.clickable { selectedDate = todayDate },
                    )
                    Text(
                        text = "›",
                        fontSize = 15.sp,
                        color = if (hasNewer) palette.textPrimary else palette.textTertiary,
                        modifier = Modifier.clickable(enabled = hasNewer) {
                            selectedDate = availableDates[currentDateIdx - 1]
                        },
                    )
                }

                GlyvaGlassIconButton(
                    badgeCount = openPromises + asrQueueSnap.pendingCount,
                    onClick = onJumpToPromises,
                ) {
                    GlyvaBellIcon(color = palette.textPrimary, size = 18.dp)
                }
            }
        }

        // 开放式轻细问候 + 实时采集状态胶囊（左侧留白排布，让右上 24H 钛灰声学时光透镜自然呼吸）
        item {
            Column(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = if (isViewingToday) "你好，\n24小时人生" else "时光档案，\n$logicalDate",
                    fontSize = 32.sp,
                    lineHeight = 38.sp,
                    fontWeight = FontWeight.Light,
                    letterSpacing = (-0.6).sp,
                    color = palette.textPrimary,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlyvaStatusPill(
                        text = "$statusHeadline · ${captureSnap.activeSourceLabel}",
                        dotColor = statusDotColor,
                        onClick = {
                            if (!isServiceActive) onStartCapture(settings.captureMode)
                            else CaptureService.togglePause(context)
                        },
                    )
                    GlyvaStatusPill(
                        text = if (isDualCloudEnabled) "双模" else "纯离线",
                        dotColor = if (isDualCloudEnabled) palette.accent else palette.green,
                        onClick = onOpenPrivacySheet,
                    )
                }
            }
        }

        if (singleBanner != null) {
            item {
                LiquidGlassCard(cornerRadius = 16.dp, highlightedBorder = true, translucentHero = true) {
                    Text(
                        text = singleBanner,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.accentSecondary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // Glyva 图 1 同款左右分栏精密微点阵读数 + 右侧多轨极细声波频谱
        item {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(
                    modifier = Modifier.weight(1.18f),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = if (captureSnap.isSpeakerPlaying) "外放中 · ${settings.playbackPolicy.label}" else "已录语段",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Light,
                        color = palette.textSecondary,
                    )
                    DotMatrixText(
                        text = "%02d".format(chunks.size),
                        dotSize = 2.0.dp,
                        color = palette.textPrimary.copy(alpha = 0.90f),
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DotMatrixText(
                            text = selectedMinDisplay.toString(),
                            dotSize = 4.0.dp,
                            color = palette.textPrimary,
                        )
                        Column(
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(bottom = 2.dp),
                        ) {
                            GlyvaStatusPill(
                                text = if (isListeningLive) "稳定" else "待机",
                                dotColor = statusDotColor,
                            )
                            Text(
                                text = "min · ${slotLabels[selectedSlot]}",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Light,
                                color = palette.textSecondary,
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier.weight(0.82f),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(
                        text = "原话句数 · ${settings.asrLanguage.label}",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Light,
                        color = palette.textSecondary,
                    )
                    DotMatrixText(
                        text = lines.size.toString(),
                        dotSize = 2.1.dp,
                        color = palette.textPrimary,
                    )
                    Spacer(Modifier.height(4.dp))
                    GlyvaMultiTrackEqualizer(
                        values = slotMinutes,
                        liveRms = captureSnap.liveRms,
                        isLive = isListeningLive,
                        framed = false,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // 悬浮发光声波折线（直接悬浮在暗场画布上，无厚重边框阻隔）
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                LuminousAcousticCurve(
                    values = slotMinutes,
                    selectedIndex = selectedSlot,
                    onSelectIndex = { selectedSlot = it },
                )
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    listOf("06:00", "12:00", "18:00", "00:00").forEach {
                        Text(it, fontSize = 10.5.sp, fontWeight = FontWeight.Light, color = palette.textTertiary)
                    }
                }
            }
        }

        // Glyva 图 1/4 双拼微仪器光学玻璃卡（左：1/4 雷达环，右：白光束刻度尺）
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                GlyvaQuarterRadarCard(
                    title = "承诺与盲区",
                    primaryMetric = "%02d".format(openPromises),
                    secondaryMetric = "%02d".format(openConfusions),
                    unitLabel = "待办 / 错题",
                    progress = if (openPromises + openConfusions == 0) 0.28f else ((openPromises + openConfusions).coerceAtMost(10) / 10f),
                    onClick = onJumpToPromises,
                    modifier = Modifier.weight(1f),
                )
                GlyvaLuminousRulerCard(
                    title = if (isDualCloudEnabled) "双模转写覆盖" else "本机离线覆盖",
                    percentText = "$transcribedPct%",
                    subtitle = if (asrQueueSnap.voiceprintReady) {
                        "声纹就绪 · 留存${settings.audioRetentionDays}天"
                    } else if (isDualCloudEnabled) {
                        "今日云端 ${todayCloudCalls}次 · 本地兜底"
                    } else {
                        "点此装声纹 · 留存${settings.audioRetentionDays}天"
                    },
                    ratio = transcribedPct / 100f,
                    onClick = onOpenPrivacySheet,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // 主控操作区：未开启时展示 Glyva 液态珊瑚主按钮；运行中展示模式胶囊 + 显式停止
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isServiceActive) {
                    GlyvaLiquidCoralButton(
                        text = "开启 24h 安静守护",
                        leadingIcon = { SogasoSparkleIcon(color = Color.White, size = 16.dp) },
                        onClick = { onStartCapture(settings.captureMode) },
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SogasoTriModePill(
                        options = listOf("省电守候", "专注会议", "暂停"),
                        selectedIndex = triSelectedIdx,
                        onSelect = { idx ->
                            when (idx) {
                                0 -> {
                                    scope.launch { container.preferences.setCaptureMode(CaptureMode.VAD_ECO) }
                                    if (captureSnap.runState == CaptureRunState.STOPPED) {
                                        onStartCapture(CaptureMode.VAD_ECO)
                                    } else if (captureSnap.runState == CaptureRunState.PAUSED_USER) {
                                        CaptureService.togglePause(context)
                                    }
                                }
                                1 -> {
                                    scope.launch { container.preferences.setCaptureMode(CaptureMode.CONTINUOUS_HIFI) }
                                    if (captureSnap.runState == CaptureRunState.STOPPED) {
                                        onStartCapture(CaptureMode.CONTINUOUS_HIFI)
                                    } else if (captureSnap.runState == CaptureRunState.PAUSED_USER) {
                                        CaptureService.togglePause(context)
                                    }
                                }
                                else -> {
                                    if (captureSnap.runState != CaptureRunState.STOPPED &&
                                        captureSnap.runState != CaptureRunState.PAUSED_USER
                                    ) {
                                        CaptureService.togglePause(context)
                                    }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    if (isServiceActive) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.glassElevated)
                                .border(1.dp, palette.rose.copy(alpha = 0.55f), RoundedCornerShape(999.dp))
                                .clickable { CaptureService.stop(context) }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("停止", style = MaterialTheme.typography.labelMedium, color = palette.rose)
                        }
                    }
                }
            }
        }

        // 快捷操作条：导入外部录音 / 书签 / 隐私急刹
        item {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuickActionPill("导入外部录音") {
                    importAudioLauncher.launch(arrayOf("audio/*"))
                }
                QuickActionPill("打点书签 (${dayBookmarks.size})") {
                    showBookmarksSheet = true
                }
                QuickActionPill("删最近录音") {
                    showQuickEraseSheet = true
                }
                if (asrQueueSnap.pendingCount > 0) {
                    QuickActionPill("立即转写 (${asrQueueSnap.pendingCount})", accent = true) {
                        container.asrQueue.kick(forceImmediate = true)
                    }
                }
            }
        }

        // 实时流式字幕条（仅当用户开启且引擎就绪时显示）
        if (settings.streamingCaptionEnabled && isListeningLive &&
            (captureSnap.streamingEngineReady || captureSnap.livePartialText.isNotEmpty() || captureSnap.liveRecentText.isNotEmpty())
        ) {
            item {
                LiquidGlassCard(
                    cornerRadius = 18.dp,
                    obsidianContrast = true,
                    highlightedBorder = captureSnap.livePartialText.isNotEmpty(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("实时流式字幕 · 本机", style = MaterialTheme.typography.labelMedium, color = palette.obsidianMuted)
                            if (asrQueueSnap.lastRtf > 0f) {
                                Text(
                                    text = "${asrQueueSnap.activeEngineName.ifEmpty { "本地" }} ${"%.2f".format(asrQueueSnap.lastRtf)}×",
                                    fontSize = 10.5.sp,
                                    color = palette.green,
                                )
                            }
                        }
                        if (captureSnap.liveRecentText.isNotEmpty()) {
                            Text(
                                text = captureSnap.liveRecentText,
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.obsidianMuted,
                                maxLines = 2,
                            )
                        }
                        Text(
                            text = if (captureSnap.livePartialText.isNotEmpty()) {
                                "${captureSnap.livePartialText} ▍"
                            } else {
                                "开口即实时预览，停顿后高精度定稿入库"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (captureSnap.livePartialText.isNotEmpty()) palette.obsidianText else palette.obsidianMuted,
                        )
                    }
                }
            }
        }

        // 快速打点补写备注条
        if (showQuickNoteInput) {
            item {
                LiquidGlassCard(cornerRadius = 18.dp, highlightedBorder = true) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        BasicTextField(
                            value = quickNoteText,
                            onValueChange = { quickNoteText = it },
                            textStyle = TextStyle(color = palette.textPrimary, fontSize = 13.5.sp),
                            cursorBrush = SolidColor(palette.accent),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            decorationBox = { inner ->
                                if (quickNoteText.isEmpty()) {
                                    Text(
                                        "已保护前后 30s 原声，补一句备注？",
                                        fontSize = 12.5.sp,
                                        color = palette.textSecondary,
                                    )
                                }
                                inner()
                            },
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.accent)
                                .clickable {
                                    val note = quickNoteText.trim()
                                    val id = pendingBookmarkId
                                    if (note.isNotEmpty() && id != null) {
                                        scope.launch {
                                            container.database.memoryDao().updateBookmarkNote(id, note)
                                        }
                                    }
                                    quickNoteText = ""
                                    onDismissQuickNote()
                                }
                                .padding(horizontal = 13.dp, vertical = 6.dp),
                        ) {
                            Text("保存", style = MaterialTheme.typography.labelMedium, color = Color.White)
                        }
                    }
                }
            }
        }

        // 时间轴头 + 原话/叙事/导出切换
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = if (isViewingToday) "今日时间轴" else "$logicalDate 档案",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.textPrimary,
                    )
                    if (asrQueueSnap.processingChunkId != null || asrQueueSnap.pendingCount > 0) {
                        Text(
                            text = if (asrQueueSnap.senseVoiceReady || settings.cloudAsrEnabled) {
                                val engine = if (settings.cloudAsrEnabled) "云端/本机双模" else asrQueueSnap.activeEngineName.ifEmpty { "本机" }
                                "$engine 转写队列剩余 ${asrQueueSnap.pendingCount} 段"
                            } else {
                                "待转写 ${asrQueueSnap.pendingCount} 段 · 点右上角模型中心安装引擎"
                            },
                            fontSize = 11.sp,
                            color = palette.accent,
                        )
                    }
                    if (captureGaps.isNotEmpty()) {
                        val totalGapMin = ((captureGaps.sumOf { (it.endAtMs - it.startAtMs).coerceAtLeast(0L) }) / 60_000L).coerceAtLeast(1L)
                        Text(
                            text = "记录到 ${captureGaps.size} 次中断/暂停（共约 ${totalGapMin} 分钟）",
                            fontSize = 11.sp,
                            color = palette.textTertiary,
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    SmallGlassToggle("原话", !showEventsView) { showEventsView = false }
                    SmallGlassToggle("叙事", showEventsView) { showEventsView = true }
                    SmallGlassToggle("导出", false) {
                        scope.launch {
                            val briefing = container.database.memoryDao().getBriefing(logicalDate)
                            val evs = container.database.memoryDao().listEventsByDateAsc(logicalDate)
                            val its = container.database.memoryDao().listItemsByDateAsc(logicalDate)
                            val bms = container.database.memoryDao().listBookmarksByDateAsc(logicalDate)
                            val ascLines = container.database.transcriptDao().listByLogicalDateAsc(logicalDate)
                            val md = MarkdownDiaryExporter.buildMarkdown(logicalDate, briefing, evs, its, bms, ascLines)
                            MarkdownDiaryExporter.saveCopyAndShare(context, logicalDate, md)
                            Toast.makeText(context, "已复制并导出 $logicalDate Markdown", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }

        if (showEventsView) {
            if (events.isEmpty()) {
                item {
                    LiquidGlassCard(cornerRadius = 18.dp) {
                        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("该日暂未生成事件叙事", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Text(
                                "可切到「复盘」页生成今日简报与事件卡片，或先切回「原话」查看实时转写。",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                            )
                        }
                    }
                }
            } else {
                items(events, key = { "ev_${it.id}" }) { ev ->
                    LiquidGlassCard(cornerRadius = 18.dp) {
                        Column(modifier = Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(ev.scene, style = MaterialTheme.typography.labelMedium, color = palette.accent)
                                Text(
                                    "${LogicalClock.formatHm(ev.startAtMs)} – ${LogicalClock.formatHm(ev.endAtMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textTertiary,
                                )
                            }
                            Text(ev.title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Text(ev.summary, style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                        }
                    }
                }
            }
        } else if (conversationGroups.isNotEmpty()) {
            items(conversationGroups, key = { it.id }) { group ->
                LiquidGlassCard(cornerRadius = 18.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val timeRange = if (group.lines.size > 1) {
                                "${LogicalClock.formatHm(group.startAtMs)} – ${LogicalClock.formatHm(group.endAtMs)}"
                            } else {
                                LogicalClock.formatHms(group.startAtMs)
                            }
                            Text(
                                text = if (group.isPlaybackHeavy) "外放媒体 · $timeRange" else "对话片段 · $timeRange",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (group.isPlaybackHeavy) palette.textSecondary else palette.accent,
                            )
                            Text(
                                text = "${group.lines.size} 句 · 点句子改字/认人",
                                fontSize = 10.5.sp,
                                color = palette.textTertiary,
                            )
                        }

                        group.lines.forEachIndexed { idx, line ->
                            if (idx > 0) {
                                HorizontalDivider(color = palette.rimSoft, thickness = 0.5.dp)
                            }
                            val displayText = line.cloudText ?: line.text
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { editingLine = line }
                                    .padding(vertical = 3.dp),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = LogicalClock.formatHms(line.startAtMs),
                                            fontSize = 10.5.sp,
                                            color = palette.textTertiary,
                                        )
                                        Text(
                                            text = line.speakerName,
                                            fontSize = 10.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = if (line.speakerName == "我") palette.green else palette.textSecondary,
                                        )
                                        if (line.cloudText != null) {
                                            Text("云端精校", fontSize = 9.5.sp, color = palette.accent)
                                        }
                                    }
                                    Text(
                                        text = displayText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.textPrimary,
                                    )
                                    if (line.originalText != null && line.originalText != displayText) {
                                        Text(
                                            text = "原文：${line.originalText}",
                                            fontSize = 10.sp,
                                            color = palette.textTertiary,
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(palette.glassElevated)
                                        .border(1.dp, palette.rimSoft, RoundedCornerShape(10.dp))
                                        .clickable { playLineAtExactOffset(line, "原声回听") }
                                        .padding(horizontal = 9.dp, vertical = 5.dp),
                                ) {
                                    Text("▶", fontSize = 10.5.sp, color = palette.accent)
                                }
                            }
                        }
                    }
                }
            }
        } else if (chunks.isNotEmpty()) {
            items(chunks, key = { "chunk_${it.id}" }) { chunk ->
                CalmAudioMemoryCard(
                    chunk = chunk,
                    onPlay = {
                        if (chunk.audioDeleted) {
                            Toast.makeText(context, "该段原声已过期清理", Toast.LENGTH_SHORT).show()
                        } else {
                            val timeStr = LogicalClock.formatHm(chunk.startAtMs)
                            val durStr = formatDuration(chunk.durationMs)
                            container.player.playFile(
                                filePath = chunk.filePath,
                                titleLine = "$timeStr 的一段声音记录（$durStr）",
                                subtitle = if (chunk.sourceId == CaptureService.SOURCE_IMPORTED) "外部导入" else "本机录音",
                                seekToMs = 0L,
                            )
                        }
                    },
                )
            }
        } else {
            item {
                LiquidGlassCard(cornerRadius = 18.dp) {
                    Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("今天还没有声音记录", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text(
                            "开启上方「省电守候」即可全天安静记录；也可以点「导入外部录音」直接把已有会议或通话音频导入转写。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        }
    }

    // 原话精准校对 + 说话人声纹学习 + 本地深度精校(1.7B) + 云端单段精校 + 词典反哺弹窗
    val targetLine = editingLine
    if (targetLine != null) {
        var localRefining by remember(targetLine.id) { mutableStateOf(false) }
        ModalBottomSheet(
            onDismissRequest = { editingLine = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            TranscriptLineEditorSheet(
                line = targetLine,
                speakers = speakers,
                refineEngineName = asrQueueSnap.refineEngineName,
                localRefining = localRefining,
                onPlay = { playLineAtExactOffset(targetLine, "原声校对") },
                onLocalRefine = {
                    if (!localRefining) {
                        localRefining = true
                        scope.launch {
                            runCatching { container.asrQueue.refineChunkLocally(targetLine.chunkId) }
                                .onSuccess { (_, engineName) ->
                                    localRefining = false
                                    Toast.makeText(context, "$engineName 本地精校完成并已更新", Toast.LENGTH_SHORT).show()
                                    editingLine = null
                                }
                                .onFailure { err ->
                                    localRefining = false
                                    Toast.makeText(context, "本地精校未执行：${err.message}", Toast.LENGTH_LONG).show()
                                }
                        }
                    }
                },
                onCloudRefine = {
                    scope.launch {
                        runCatching { container.asrQueue.refineChunkWithCloud(targetLine.chunkId) }
                            .onSuccess {
                                Toast.makeText(context, "云端精校完成并已更新", Toast.LENGTH_SHORT).show()
                                editingLine = null
                            }
                            .onFailure { err ->
                                Toast.makeText(context, "云端精校未执行：${err.message}", Toast.LENGTH_LONG).show()
                            }
                    }
                },
                onTagSpeaker = { sp ->
                    scope.launch {
                        val msg = container.asrQueue.tagLineSpeakerAndEnrollVoiceprint(targetLine, sp.id, sp.name)
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        editingLine = null
                    }
                },
                onSave = { newText, addHotword ->
                    scope.launch {
                        if (newText.isNotBlank() && newText != (targetLine.cloudText ?: targetLine.text)) {
                            container.database.transcriptDao().updateLineText(targetLine.id, newText.trim())
                        }
                        if (!addHotword.isNullOrBlank()) {
                            container.database.memoryDao().insertHotword(
                                HotwordEntity(
                                    word = addHotword.trim(),
                                    source = if (addHotword.contains("=>")) "ALIAS" else "EDIT_CORRECTION",
                                ),
                            )
                            Toast.makeText(context, "已保存并加入术语词典「${addHotword.trim()}」", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(context, "已更新原话并同步全文索引", Toast.LENGTH_SHORT).show()
                        }
                    }
                    editingLine = null
                },
                onCopy = { text ->
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("DayTalk Line", text))
                    Toast.makeText(context, "已复制原话", Toast.LENGTH_SHORT).show()
                    editingLine = null
                },
                onDelete = {
                    scope.launch { container.database.transcriptDao().softDelete(targetLine.id) }
                    Toast.makeText(context, "已删除此条记录", Toast.LENGTH_SHORT).show()
                    editingLine = null
                },
            )
        }
    }

    // 当日书签查看与回听弹窗
    if (showBookmarksSheet) {
        ModalBottomSheet(
            onDismissRequest = { showBookmarksSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            BookmarksSheetContent(
                logicalDate = logicalDate,
                bookmarks = dayBookmarks,
                onPlayBookmark = { bm ->
                    scope.launch {
                        val overlapping = container.database.audioChunkDao()
                            .overlappingRange(bm.windowStartMs, bm.windowEndMs)
                        val chunk = overlapping.firstOrNull { !it.audioDeleted }
                        if (chunk == null) {
                            Toast.makeText(context, "未找到该打点附近的可用音频", Toast.LENGTH_SHORT).show()
                        } else {
                            val offset = (bm.createdAtMs - chunk.startAtMs - 5_000L).coerceAtLeast(0L)
                            container.player.playFile(
                                filePath = chunk.filePath,
                                titleLine = bm.note.ifBlank { "打点原声 · ${LogicalClock.formatHms(bm.createdAtMs)}" },
                                subtitle = "书签回听",
                                seekToMs = offset,
                            )
                        }
                    }
                },
                onDeleteBookmark = { bm ->
                    scope.launch { container.database.memoryDao().deleteBookmark(bm.id) }
                },
            )
        }
    }

    // 隐私急刹弹窗（一键删除最近 5 / 15 / 30 分钟或整日）
    if (showQuickEraseSheet) {
        ModalBottomSheet(
            onDismissRequest = { showQuickEraseSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("隐私急刹 · 物理抹除", style = MaterialTheme.typography.titleMedium, color = palette.rose)
                Text(
                    "立刻删除对应时段内的本地音频文件、转写原话和打点书签，彻底不可恢复。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(5, 15, 30).forEach { mins ->
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.glassElevated)
                                .border(1.dp, palette.rose.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                                .clickable {
                                    scope.launch {
                                        val res = PrivacyQuickEraser.eraseRecentMinutes(container.database, mins)
                                        Toast.makeText(
                                            context,
                                            "已彻底抹除最近 ${mins} 分钟（${res.deletedChunks} 段录音）",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                    }
                                    showQuickEraseSheet = false
                                }
                                .padding(vertical = 11.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("删最近 ${mins} 分钟", style = MaterialTheme.typography.labelMedium, color = palette.rose)
                        }
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.glassElevated)
                        .border(1.dp, palette.rose.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                        .clickable {
                            scope.launch {
                                val res = PrivacyQuickEraser.eraseLogicalDate(container.database, logicalDate)
                                Toast.makeText(
                                    context,
                                    "已彻底清除 $logicalDate 全部 ${res.deletedChunks} 段录音与转写",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            showQuickEraseSheet = false
                        }
                        .padding(vertical = 11.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("彻底清除 $logicalDate 整日录音与转写", style = MaterialTheme.typography.labelMedium, color = palette.rose)
                }
            }
        }
    }
}

@Composable
private fun QuickActionPill(
    label: String,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (accent) palette.accentSoft else palette.glassTop)
            .border(1.dp, if (accent) palette.accent.copy(alpha = 0.55f) else palette.rimSoft, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 7.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Medium,
            color = if (accent) palette.accent else palette.textSecondary,
        )
    }
}

@Composable
private fun BookmarksSheetContent(
    logicalDate: String,
    bookmarks: List<BookmarkEntity>,
    onPlayBookmark: (BookmarkEntity) -> Unit,
    onDeleteBookmark: (BookmarkEntity) -> Unit,
) {
    val palette = LocalSogasoPalette.current
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("$logicalDate 重点打点（${bookmarks.size}）", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
        if (bookmarks.isEmpty()) {
            Text(
                "录音或回听时点击底部中央高亮按钮，即可一键保护前后 30 秒原声免被清理并优先提炼。",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
        } else {
            bookmarks.forEach { bm ->
                LiquidGlassCard(cornerRadius = 14.dp) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(LogicalClock.formatHms(bm.createdAtMs), style = MaterialTheme.typography.labelMedium, color = palette.accent)
                            Text(
                                text = bm.note.ifBlank { "已保护前后 30 秒原声" },
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textPrimary,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(palette.accentSoft)
                                    .clickable { onPlayBookmark(bm) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text("▶ 回听", fontSize = 11.sp, color = palette.accent)
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(palette.glassElevated)
                                    .clickable { onDeleteBookmark(bm) }
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                            ) {
                                Text("删", fontSize = 11.sp, color = palette.rose)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TranscriptLineEditorSheet(
    line: TranscriptLineEntity,
    speakers: List<SpeakerEntity>,
    refineEngineName: String,
    localRefining: Boolean,
    onPlay: () -> Unit,
    onLocalRefine: () -> Unit,
    onCloudRefine: () -> Unit,
    onTagSpeaker: (SpeakerEntity) -> Unit,
    onSave: (String, String?) -> Unit,
    onCopy: (String) -> Unit,
    onDelete: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    val initialText = line.cloudText ?: line.text
    var draft by remember(line.id) { mutableStateOf(initialText) }
    val suggestedHotword = remember(initialText, draft) {
        TimelineGrouper.extractSuggestedHotword(initialText, draft)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "校对与认人 · ${LogicalClock.formatHms(line.startAtMs)}",
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.greenSoft)
                    .clickable(onClick = onPlay)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Text("▶ 原声", style = MaterialTheme.typography.labelMedium, color = palette.green)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accent.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                    .clickable(enabled = !localRefining, onClick = onLocalRefine)
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (localRefining) {
                        "精校中（${refineEngineName.ifBlank { "本机" }}）…"
                    } else {
                        "✨ 本地精校 (${refineEngineName.ifBlank { "1.7B" }})"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rimSoft, RoundedCornerShape(10.dp))
                    .clickable(onClick = onCloudRefine)
                    .padding(horizontal = 11.dp, vertical = 7.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("云端精校", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
            }
        }

        // 说话人一键标注并学习 CAM++ 声纹
        if (speakers.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = "这是谁说的？（点选立即更新说话人并学习本机声纹）",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    speakers.forEach { sp ->
                        val active = line.speakerId == sp.id || line.speakerName == sp.name
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) palette.accent else palette.glassElevated)
                                .border(1.dp, if (active) palette.accent else palette.rimSoft, RoundedCornerShape(10.dp))
                                .clickable { onTagSpeaker(sp) }
                                .padding(horizontal = 11.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = sp.name + if (sp.isOwner) " (我)" else "",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) Color.White else palette.textPrimary,
                            )
                        }
                    }
                }
            }
        }

        LiquidGlassCard(cornerRadius = 14.dp, highlightedBorder = true) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 15.sp, lineHeight = 22.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth().padding(14.dp),
            )
        }

        if (suggestedHotword != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accent.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
                    .clickable { onSave(draft, suggestedHotword) }
                    .padding(horizontal = 13.dp, vertical = 10.dp),
            ) {
                Text(
                    text = "保存并记住词典规则「$suggestedHotword」（下次自动纠错）",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accent)
                    .clickable { onSave(draft, null) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("保存修改", style = MaterialTheme.typography.labelMedium, color = Color.White)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rimSoft, RoundedCornerShape(12.dp))
                    .clickable { onCopy(draft) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text("复制", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rose.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text("删除", style = MaterialTheme.typography.labelMedium, color = palette.rose)
            }
        }
        Spacer(Modifier.height(2.dp))
    }
}

@Composable
private fun CalmAudioMemoryCard(
    chunk: AudioChunkEntity,
    onPlay: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    val durStr = formatDuration(chunk.durationMs)
    val startStr = LogicalClock.formatHm(chunk.startAtMs)
    val isMediaHeavy = chunk.durationMs > 0L && chunk.playbackMs * 2L >= chunk.durationMs

    LiquidGlassCard(cornerRadius = 16.dp, onClick = onPlay) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = when {
                        chunk.sourceId == CaptureService.SOURCE_IMPORTED -> "外部导入 · $startStr"
                        isMediaHeavy -> "外放声音 · $startStr"
                        else -> "声音记录 · $startStr"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isMediaHeavy) palette.textSecondary else palette.accent,
                )
                Text(
                    text = if (chunk.audioDeleted) "原声已清理" else "▶ $durStr",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (chunk.audioDeleted) palette.textTertiary else palette.green,
                )
            }
            val caption = when (chunk.asrStatus) {
                "PENDING", "RUNNING" -> "已收录 $durStr 语音，等待转写定稿…"
                "SKIPPED_PLAYBACK" -> "外放占比高，已按策略跳过转写"
                "EMPTY" -> "未检测到清晰语音内容（$durStr）"
                "FAILED" -> "转写重试失败，点右上角模型中心检查后可重转"
                else -> "轻点立即回听原声"
            }
            Text(caption, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
    }
}

@Composable
private fun SmallGlassToggle(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (active) palette.accent else palette.glassElevated)
            .border(1.dp, if (active) palette.accent else palette.rimSoft, RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
            color = if (active) Color.White else palette.textSecondary,
        )
    }
}

private fun formatDuration(durationMs: Long): String {
    val sec = (durationMs / 1000L).coerceAtLeast(1L)
    val m = sec / 60L
    val s = sec % 60L
    return if (m > 0L) "%02d:%02d".format(m, s) else "${s}s"
}
