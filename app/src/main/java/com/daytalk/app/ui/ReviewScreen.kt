package com.daytalk.app.ui

import android.content.Intent
import android.provider.CalendarContract
import android.widget.Toast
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.AppContainer
import com.daytalk.app.asr.LocalAsrModelCatalog
import com.daytalk.app.asr.VoiceprintRecorder
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.HotwordEntity
import com.daytalk.app.data.MemoryEventEntity
import com.daytalk.app.data.MemoryItemEntity
import com.daytalk.app.data.SpeakerEntity
import com.daytalk.app.data.TranscriptLineEntity
import com.daytalk.app.data.VoiceprintSampleEntity
import com.daytalk.app.llm.LocalLlmModelRegistry
import com.daytalk.app.ui.components.DotMatrixText
import com.daytalk.app.ui.components.GlyvaCapsuleTabRow
import com.daytalk.app.ui.components.GlyvaGlassIconButton
import com.daytalk.app.ui.components.GlyvaLiquidCoralButton
import com.daytalk.app.ui.components.GlyvaMultiTrackEqualizer
import com.daytalk.app.ui.components.GlyvaOpticalDotsIcon
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.ModernMetricText
import com.daytalk.app.ui.components.SogasoSparkleIcon
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewScreen(
    container: AppContainer,
    settings: DayTalkSettings,
    initialSubTab: Int = 0,
    onOpenPrivacySheet: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current

    val todayDate = remember(settings.dayBoundaryHour) {
        LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
    }
    val recordedDates by container.database.audioChunkDao()
        .observeDistinctLogicalDates()
        .collectAsState(initial = emptyList())
    val briefingDates by container.database.memoryDao()
        .observeDistinctBriefingDates()
        .collectAsState(initial = emptyList())
    val availableDates = remember(todayDate, recordedDates, briefingDates) {
        (listOf(todayDate) + recordedDates + briefingDates).distinct().sortedDescending()
    }
    var selectedDate by remember(todayDate) { mutableStateOf(todayDate) }
    val logicalDate = if (selectedDate in availableDates) selectedDate else todayDate
    val dateIdx = availableDates.indexOf(logicalDate).coerceAtLeast(0)

    var subTab by remember(initialSubTab) { mutableIntStateOf(initialSubTab) }
    var itemFilter by remember { mutableIntStateOf(0) } // 0=全部 1=待办与承诺 2=没听懂错题 3=灵感
    var newSpeakerName by remember { mutableStateOf("") }

    var editingEvent by remember { mutableStateOf<MemoryEventEntity?>(null) }
    var editingItem by remember { mutableStateOf<MemoryItemEntity?>(null) }
    var selectedSpeaker by remember { mutableStateOf<SpeakerEntity?>(null) }

    val briefing by container.database.memoryDao()
        .observeBriefing(logicalDate)
        .collectAsState(initial = null)
    val events by container.database.memoryDao()
        .observeEventsByDate(logicalDate)
        .collectAsState(initial = emptyList())
    val items by container.database.memoryDao()
        .observeAllItems()
        .collectAsState(initial = emptyList())
    val speakers by container.database.memoryDao()
        .observeSpeakers()
        .collectAsState(initial = emptyList())
    val allSamples by container.database.memoryDao()
        .observeAllVoiceprintSamples()
        .collectAsState(initial = emptyList())
    val digestState by container.localDigest.state.collectAsState()

    val llmInstalled = remember(settings.localModelTier) {
        LocalLlmModelRegistry.resolveInstalledModelFile(context, settings.localModelTier) != null
    }
    val vpModelReady = remember {
        LocalAsrModelCatalog.isInstalled(context, LocalAsrModelCatalog.CAMPPLUS_VOICEPRINT)
    }
    val topThree = remember(briefing?.topThreeJson) { parseJsonStringList(briefing?.topThreeJson) }
    val commStats = remember(briefing?.commStatsJson) { parseCommStats(briefing?.commStatsJson) }

    val filteredItems = remember(items, itemFilter) {
        when (itemFilter) {
            1 -> items.filter { it.kind in setOf("TODO", "MY_PROMISE", "THEIR_PROMISE") }
            2 -> items.filter { it.kind == "CONFUSION" }
            3 -> items.filter { it.kind == "IDEA" }
            else -> items
        }
    }

    fun playRangeAudio(startMs: Long, endMs: Long, title: String) {
        scope.launch {
            val chunks = container.database.audioChunkDao().overlappingRange(startMs - 5_000L, endMs + 5_000L)
            val chunk = chunks.firstOrNull { !it.audioDeleted }
            if (chunk == null) {
                Toast.makeText(context, "对应原声已清理或不存在", Toast.LENGTH_SHORT).show()
            } else {
                val offset = (startMs - chunk.startAtMs).coerceAtLeast(0L)
                container.player.playFile(
                    filePath = chunk.filePath,
                    titleLine = title.take(32),
                    subtitle = "${LogicalClock.formatHm(startMs)} · 原声溯源",
                    seekToMs = offset,
                )
            }
        }
    }

    fun playLineById(lineId: Long?, fallbackDate: String, title: String) {
        scope.launch {
            val line = if (lineId != null) container.database.transcriptDao().getById(lineId) else null
            if (line != null) {
                val chunk = container.database.audioChunkDao().getById(line.chunkId)
                if (chunk != null && !chunk.audioDeleted) {
                    val offset = (line.startAtMs - chunk.startAtMs).coerceAtLeast(0L)
                    container.player.playFile(
                        filePath = chunk.filePath,
                        titleLine = title.take(32),
                        subtitle = "${line.logicalDate} ${LogicalClock.formatHms(line.startAtMs)} · 原声出处",
                        seekToMs = offset,
                    )
                    return@launch
                }
            }
            Toast.makeText(context, "未找到该条目的可用原声（可能已清理）", Toast.LENGTH_SHORT).show()
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 180.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Glyva 图 3 风格顶部悬浮栏：左日期前翻圆镜 / 中轻细居中标题 / 右模型中枢圆镜
        item {
            val hasOlder = dateIdx + 1 < availableDates.size
            val hasNewer = dateIdx > 0
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlyvaGlassIconButton(
                    onClick = { if (hasOlder) selectedDate = availableDates[dateIdx + 1] },
                ) {
                    Text(
                        text = "‹",
                        fontSize = 20.sp,
                        color = if (hasOlder) palette.textPrimary else palette.textTertiary,
                    )
                }

                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clickable { selectedDate = todayDate },
                ) {
                    Text(
                        text = "每日复盘",
                        style = MaterialTheme.typography.titleLarge,
                        color = palette.textPrimary,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = if (logicalDate == todayDate) "$logicalDate · 今天" else logicalDate,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Light,
                            color = palette.textSecondary,
                        )
                        if (hasNewer) {
                            Text(
                                text = "下日 ›",
                                fontSize = 11.5.sp,
                                color = palette.accentSecondary,
                                modifier = Modifier.clickable { selectedDate = availableDates[dateIdx - 1] },
                            )
                        }
                    }
                }

                GlyvaGlassIconButton(onClick = onOpenPrivacySheet) {
                    GlyvaOpticalDotsIcon(
                        color = if (settings.cloudLlmEnabled) palette.accent else if (llmInstalled) palette.green else palette.textSecondary,
                        size = 18.dp,
                    )
                }
            }
        }

        // Glyva 图 3 核心光学趋势玻璃主卡（居中微点阵主读数 + 细框声波频谱 + 纯白高亮胶囊切换 + 液态珊瑚主操作键）
        item {
            val eqData = remember(events, items) {
                val base = if (events.isNotEmpty()) {
                    events.map { ((it.endAtMs - it.startAtMs).coerceAtLeast(60_000L) / 60_000f) }
                } else {
                    listOf(2f, 5f, 3f, 7f, 4f, 6f, 3f)
                }
                base
            }
            LiquidGlassCard(
                cornerRadius = 26.dp,
                translucentHero = true,
                cornerGlowColor = palette.accent,
                cornerGlowX = 0.50f,
                cornerGlowY = 0.88f,
                cornerGlowStrength = if (palette.isDark) 0.22f else 0.08f,
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        DotMatrixText(
                            text = "%02d".format(events.size),
                            dotSize = 3.6.dp,
                            color = palette.textPrimary,
                        )
                        Column(modifier = Modifier.padding(bottom = 2.dp)) {
                            Text(
                                text = "核心事件",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Light,
                                color = palette.textPrimary.copy(alpha = 0.90f),
                            )
                            Text(
                                text = if (settings.cloudLlmEnabled) "双模 · ${settings.cloudLlmModel.take(14)}" else if (llmInstalled) "100% 本机离线" else "点右上角装大脑",
                                fontSize = 11.sp,
                                color = palette.textSecondary,
                            )
                        }
                    }

                    GlyvaMultiTrackEqualizer(
                        values = eqData,
                        liveRms = 0f,
                        isLive = digestState.isRunning,
                        framed = true,
                        modifier = Modifier.fillMaxWidth(0.76f),
                    )

                    GlyvaCapsuleTabRow(
                        options = listOf("每日简报", "承诺与错题", "人物声纹"),
                        selectedIndex = subTab,
                        onSelect = { subTab = it },
                    )

                    if (digestState.isRunning) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = digestState.stageLabel,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.accentSecondary,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(Color.White.copy(alpha = 0.10f))
                                        .border(1.dp, palette.rose.copy(alpha = 0.5f), RoundedCornerShape(999.dp))
                                        .clickable { container.localDigest.cancelActiveDigest() }
                                        .padding(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Text("取消", fontSize = 11.sp, color = palette.rose)
                                }
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(palette.rimSoft),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth(digestState.progress.coerceIn(0.08f, 1f))
                                        .height(4.dp)
                                        .background(Brush.horizontalGradient(listOf(palette.accent, palette.accentSecondary))),
                                )
                            }
                        }
                    } else {
                        GlyvaLiquidCoralButton(
                            text = if (briefing == null) "一键生成今日复盘" else "整理新增对话",
                            leadingIcon = { SogasoSparkleIcon(color = Color.White, size = 16.dp) },
                            onClick = {
                                container.localDigest.triggerDailyDigest(
                                    logicalDate = logicalDate,
                                    preferredTier = settings.localModelTier,
                                    forceFullDay = false,
                                )
                            },
                        )
                    }

                    if (!digestState.lastError.isNullOrBlank()) {
                        Text(digestState.lastError!!, style = MaterialTheme.typography.bodySmall, color = palette.rose)
                    } else if (digestState.lastSummaryNote.isNotBlank()) {
                        Text(digestState.lastSummaryNote, style = MaterialTheme.typography.bodySmall, color = palette.green)
                    }
                }
            }
        }

        when (subTab) {
            0 -> {
                // Glyva 图 3 双拼小玻璃统计卡（待办承诺 / 已建声纹人物）
                item {
                    val openCount = remember(items) {
                        items.count { (it.kind in setOf("TODO", "MY_PROMISE", "THEIR_PROMISE")) && it.status != "DONE" }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        LiquidGlassCard(
                            modifier = Modifier.weight(1f),
                            cornerRadius = 20.dp,
                            onClick = { subTab = 1 },
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("未结承诺与待办", fontSize = 11.5.sp, fontWeight = FontWeight.Light, color = palette.textSecondary)
                                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    ModernMetricText(text = openCount.toString(), fontSize = 26.sp, color = palette.textPrimary)
                                    Text("项", fontSize = 11.5.sp, color = palette.textTertiary, modifier = Modifier.padding(bottom = 4.dp))
                                }
                            }
                        }
                        LiquidGlassCard(
                            modifier = Modifier.weight(1f),
                            cornerRadius = 20.dp,
                            onClick = { subTab = 2 },
                        ) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("本机声纹档案", fontSize = 11.5.sp, fontWeight = FontWeight.Light, color = palette.textSecondary)
                                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    ModernMetricText(text = speakers.size.toString(), fontSize = 26.sp, color = palette.textPrimary)
                                    Text(
                                        text = if (vpModelReady) "人 · CAM++" else "人 · 装模型",
                                        fontSize = 11.5.sp,
                                        color = if (vpModelReady) palette.green else palette.textTertiary,
                                        modifier = Modifier.padding(bottom = 4.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Glyva 图 3 底部珊瑚光学辉光 AI 简报分析卡（`✦ GlucoSense Analysis` 质感）
                item {
                    LiquidGlassCard(
                        cornerRadius = 22.dp,
                        obsidianContrast = true,
                        highlightedBorder = briefing != null,
                        cornerGlowColor = palette.accent,
                        cornerGlowX = 0.86f,
                        cornerGlowY = 0.90f,
                        cornerGlowStrength = 0.38f,
                    ) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SogasoSparkleIcon(color = palette.accentSecondary, size = 15.dp)
                                    Text(
                                        text = if (settings.cloudLlmEnabled) "DayTalk AI 复盘洞察 · 双模" else "DayTalk AI 复盘洞察 · 本机",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.obsidianText,
                                    )
                                }
                                if (briefing != null && !digestState.isRunning) {
                                    Text(
                                        text = "整日重整",
                                        fontSize = 11.sp,
                                        color = palette.accentSecondary,
                                        modifier = Modifier.clickable {
                                            container.localDigest.triggerDailyDigest(
                                                logicalDate = logicalDate,
                                                preferredTier = settings.localModelTier,
                                                forceFullDay = true,
                                            )
                                        },
                                    )
                                }
                            }

                            Text(
                                text = briefing?.oneLiner
                                    ?: "点击上方「一键生成今日复盘」，自动提炼 $logicalDate 的关键事件、双向承诺、术语盲区与 1 句深度觉察。",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.obsidianText,
                            )

                            if (topThree.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    topThree.forEachIndexed { idx, pt ->
                                        Text(
                                            text = "${idx + 1}. $pt",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.obsidianText.copy(alpha = 0.92f),
                                        )
                                    }
                                }
                            }

                            if (!briefing?.insight.isNullOrBlank()) {
                                Text(
                                    text = "觉察：${briefing!!.insight}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.accentSecondary,
                                )
                            }

                            if (commStats != null) {
                                Text(
                                    text = commStats,
                                    fontSize = 11.sp,
                                    color = palette.obsidianMuted,
                                )
                            }
                        }
                    }
                }

                if (events.isNotEmpty()) {
                    item {
                        Text(
                            text = "提炼事件（${events.size} · 点卡片可编辑/标星/回听原声）",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textTertiary,
                        )
                    }
                    items(events, key = { it.id }) { ev ->
                        val pts = remember(ev.pointsJson) { parseJsonStringList(ev.pointsJson) }
                        LiquidGlassCard(
                            cornerRadius = 18.dp,
                            highlightedBorder = ev.starred,
                            onClick = { editingEvent = ev },
                        ) {
                            Column(modifier = Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = (if (ev.starred) "★ " else "") + ev.scene,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.accent,
                                        )
                                        if (ev.editedAtMs != null) {
                                            Text("已手改", fontSize = 10.sp, color = palette.green)
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            "${LogicalClock.formatHm(ev.startAtMs)}–${LogicalClock.formatHm(ev.endAtMs)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.textTertiary,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(palette.glassElevated)
                                                .clickable { playRangeAudio(ev.startAtMs, ev.endAtMs, ev.title) }
                                                .padding(horizontal = 8.dp, vertical = 3.dp),
                                        ) {
                                            Text("▶ 原声", fontSize = 10.5.sp, color = palette.accent)
                                        }
                                    }
                                }
                                Text(ev.title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                                Text(ev.summary, style = MaterialTheme.typography.bodyMedium, color = palette.textSecondary)
                                pts.forEach { p ->
                                    Text("· $p", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf("全部 (${items.size})", "待办与承诺", "没听懂错题", "灵感").forEachIndexed { idx, label ->
                            val active = itemFilter == idx
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (active) palette.accent else palette.glassTop)
                                    .border(1.dp, if (active) palette.accent else palette.rimSoft, RoundedCornerShape(10.dp))
                                    .clickable { itemFilter = idx }
                                    .padding(horizontal = 11.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 11.5.sp,
                                    color = if (active) Color.White else palette.textSecondary,
                                )
                            }
                        }
                    }
                }

                if (filteredItems.isEmpty()) {
                    item {
                        LiquidGlassCard(cornerRadius = 18.dp) {
                            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("暂无此分类条目", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                                Text(
                                    "回到「每日简报」点一次「生成复盘」，AI 会自动提取待办、双向承诺、没听懂的术语错题与灵感。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary,
                                )
                            }
                        }
                    }
                } else {
                    items(filteredItems, key = { it.id }) { item ->
                        val isDone = item.status == "DONE"
                        LiquidGlassCard(cornerRadius = 16.dp, onClick = { editingItem = item }) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.Top,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(if (isDone) palette.green else palette.glassElevated)
                                        .border(1.5.dp, if (isDone) palette.green else palette.rimTop, CircleShape)
                                        .clickable {
                                            scope.launch {
                                                container.database.memoryDao().updateItemStatus(
                                                    id = item.id,
                                                    status = if (isDone) "OPEN" else "DONE",
                                                    doneAtMs = if (isDone) null else System.currentTimeMillis(),
                                                )
                                            }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (isDone) Text("✓", fontSize = 12.sp, color = Color.White)
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            text = kindLabel(item.kind) +
                                                if (item.counterparty.isNotBlank()) " · ${item.counterparty}" else "",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.accent,
                                        )
                                        Text(item.logicalDate, fontSize = 10.5.sp, color = palette.textTertiary)
                                    }
                                    Text(
                                        text = item.content,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                                        ),
                                        color = if (isDone) palette.textTertiary else palette.textPrimary,
                                    )
                                    if (item.explanation.isNotBlank()) {
                                        Text("说明：${item.explanation}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                                    }
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (item.dueAtMs != null) {
                                            Text(
                                                text = "截止 ${formatShortDate(item.dueAtMs)}",
                                                fontSize = 10.5.sp,
                                                color = palette.rose,
                                            )
                                        }
                                        if (item.attributionUncertain) {
                                            Text("待确认归属", fontSize = 10.5.sp, color = palette.textTertiary)
                                        }
                                        if (item.sourceLineId != null) {
                                            Text(
                                                text = "▶ 听原声",
                                                fontSize = 10.5.sp,
                                                color = palette.accent,
                                                modifier = Modifier.clickable {
                                                    playLineById(item.sourceLineId, item.logicalDate, item.content)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                if (!vpModelReady) {
                    item {
                        LiquidGlassCard(cornerRadius = 16.dp, highlightedBorder = true, onClick = onOpenPrivacySheet) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("本机 CAM++ 声纹模型未下载（仅 28 MB）", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                                Text(
                                    "点此进入模型中心一键下载 CAM++ 后，即可离线自动区分「我」与熟人，彻底消除待办归属不确定。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary,
                                )
                            }
                        }
                    }
                }

                item {
                    LiquidGlassCard(cornerRadius = 16.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            BasicTextField(
                                value = newSpeakerName,
                                onValueChange = { newSpeakerName = it },
                                textStyle = TextStyle(color = palette.textPrimary, fontSize = 13.5.sp),
                                cursorBrush = SolidColor(palette.accent),
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                                decorationBox = { inner ->
                                    if (newSpeakerName.isEmpty()) {
                                        Text("添加重点人物（自动加入个人词典）...", fontSize = 13.sp, color = palette.textSecondary)
                                    }
                                    inner()
                                },
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.accent)
                                    .clickable {
                                        val name = newSpeakerName.trim()
                                        if (name.isNotEmpty()) {
                                            scope.launch {
                                                container.database.memoryDao().insertSpeaker(SpeakerEntity(name = name))
                                                if (name.length >= 2) {
                                                    container.database.memoryDao().insertHotword(
                                                        HotwordEntity(word = name, source = "SPEAKER"),
                                                    )
                                                }
                                            }
                                            newSpeakerName = ""
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("添加", style = MaterialTheme.typography.labelMedium, color = Color.White)
                            }
                        }
                    }
                }

                items(speakers, key = { it.id }) { sp ->
                    val openCount = items.count { it.counterparty == sp.name && it.status != "DONE" }
                    val sampleCount = allSamples.count { it.speakerId == sp.id }
                    LiquidGlassCard(cornerRadius = 16.dp, onClick = { selectedSpeaker = sp }) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(if (sp.isOwner) palette.greenSoft else palette.accentSoft),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = sp.name.take(1),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (sp.isOwner) palette.green else palette.accent,
                                )
                            }
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = sp.name + if (sp.isOwner) "（机主）" else "",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.textPrimary,
                                )
                                Text(
                                    text = "声纹样本 $sampleCount 条 · 未完成承诺 $openCount 条 · 点开管理与查历史",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary,
                                )
                            }
                            Text("›", fontSize = 18.sp, color = palette.textTertiary)
                        }
                    }
                }
            }
        }
    }

    // 事件编辑 / 标星 / 删除 / 回听弹窗
    val evTarget = editingEvent
    if (evTarget != null) {
        ModalBottomSheet(
            onDismissRequest = { editingEvent = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            EventEditorSheet(
                event = evTarget,
                onPlay = { playRangeAudio(evTarget.startAtMs, evTarget.endAtMs, evTarget.title) },
                onToggleStar = {
                    scope.launch {
                        container.database.memoryDao().toggleEventStar(evTarget.id, !evTarget.starred)
                    }
                    editingEvent = null
                },
                onSave = { title, summary, scene ->
                    scope.launch {
                        container.database.memoryDao().updateEvent(
                            id = evTarget.id,
                            title = title.trim(),
                            summary = summary.trim(),
                            scene = scene,
                            editedAtMs = System.currentTimeMillis(),
                        )
                    }
                    Toast.makeText(context, "已保存事件修改（后续重整不会覆盖）", Toast.LENGTH_SHORT).show()
                    editingEvent = null
                },
                onDelete = {
                    scope.launch { container.database.memoryDao().softDeleteEvent(evTarget.id) }
                    editingEvent = null
                },
            )
        }
    }

    // 承诺/待办/错题编辑 + 一键加入系统日历 + 原声溯源弹窗
    val itemTarget = editingItem
    if (itemTarget != null) {
        ModalBottomSheet(
            onDismissRequest = { editingItem = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            ItemEditorSheet(
                item = itemTarget,
                onPlaySource = { playLineById(itemTarget.sourceLineId, itemTarget.logicalDate, itemTarget.content) },
                onAddToCalendar = {
                    val startTime = itemTarget.dueAtMs ?: (System.currentTimeMillis() + 3_600_000L)
                    val calIntent = Intent(Intent.ACTION_INSERT).apply {
                        data = CalendarContract.Events.CONTENT_URI
                        putExtra(CalendarContract.Events.TITLE, itemTarget.content)
                        putExtra(
                            CalendarContract.Events.DESCRIPTION,
                            buildString {
                                append("来自 DayTalk（${kindLabel(itemTarget.kind)}）")
                                if (itemTarget.counterparty.isNotBlank()) append("\n相关人：${itemTarget.counterparty}")
                                if (itemTarget.explanation.isNotBlank()) append("\n说明：${itemTarget.explanation}")
                            },
                        )
                        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startTime)
                        putExtra(CalendarContract.EXTRA_EVENT_END_TIME, startTime + 1_800_000L)
                    }
                    runCatching { context.startActivity(calIntent) }
                        .onFailure { Toast.makeText(context, "未找到手机系统日历应用", Toast.LENGTH_SHORT).show() }
                },
                onSave = { content, counterparty, explanation ->
                    scope.launch {
                        container.database.memoryDao().updateItem(
                            id = itemTarget.id,
                            kind = itemTarget.kind,
                            content = content.trim(),
                            counterparty = counterparty.trim(),
                            explanation = explanation.trim(),
                            dueAtMs = itemTarget.dueAtMs,
                        )
                    }
                    editingItem = null
                },
                onDelete = {
                    scope.launch { container.database.memoryDao().softDeleteItem(itemTarget.id) }
                    editingItem = null
                },
            )
        }
    }

    // 人物详情 & 本机声纹录制 / 样本管理 / 历史原话聚合弹窗
    val spTarget = selectedSpeaker
    if (spTarget != null) {
        ModalBottomSheet(
            onDismissRequest = { selectedSpeaker = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            SpeakerDetailAndVoiceprintSheet(
                container = container,
                speaker = spTarget,
                samples = allSamples.filter { it.speakerId == spTarget.id },
                relatedItems = items.filter { it.counterparty == spTarget.name },
                vpModelReady = vpModelReady,
                onOpenModelCenter = {
                    selectedSpeaker = null
                    onOpenPrivacySheet()
                },
                onPlayLine = { line ->
                    playLineById(line.id, line.logicalDate, line.cloudText ?: line.text)
                },
                onDeleteSpeaker = {
                    scope.launch { container.database.memoryDao().deleteSpeaker(spTarget.id) }
                    selectedSpeaker = null
                },
            )
        }
    }
}

@Composable
private fun EventEditorSheet(
    event: MemoryEventEntity,
    onPlay: () -> Unit,
    onToggleStar: () -> Unit,
    onSave: (String, String, String) -> Unit,
    onDelete: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    var title by remember(event.id) { mutableStateOf(event.title) }
    var summary by remember(event.id) { mutableStateOf(event.summary) }
    var scene by remember(event.id) { mutableStateOf(event.scene) }
    val scenes = listOf("工作", "会议", "生活", "灵感自述", "对话", "媒体", "其他")

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("编辑事件卡片", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(palette.accentSoft)
                        .clickable(onClick = onPlay)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text("▶ 回听原声", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (event.starred) palette.accent else palette.glassElevated)
                        .clickable(onClick = onToggleStar)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(
                        text = if (event.starred) "★ 已标星保原音" else "☆ 标星保留",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (event.starred) Color.White else palette.textSecondary,
                    )
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            scenes.forEach { sc ->
                val active = scene == sc
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(if (active) palette.accent else palette.glassElevated)
                        .clickable { scene = sc }
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                ) {
                    Text(sc, fontSize = 11.5.sp, color = if (active) Color.White else palette.textSecondary)
                }
            }
        }

        LiquidGlassCard(cornerRadius = 12.dp) {
            BasicTextField(
                value = title,
                onValueChange = { title = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth().padding(12.dp),
            )
        }
        LiquidGlassCard(cornerRadius = 12.dp) {
            BasicTextField(
                value = summary,
                onValueChange = { summary = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp, lineHeight = 20.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth().padding(12.dp),
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accent)
                    .clickable { if (title.isNotBlank()) onSave(title, summary, scene) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("保存修改", style = MaterialTheme.typography.labelMedium, color = Color.White)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rose.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text("删除", style = MaterialTheme.typography.labelMedium, color = palette.rose)
            }
        }
    }
}

@Composable
private fun ItemEditorSheet(
    item: MemoryItemEntity,
    onPlaySource: () -> Unit,
    onAddToCalendar: () -> Unit,
    onSave: (String, String, String) -> Unit,
    onDelete: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    var content by remember(item.id) { mutableStateOf(item.content) }
    var counterparty by remember(item.id) { mutableStateOf(item.counterparty) }
    var explanation by remember(item.id) { mutableStateOf(item.explanation) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(kindLabel(item.kind), style = MaterialTheme.typography.titleMedium, color = palette.accent)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (item.sourceLineId != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(9.dp))
                            .background(palette.greenSoft)
                            .clickable(onClick = onPlaySource)
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        Text("▶ 原声", style = MaterialTheme.typography.labelMedium, color = palette.green)
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(palette.accentSoft)
                        .clickable(onClick = onAddToCalendar)
                        .padding(horizontal = 9.dp, vertical = 5.dp),
                ) {
                    Text("加入日历", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                }
            }
        }

        LiquidGlassCard(cornerRadius = 12.dp) {
            BasicTextField(
                value = content,
                onValueChange = { content = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.5.sp, lineHeight = 21.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth().padding(12.dp),
            )
        }
        LiquidGlassCard(cornerRadius = 12.dp) {
            BasicTextField(
                value = counterparty,
                onValueChange = { counterparty = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 13.5.sp),
                cursorBrush = SolidColor(palette.accent),
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                decorationBox = { inner ->
                    if (counterparty.isEmpty()) Text("相关人物（可选）", fontSize = 13.sp, color = palette.textTertiary)
                    inner()
                },
            )
        }
        LiquidGlassCard(cornerRadius = 12.dp) {
            BasicTextField(
                value = explanation,
                onValueChange = { explanation = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 13.5.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                decorationBox = { inner ->
                    if (explanation.isEmpty()) Text("补充说明 / 术语解释（可选）", fontSize = 13.sp, color = palette.textTertiary)
                    inner()
                },
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accent)
                    .clickable { if (content.isNotBlank()) onSave(content, counterparty, explanation) }
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("保存", style = MaterialTheme.typography.labelMedium, color = Color.White)
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.glassElevated)
                    .border(1.dp, palette.rose.copy(alpha = 0.5f), RoundedCornerShape(12.dp))
                    .clickable(onClick = onDelete)
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text("删除", style = MaterialTheme.typography.labelMedium, color = palette.rose)
            }
        }
    }
}

