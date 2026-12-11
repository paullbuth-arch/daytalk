package com.daytalk.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.AppContainer
import com.daytalk.app.audio.CaptureRunState
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.CaptureMode
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.core.MarkdownDiaryExporter
import com.daytalk.app.data.AudioChunkEntity
import com.daytalk.app.data.HotwordEntity
import com.daytalk.app.data.TranscriptLineEntity
import com.daytalk.app.ui.components.DotMatrixText
import com.daytalk.app.ui.components.DottedRadialGauge
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.LuminousAcousticCurve
import com.daytalk.app.ui.components.MicroRulerScale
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
    onStartCapture: () -> Unit,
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
    val captureGaps by container.database.memoryDao()
        .observeCaptureGapsByDate(logicalDate)
        .collectAsState(initial = emptyList())
    val asrQueueSnap by container.asrQueue.snapshot.collectAsState()

    var showEventsView by remember { mutableStateOf(false) }
    var selectedSlot by remember { mutableIntStateOf(3) }
    var quickNoteText by remember { mutableStateOf("") }
    var editingLine by remember { mutableStateOf<TranscriptLineEntity?>(null) }

    // 按一天 7 个时段统计真实收音分钟数，供 Glyva 发光曲线与点阵大数字联动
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
        allItems.count { (it.kind == "MY_PROMISE" || it.kind == "THEIR_PROMISE") && it.status != "DONE" }
    }
    val openConfusions = remember(allItems) {
        allItems.count { it.kind == "CONFUSION" && it.status != "DONE" }
    }

    // 严格遵守“首页最多 1 条柔和提示”
    val singleBanner: String? = when {
        !hasMicPermission -> "点下方「省电守候」授予麦克风权限，即可开启全天候安静守护"
        captureSnap.warningBanner != null -> captureSnap.warningBanner
        else -> null
    }

    val triSelectedIdx = when {
        captureSnap.runState == CaptureRunState.STOPPED || captureSnap.runState == CaptureRunState.PAUSED_USER -> 2
        settings.captureMode == CaptureMode.CONTINUOUS_HIFI -> 1
        else -> 0
    }

    val statusHeadline = when (captureSnap.runState) {
        CaptureRunState.RECORDING_SPEECH -> "正在倾听你的声音"
        CaptureRunState.LISTENING -> "安静守候 · 开口即录"
        CaptureRunState.PAUSED_USER -> "已暂停守候"
        CaptureRunState.PAUSED_PLAYBACK -> "外放暂停中"
        CaptureRunState.SILENCED_SYSTEM -> "麦克风暂被其他应用占用"
        CaptureRunState.STOPPED -> "点击下方开启全天守护"
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 168.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 顶部极简标题 + 日期切换器 + 🛡️ 全本地盾牌胶囊
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val hasOlder = currentDateIdx + 1 < availableDates.size
                        val hasNewer = currentDateIdx > 0
                        Text(
                            text = "‹",
                            fontSize = 15.sp,
                            color = if (hasOlder) palette.textPrimary else palette.textTertiary,
                            modifier = Modifier
                                .clickable(enabled = hasOlder) {
                                    selectedDate = availableDates[currentDateIdx + 1]
                                }
                                .padding(end = 2.dp),
                        )
                        Text(
                            text = if (isViewingToday) "$logicalDate · 今天" else logicalDate,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                            modifier = Modifier.clickable { selectedDate = todayDate },
                        )
                        Text(
                            text = "›",
                            fontSize = 15.sp,
                            color = if (hasNewer) palette.textPrimary else palette.textTertiary,
                            modifier = Modifier
                                .clickable(enabled = hasNewer) {
                                    selectedDate = availableDates[currentDateIdx - 1]
                                }
                                .padding(start = 2.dp),
                        )
                    }
                    Text(
                        text = "DayTalk 声音档案",
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.textPrimary,
                    )
                }
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.glassElevated)
                        .border(1.dp, palette.rimTop, RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenPrivacySheet)
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(7.dp)
                            .clip(CircleShape)
                            .background(palette.green),
                    )
                    Text("全本地 · 0 离机", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                }
            }
        }

        if (singleBanner != null) {
            item {
                LiquidGlassCard(cornerRadius = 18.dp, highlightedBorder = true) {
                    Text(
                        text = singleBanner,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.accent,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    )
                }
            }
        }

        // Glyva 风格精密点阵主读数 + 发光流体声场曲线
        item {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DotMatrixText(
                            text = selectedMinDisplay.toString().padStart(2, '0'),
                            dotSize = 4.6.dp,
                            color = palette.textPrimary,
                        )
                        Text(
                            text = "分钟 · ${slotLabels[selectedSlot]}",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                            modifier = Modifier.padding(bottom = 3.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.glassElevated)
                            .border(1.dp, palette.rimSoft, RoundedCornerShape(999.dp))
                            .padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val dotColor = when (captureSnap.runState) {
                            CaptureRunState.RECORDING_SPEECH -> palette.accent
                            CaptureRunState.LISTENING -> palette.green
                            else -> palette.textTertiary
                        }
                        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(dotColor))
                        Text(statusHeadline, fontSize = 11.sp, color = palette.textPrimary)
                    }
                }

                Text(
                    text = if (captureSnap.isSpeakerPlaying) {
                        "检测到本机外放 · 当前策略「${settings.playbackPolicy.label}」"
                    } else {
                        "今日已收录 ${chunks.size} 段声音 · 点按曲线查看各时段节奏"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )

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
                        Text(it, fontSize = 10.5.sp, color = palette.textTertiary)
                    }
                }
            }
        }

        // OMO X 三态主控胶囊：省电守候 / 专注会议 / 暂停监听
        item {
            SogasoTriModePill(
                options = listOf("省电守候", "专注会议", "暂停监听"),
                selectedIndex = triSelectedIdx,
                onSelect = { idx ->
                    when (idx) {
                        0 -> {
                            scope.launch { container.preferences.setCaptureMode(CaptureMode.VAD_ECO) }
                            if (captureSnap.runState == CaptureRunState.STOPPED) {
                                onStartCapture()
                            } else if (captureSnap.runState == CaptureRunState.PAUSED_USER) {
                                CaptureService.togglePause(context)
                            }
                        }
                        1 -> {
                            scope.launch { container.preferences.setCaptureMode(CaptureMode.CONTINUOUS_HIFI) }
                            if (captureSnap.runState == CaptureRunState.STOPPED) {
                                onStartCapture()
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
            )
        }

        // 引擎 A：边说边实时跳字字幕条（Zipformer 双语流式，100% 离线）
        val captureActive = captureSnap.runState == CaptureRunState.RECORDING_SPEECH ||
            captureSnap.runState == CaptureRunState.LISTENING
        if (captureActive && (captureSnap.streamingEngineReady || captureSnap.livePartialText.isNotEmpty() || captureSnap.liveRecentText.isNotEmpty())) {
            item {
                LiquidGlassCard(
                    cornerRadius = 22.dp,
                    obsidianContrast = true,
                    highlightedBorder = captureSnap.livePartialText.isNotEmpty(),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(if (captureSnap.livePartialText.isNotEmpty()) palette.accent else palette.green),
                                )
                                Text(
                                    text = "实时流式转译 · 100% 本地",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.obsidianMuted,
                                )
                            }
                            if (asrQueueSnap.processingChunkId != null || asrQueueSnap.pendingCount > 0) {
                                Text(
                                    text = "定稿队列 ${asrQueueSnap.pendingCount} 段",
                                    fontSize = 10.5.sp,
                                    color = palette.accent,
                                )
                            } else if (asrQueueSnap.lastRtf > 0f) {
                                Text(
                                    text = "${asrQueueSnap.activeEngineName.ifEmpty { "本机离线" }} ${"%.2f".format(asrQueueSnap.lastRtf)}×",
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
                                "开口即实时出字 · 停顿后自动高精度补标点落库"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (captureSnap.livePartialText.isNotEmpty()) palette.obsidianText else palette.obsidianMuted,
                        )
                    }
                }
            }
        }

        // Granola 内联 3 秒轻批注条（轻点底部发光球 ✦ 弹出）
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
                            textStyle = TextStyle(color = palette.textPrimary, fontSize = 13.sp),
                            cursorBrush = SolidColor(palette.accent),
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            decorationBox = { inner ->
                                if (quickNoteText.isEmpty()) {
                                    Text(
                                        "✦ 已保护前后 30s，顺手补一句备注？",
                                        fontSize = 12.5.sp,
                                        color = palette.textSecondary,
                                    )
                                }
                                inner()
                            },
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.accent)
                                .clickable {
                                    val note = quickNoteText.trim()
                                    val id = pendingBookmarkId
                                    if (note.isNotEmpty() && id != null) {
                                        scope.launch {
                                            container.database.openHelper.writableDatabase.execSQL(
                                                "UPDATE bookmarks SET note = ? WHERE id = ?",
                                                arrayOf<Any>(note, id),
                                            )
                                        }
                                    }
                                    quickNoteText = ""
                                    onDismissQuickNote()
                                }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        ) {
                            Text("融合", style = MaterialTheme.typography.labelMedium, color = palette.canvas)
                        }
                    }
                }
            }
        }

        // Sogaso 双列非对称液态玻璃 Bento 仪表卡（含 HeadThing 瓷白撞色暗黑对比卡！）
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // 左卡：双向承诺与错题 + Glyva 点阵弧形仪表
                LiquidGlassCard(
                    modifier = Modifier.weight(1f).height(142.dp),
                    onClick = onJumpToPromises,
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(14.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("承诺与盲区", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                            Box(modifier = Modifier.size(7.dp).clip(CircleShape).background(palette.accent))
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            DotMatrixText(
                                text = openPromises.toString().padStart(2, '0'),
                                dotSize = 3.4.dp,
                                color = palette.textPrimary,
                            )
                            DottedRadialGauge(
                                progress = if (openPromises == 0) 0f else (openPromises.coerceAtMost(6) / 6f),
                                modifier = Modifier.size(52.dp),
                            )
                        }
                        Text(
                            text = "待兑现 $openPromises · 错题 $openConfusions ›",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.textSecondary,
                        )
                    }
                }

                // 右卡：曜石撞色卡（全本地保护率 + 精密微刻度尺）
                LiquidGlassCard(
                    modifier = Modifier.weight(1f).height(142.dp),
                    obsidianContrast = true,
                    onClick = onOpenPrivacySheet,
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(14.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("全本地保护", style = MaterialTheme.typography.bodySmall, color = palette.obsidianMuted)
                            Text("离线", fontSize = 10.sp, color = palette.green)
                        }
                        DotMatrixText(
                            text = "100%",
                            dotSize = 3.2.dp,
                            color = palette.obsidianText,
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            MicroRulerScale(highlightRatio = 0.92f, onDarkSurface = true)
                            Text(
                                text = "今日 $totalMinutes 分钟 · 0 上传",
                                fontSize = 10.5.sp,
                                color = palette.obsidianMuted,
                            )
                        }
                    }
                }
            }
        }

        // 时间轴叙事 / 原话切换头 + 一键导出 Markdown
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = if (isViewingToday) "今日记忆时间轴" else "$logicalDate 记忆档案",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.textSecondary,
                    )
                    if (asrQueueSnap.processingChunkId != null || asrQueueSnap.pendingCount > 0) {
                        Text(
                            text = if (asrQueueSnap.senseVoiceReady) {
                                val engine = asrQueueSnap.activeEngineName.ifEmpty { "本机 AI" }
                                "$engine 正在离线高精度转写（剩余 ${asrQueueSnap.pendingCount} 段）"
                            } else {
                                "待转写 ${asrQueueSnap.pendingCount} 段 · 点右上角护盾导入本地模型"
                            },
                            fontSize = 11.sp,
                            color = palette.accent,
                        )
                    }
                    if (captureGaps.isNotEmpty()) {
                        val totalGapMin = ((captureGaps.sumOf { (it.endAtMs - it.startAtMs).coerceAtLeast(0L) }) / 60_000L).coerceAtLeast(1L)
                        Text(
                            text = "⚠ 检测到 ${captureGaps.size} 次系统中断记录（约 ${totalGapMin} 分钟）· 可在「我的 → 24h 后台常驻保护」加固",
                            fontSize = 11.sp,
                            color = palette.rose,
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

        if (showEventsView && events.isNotEmpty()) {
            items(events, key = { "ev_${it.id}" }) { ev ->
                LiquidGlassCard(cornerRadius = 24.dp) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("● ${ev.scene}", style = MaterialTheme.typography.labelMedium, color = palette.accent)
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
        } else if (conversationGroups.isNotEmpty()) {
            items(conversationGroups, key = { it.id }) { group ->
                LiquidGlassCard(cornerRadius = 22.dp) {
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
                                text = if (group.isPlaybackHeavy) "● 外放对话 · $timeRange" else "● 对话轮次 · $timeRange",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (group.isPlaybackHeavy) palette.textSecondary else palette.accent,
                            )
                            Text(
                                text = "${group.lines.size} 句 · 点句子可改字",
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
                                    Text(
                                        text = "${LogicalClock.formatHms(line.startAtMs)} · ${line.speakerName}",
                                        fontSize = 10.5.sp,
                                        color = palette.textTertiary,
                                    )
                                    Text(
                                        text = displayText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.textPrimary,
                                    )
                                    if (line.originalText != null && line.originalText != displayText) {
                                        Text(
                                            text = "已校准 · 原文：${line.originalText}",
                                            fontSize = 10.sp,
                                            color = palette.textTertiary,
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(palette.glassElevated)
                                        .border(1.dp, palette.rimSoft, RoundedCornerShape(999.dp))
                                        .clickable {
                                            scope.launch {
                                                val chunk = container.database.audioChunkDao().getById(line.chunkId)
                                                if (chunk != null) {
                                                    container.player.playFile(
                                                        filePath = chunk.filePath,
                                                        titleLine = displayText.take(32),
                                                        subtitle = "${LogicalClock.formatHms(line.startAtMs)} · 点击切倍速",
                                                    )
                                                }
                                            }
                                        }
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                ) {
                                    Text("▶", fontSize = 10.5.sp, color = palette.green)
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
                        val timeStr = LogicalClock.formatHm(chunk.startAtMs)
                        val durStr = formatDuration(chunk.durationMs)
                        container.player.playFile(
                            filePath = chunk.filePath,
                            titleLine = "$timeStr 的一段声音记忆（$durStr）",
                            subtitle = if (chunk.playbackMs * 2L >= chunk.durationMs) "含本机外放 · 点击切倍速" else "本机私密录音 · 点击切倍速",
                        )
                    },
                )
            }
        } else {
            item {
                LiquidGlassCard(cornerRadius = 24.dp) {
                    Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("此刻很安静", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text(
                            "开启上方「省电守候」后，只需像平时一样说话或散步，DayTalk 会在本机悄悄替你留住每一个珍贵瞬间与灵感。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.textSecondary,
                        )
                    }
                }
            }
        }
    }

    // 原话精准编辑 / 个人词典反哺 / 复制 / 删除弹窗
    val targetLine = editingLine
    if (targetLine != null) {
        ModalBottomSheet(
            onDismissRequest = { editingLine = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            TranscriptLineEditorSheet(
                line = targetLine,
                onPlay = {
                    scope.launch {
                        val chunk = container.database.audioChunkDao().getById(targetLine.chunkId)
                        if (chunk != null) {
                            container.player.playFile(
                                filePath = chunk.filePath,
                                titleLine = (targetLine.cloudText ?: targetLine.text).take(32),
                                subtitle = "${LogicalClock.formatHms(targetLine.startAtMs)} · 原声校对",
                            )
                        }
                    }
                },
                onSave = { newText, addHotword ->
                    scope.launch {
                        if (newText.isNotBlank() && newText != (targetLine.cloudText ?: targetLine.text)) {
                            container.database.transcriptDao().updateLineText(targetLine.id, newText.trim())
                        }
                        if (!addHotword.isNullOrBlank()) {
                            container.database.memoryDao().insertHotword(
                                HotwordEntity(word = addHotword.trim(), source = "EDIT_CORRECTION"),
                            )
                            Toast.makeText(context, "已保存并加入个人词典「${addHotword.trim()}」", Toast.LENGTH_SHORT).show()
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
                    scope.launch {
                        container.database.transcriptDao().softDelete(targetLine.id)
                    }
                    Toast.makeText(context, "已移除此条杂音", Toast.LENGTH_SHORT).show()
                    editingLine = null
                },
            )
        }
    }
}

@Composable
private fun TranscriptLineEditorSheet(
    line: TranscriptLineEntity,
    onPlay: () -> Unit,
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
                text = "校对原话 · ${LogicalClock.formatHms(line.startAtMs)}",
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.greenSoft)
                    .clickable(onClick = onPlay)
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                Text("▶ 听原声", style = MaterialTheme.typography.labelMedium, color = palette.green)
            }
        }

        LiquidGlassCard(cornerRadius = 18.dp, highlightedBorder = true) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 15.sp, lineHeight = 22.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
            )
        }

        if (suggestedHotword != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accent, RoundedCornerShape(14.dp))
                    .clickable { onSave(draft, suggestedHotword) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = "✦ 保存修改，并把「$suggestedHotword」加入个人同音词典（下次自动纠错）",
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
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.textPrimary)
                    .clickable { onSave(draft, null) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("保存修改", style = MaterialTheme.typography.labelMedium, color = palette.canvas)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rimSoft, RoundedCornerShape(14.dp))
                    .clickable { onCopy(draft) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text("复制", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rose.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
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

    LiquidGlassCard(cornerRadius = 24.dp, onClick = onPlay) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = if (isMediaHeavy) "● 外放伴音" else "● 声音片段",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isMediaHeavy) palette.textSecondary else palette.accent,
                )
                Text(startStr, style = MaterialTheme.typography.bodySmall, color = palette.textTertiary)
            }
            Text(
                text = when (chunk.asrStatus) {
                    "RUNNING" -> "本机 AI 正在高精度转写 $durStr…"
                    "PENDING" -> "已安全留存 $durStr 原声，排队等待本机转写"
                    "EMPTY" -> "环境轻声片段 · $durStr（无明显人声）"
                    else -> "声音记录 · $durStr"
                },
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.glassElevated)
                        .border(1.dp, palette.rimSoft, RoundedCornerShape(999.dp))
                        .clickable(onClick = onPlay)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("▶ 回听 $durStr", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                }
                Text(
                    text = "🛡️ 纯本机留存",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.green,
                )
            }
        }
    }
}

@Composable
private fun SmallGlassToggle(label: String, selected: Boolean, onClick: () -> Unit) {
    val palette = LocalSogasoPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) palette.accentSoft else palette.glassElevated)
            .border(1.dp, if (selected) palette.accent else palette.rimSoft, RoundedCornerShape(999.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 5.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) palette.accent else palette.textSecondary,
        )
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(1L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%02d:%02d".format(min, sec)
}