@Composable
private fun SpeakerDetailAndVoiceprintSheet(
    container: AppContainer,
    speaker: SpeakerEntity,
    samples: List<VoiceprintSampleEntity>,
    relatedItems: List<MemoryItemEntity>,
    vpModelReady: Boolean,
    onOpenModelCenter: () -> Unit,
    onPlayLine: (TranscriptLineEntity) -> Unit,
    onDeleteSpeaker: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current

    var recordingSample by remember { mutableStateOf(false) }
    var recordProgress by remember { mutableFloatStateOf(0f) }
    var statusMsg by remember { mutableStateOf("") }
    var recentLines by remember(speaker.id) { mutableStateOf<List<TranscriptLineEntity>>(emptyList()) }

    LaunchedEffect(speaker.id) {
        val byId = container.database.transcriptDao().listBySpeakerId(speaker.id, limit = 30)
        recentLines = byId.ifEmpty {
            container.database.transcriptDao().listBySpeakerName(speaker.name, limit = 30)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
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
                text = speaker.name + if (speaker.isOwner) "（机主声纹档案）" else "（人物记忆档案）",
                style = MaterialTheme.typography.titleMedium,
                color = palette.textPrimary,
            )
            if (!speaker.isOwner) {
                Text(
                    text = "删除人物",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.rose,
                    modifier = Modifier.clickable(onClick = onDeleteSpeaker),
                )
            }
        }

        // 本机 CAM++ 声纹录入卡片
        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "本机声纹样本（${samples.size} 条）",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                )
                Text(
                    text = if (speaker.isOwner) {
                        "建议朗读 5 秒普通话或粤语录入 2–3 条样本（如：“今天开会讨论一下嵌入式固件方案和 Gemini 接口优化”）；也可在时间轴点击任意原话直接标「我」自动学习。"
                    } else {
                        "在「今天」时间轴点击此人说过的话 → 选「${speaker.name}」，即可自动截取音频学习本机声纹；也可当面录 5 秒样本。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                if (!vpModelReady) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.accentSoft)
                            .clickable(onClick = onOpenModelCenter)
                            .padding(vertical = 9.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("先去模型中心下载 CAM++ 声纹模型 (28 MB)", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                    }
                } else {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (recordingSample) palette.rose else palette.accent)
                                .clickable(enabled = !recordingSample) {
                                    recordingSample = true
                                    recordProgress = 0f
                                    statusMsg = "请自然说话 5 秒…"
                                    scope.launch {
                                        var wavFile: java.io.File? = null
                                        try {
                                            wavFile = VoiceprintRecorder.recordSampleWav(context, durationSeconds = 5) { p ->
                                                recordProgress = p
                                            }
                                            statusMsg = "正在提取本机 CAM++ 声纹向量…"
                                            val ok = container.asrQueue.enrollVoiceprintFromAudioFile(
                                                audioFile = wavFile,
                                                speakerId = speaker.id,
                                                durationMs = 5_000L,
                                            )
                                            statusMsg = if (ok) "声纹样本已录入并生效 ✓" else "有效人声不足，请在安静环境下靠近手机重试"
                                        } catch (t: Throwable) {
                                            statusMsg = "录入失败：${t.message}"
                                        } finally {
                                            wavFile?.delete()
                                            recordingSample = false
                                        }
                                    }
                                }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (recordingSample) "录音中 ${(recordProgress * 100).toInt()}%…" else "录制 5 秒声纹样本",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color.White,
                            )
                        }
                        if (samples.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(palette.glassElevated)
                                    .border(1.dp, palette.rose.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                                    .clickable {
                                        scope.launch {
                                            container.database.memoryDao().deleteVoiceprintSamplesBySpeaker(speaker.id)
                                            statusMsg = "已清空该人物全部声纹样本"
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                Text("清空", style = MaterialTheme.typography.labelMedium, color = palette.rose)
                            }
                        }
                    }
                }
                if (statusMsg.isNotBlank()) {
                    Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = palette.green)
                }
            }
        }

        if (relatedItems.isNotEmpty()) {
            Text("相关双向承诺与待办（${relatedItems.size}）", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
            relatedItems.take(8).forEach { it ->
                LiquidGlassCard(cornerRadius = 12.dp) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("${kindLabel(it.kind)} · ${it.logicalDate}", fontSize = 11.sp, color = palette.accent)
                        Text(it.content, style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                    }
                }
            }
        }

        Text("已识别的历史对话（${recentLines.size}）", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
        if (recentLines.isEmpty()) {
            Text("暂无标记为此人的对话，录入声纹或在时间轴标记原话后自动聚合在此。", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        } else {
            recentLines.take(15).forEach { line ->
                LiquidGlassCard(cornerRadius = 12.dp, onClick = { onPlayLine(line) }) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${line.logicalDate} ${LogicalClock.formatHms(line.startAtMs)}", fontSize = 10.5.sp, color = palette.textTertiary)
                            Text("▶ 回听", fontSize = 10.5.sp, color = palette.accent)
                        }
                        Text(line.cloudText ?: line.text, style = MaterialTheme.typography.bodySmall, color = palette.textPrimary)
                    }
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

private fun parseJsonStringList(raw: String?): List<String> = runCatching {
    if (raw.isNullOrBlank()) return emptyList()
    val arr = JSONArray(raw)
    List(arr.length()) { arr.optString(it).trim() }.filter { it.isNotEmpty() }
}.getOrDefault(emptyList())

private fun parseCommStats(raw: String?): String? = runCatching {
    if (raw.isNullOrBlank()) return null
    val obj = JSONObject(raw)
    val lines = obj.optInt("lineCount", 0)
    if (lines <= 0) return null
    val owner = obj.optInt("ownerLineCount", 0)
    val model = obj.optString("model", "")
    val ratio = if (owner > 0) " · 我发言 ${(owner * 100) / lines}%" else ""
    "统计：有效原话 $lines 句$ratio" + if (model.isNotBlank()) " · 引擎 $model" else ""
}.getOrNull()

private fun formatShortDate(epochMs: Long): String =
    SimpleDateFormat("MM-dd", Locale.CHINA).format(Date(epochMs))

private fun kindLabel(kind: String): String = when (kind) {
    "MY_PROMISE" -> "我答应的"
    "THEIR_PROMISE" -> "对方答应我"
    "CONFUSION" -> "没听懂错题"
    "IDEA" -> "灵感想法"
    else -> "待办"
}
