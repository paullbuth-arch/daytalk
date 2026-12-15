package com.daytalk.app.ui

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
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
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.BookmarkEntity
import com.daytalk.app.data.MemoryEventEntity
import com.daytalk.app.data.MemoryItemEntity
import com.daytalk.app.data.TranscriptLineEntity
import com.daytalk.app.llm.RecallVerifyResult
import com.daytalk.app.ui.components.GlyvaCapsuleTabRow
import com.daytalk.app.ui.components.GlyvaLiquidCoralButton
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.SogasoSparkleIcon
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.format.DateTimeFormatter

@Composable
fun RecallScreen(
    container: AppContainer,
    settings: DayTalkSettings,
    onOpenPrivacySheet: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current

    var query by remember { mutableStateOf("") }
    var dateRangeIdx by remember { mutableIntStateOf(0) } // 0=全部 1=近7天 2=近30天
    var lineResults by remember { mutableStateOf<List<TranscriptLineEntity>>(emptyList()) }
    var eventResults by remember { mutableStateOf<List<MemoryEventEntity>>(emptyList()) }
    var itemResults by remember { mutableStateOf<List<MemoryItemEntity>>(emptyList()) }
    var bookmarkResults by remember { mutableStateOf<List<BookmarkEntity>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }

    var verifying by remember { mutableStateOf(false) }
    var verifyResult by remember { mutableStateOf<RecallVerifyResult?>(null) }

    val recentBookmarks by container.database.memoryDao()
        .observeAllBookmarks(limit = 5)
        .collectAsState(initial = emptyList())
    val recentEvents by container.database.memoryDao()
        .observeRecentEvents(limit = 6)
        .collectAsState(initial = emptyList())

    fun fromDateForRange(idx: Int): String? {
        val today = LocalDate.now()
        val fmt = DateTimeFormatter.ISO_LOCAL_DATE
        return when (idx) {
            1 -> today.minusDays(7).format(fmt)
            2 -> today.minusDays(30).format(fmt)
            else -> null
        }
    }

    fun executeSearch(term: String, rangeIdx: Int = dateRangeIdx) {
        val trimmed = term.trim()
        query = trimmed
        if (trimmed.isEmpty()) return
        verifyResult = null
        scope.launch {
            val fromDate = fromDateForRange(rangeIdx)
            lineResults = container.database.transcriptDao()
                .searchLinesFtsWithExactFilter(trimmed, limit = 60, fromDate = fromDate)
            eventResults = container.database.memoryDao()
                .searchEventsFtsWithExactFilter(trimmed, limit = 20)
                .filter { fromDate == null || it.logicalDate >= fromDate }
            itemResults = container.database.memoryDao()
                .searchItemsSubstring(trimmed, limit = 20)
                .filter { fromDate == null || it.logicalDate >= fromDate }
            bookmarkResults = container.database.memoryDao()
                .searchBookmarksSubstring(trimmed, limit = 15)
                .filter { fromDate == null || it.logicalDate >= fromDate }
            searched = true
        }
    }

    fun playChunkAt(chunkId: Long, lineStartMs: Long, title: String, subtitle: String) {
        scope.launch {
            val chunk = container.database.audioChunkDao().getById(chunkId)
            if (chunk == null || chunk.audioDeleted) {
                Toast.makeText(context, "该段原声已清理（文字记录保留）", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val offset = (lineStartMs - chunk.startAtMs).coerceAtLeast(0L)
            container.player.playFile(
                filePath = chunk.filePath,
                titleLine = title.take(32),
                subtitle = subtitle,
                seekToMs = offset,
            )
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 176.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("记忆检索", style = MaterialTheme.typography.titleLarge, color = palette.textPrimary)
                    Text("搜你说过的原话、约定与事件，支持 AI 溯源作答", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.glassTop)
                        .border(1.dp, palette.rimSoft, RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenPrivacySheet)
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = if (settings.cloudLlmEnabled) "云端+本地" else "离线检索",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (settings.cloudLlmEnabled) palette.accent else palette.green,
                    )
                }
            }
        }

        // 搜索栏
        item {
            LiquidGlassCard(cornerRadius = 16.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicTextField(
                        value = query,
                        onValueChange = { query = it },
                        textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp),
                        cursorBrush = SolidColor(palette.accent),
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            if (query.isEmpty()) {
                                Text("搜关键词、人名、约定，或直接提问...", fontSize = 13.5.sp, color = palette.textSecondary)
                            }
                            inner()
                        },
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.accent)
                            .clickable { executeSearch(query) }
                            .padding(horizontal = 13.dp, vertical = 6.dp),
                    ) {
                        Text("搜索", style = MaterialTheme.typography.labelMedium, color = Color.White)
                    }
                }
            }
        }

        // 日期范围胶囊筛选（Glyva 高亮白胶囊）
        item {
            GlyvaCapsuleTabRow(
                options = listOf("全部时间", "近 7 天", "近 30 天"),
                selectedIndex = dateRangeIdx,
                onSelect = { idx ->
                    dateRangeIdx = idx
                    if (query.isNotBlank()) executeSearch(query, idx)
                },
            )
        }

        if (searched && lineResults.isNotEmpty()) {
            item {
                GlyvaLiquidCoralButton(
                    text = if (verifying) "AI 正在核验原话证据…" else "AI 证据级查证（附原声引用）",
                    enabled = !verifying,
                    leadingIcon = { SogasoSparkleIcon(color = Color.White, size = 16.dp) },
                    onClick = {
                        verifying = true
                        scope.launch {
                            verifyResult = container.localDigest.runRecallVerify(query, lineResults)
                            verifying = false
                        }
                    },
                )
            }
        }

        // AI 证据级查证结果卡（Glyva 图 3 珊瑚底部辉光分析卡风格）
        val vr = verifyResult
        if (vr != null) {
            item {
                LiquidGlassCard(
                    cornerRadius = 22.dp,
                    obsidianContrast = true,
                    highlightedBorder = true,
                    cornerGlowColor = palette.accent,
                    cornerGlowX = 0.84f,
                    cornerGlowY = 0.90f,
                    cornerGlowStrength = 0.34f,
                ) {
                    Column(modifier = Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("AI 证据级查证 · ${vr.backendLabel}", style = MaterialTheme.typography.labelMedium, color = palette.accentSecondary)
                            if (vr.elapsedMs > 0L) {
                                Text("${"%.1f".format(vr.elapsedMs / 1000f)}s", fontSize = 10.5.sp, color = palette.obsidianMuted)
                            }
                        }
                        if (!vr.error.isNullOrBlank()) {
                            Text(vr.error, style = MaterialTheme.typography.bodySmall, color = palette.rose)
                        } else {
                            Text(vr.answer, style = MaterialTheme.typography.bodyMedium, color = palette.obsidianText)
                            if (vr.citations.isNotEmpty()) {
                                Text("点击下方出处直跳原声：", fontSize = 11.sp, color = palette.obsidianMuted)
                                Row(
                                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    vr.citations.forEach { c ->
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(9.dp))
                                                .background(Color.White.copy(alpha = 0.12f))
                                                .clickable {
                                                    playChunkAt(
                                                        chunkId = c.chunkId,
                                                        lineStartMs = c.startAtMs,
                                                        title = c.excerpt,
                                                        subtitle = "[^${c.refIndex}] ${c.logicalDate} ${LogicalClock.formatHms(c.startAtMs)}",
                                                    )
                                                }
                                                .padding(horizontal = 9.dp, vertical = 5.dp),
                                        ) {
                                            Text(
                                                text = "▶ [${c.refIndex}] ${c.logicalDate.takeLast(5)} ${LogicalClock.formatHm(c.startAtMs)}",
                                                fontSize = 11.sp,
                                                color = palette.green,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        val totalHits = lineResults.size + eventResults.size + itemResults.size + bookmarkResults.size
        if (searched && totalHits == 0) {
            item {
                LiquidGlassCard(cornerRadius = 16.dp) {
                    Text(
                        text = "未在本地原话、事件、待办或书签中找到「$query」。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else if (searched) {
            if (eventResults.isNotEmpty()) {
                item {
                    Text("命中事件（${eventResults.size}）", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
                }
                items(eventResults, key = { "rev_${it.id}" }) { ev ->
                    LiquidGlassCard(cornerRadius = 16.dp) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${ev.logicalDate} · ${ev.scene}", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                            Text(ev.title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Text(ev.summary, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                        }
                    }
                }
            }

            if (itemResults.isNotEmpty()) {
                item {
                    Text("命中待办与疑问（${itemResults.size}）", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
                }
                items(itemResults, key = { "rit_${it.id}" }) { it ->
                    val friendlyKind = when (it.kind) {
                        "MY_PROMISE" -> "我答应的"
                        "THEIR_PROMISE" -> "对方答应我"
                        "CONFUSION" -> "待查疑问"
                        "IDEA" -> "灵感想法"
                        else -> "待办"
                    }
                    LiquidGlassCard(cornerRadius = 16.dp) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("${it.logicalDate} · $friendlyKind", style = MaterialTheme.typography.labelMedium, color = palette.purple)
                            Text(it.content, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                            if (it.explanation.isNotBlank()) {
                                Text(it.explanation, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                            }
                        }
                    }
                }
            }

            if (bookmarkResults.isNotEmpty()) {
                item {
                    Text("命中打点书签（${bookmarkResults.size}）", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
                }
                items(bookmarkResults, key = { "rbm_${it.id}" }) { bm ->
                    LiquidGlassCard(cornerRadius = 16.dp) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("${bm.logicalDate} ${LogicalClock.formatHms(bm.createdAtMs)}", style = MaterialTheme.typography.labelMedium, color = palette.green)
                            Text(bm.note, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                        }
                    }
                }
            }

            if (lineResults.isNotEmpty()) {
                item {
                    Text("命中原话（${lineResults.size} · 点击精准跳转原声）", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
                }
                items(lineResults, key = { "rln_${it.id}" }) { line ->
                    val displayText = line.cloudText ?: line.text
                    LiquidGlassCard(
                        cornerRadius = 16.dp,
                        onClick = {
                            playChunkAt(
                                chunkId = line.chunkId,
                                lineStartMs = line.startAtMs,
                                title = displayText,
                                subtitle = "${line.logicalDate} ${LogicalClock.formatHms(line.startAtMs)} · 原声查证",
                            )
                        },
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${line.logicalDate} ${LogicalClock.formatHms(line.startAtMs)} · ${line.speakerName}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accent,
                                )
                                Text("▶ 精准回听", fontSize = 11.sp, color = palette.green)
                            }
                            Text(displayText, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                        }
                    }
                }
            }
        } else {
            item {
                Text("常用检索词", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
            }
            item {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf("答应", "会议", "方案", "计划", "灵感").forEach { word ->
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(palette.glassTop)
                                .border(1.dp, palette.rimSoft, RoundedCornerShape(999.dp))
                                .clickable { executeSearch(word) }
                                .padding(horizontal = 14.dp, vertical = 7.dp),
                        ) {
                            Text(word, style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                        }
                    }
                }
            }

            if (recentBookmarks.isNotEmpty()) {
                item {
                    Text("最近重点书签", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
                }
                items(recentBookmarks, key = { "idle_bm_${it.id}" }) { bm ->
                    LiquidGlassCard(
                        cornerRadius = 14.dp,
                        onClick = {
                            scope.launch {
                                val overlapping = container.database.audioChunkDao()
                                    .overlappingRange(bm.windowStartMs, bm.windowEndMs)
                                val chunk = overlapping.firstOrNull { !it.audioDeleted }
                                if (chunk == null) {
                                    Toast.makeText(context, "该书签原声已清理", Toast.LENGTH_SHORT).show()
                                } else {
                                    playChunkAt(
                                        chunkId = chunk.id,
                                        lineStartMs = (bm.createdAtMs - 5_000L).coerceAtLeast(chunk.startAtMs),
                                        title = bm.note.ifBlank { "重点书签 · ${LogicalClock.formatHms(bm.createdAtMs)}" },
                                        subtitle = "${bm.logicalDate} ${LogicalClock.formatHms(bm.createdAtMs)} · 书签回听",
                                    )
                                }
                            }
                        },
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    "${bm.logicalDate} ${LogicalClock.formatHms(bm.createdAtMs)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.green,
                                )
                                Text("▶ 回听", fontSize = 11.sp, color = palette.accent)
                            }
                            Text(
                                text = bm.note.ifBlank { "已标记重点时刻（点击回听前后原声）" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.textPrimary,
                            )
                        }
                    }
                }
            }

            if (recentEvents.isNotEmpty()) {
                item {
                    Text("近期关键事件", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
                }
                items(recentEvents, key = { "idle_ev_${it.id}" }) { ev ->
                    LiquidGlassCard(
                        cornerRadius = 14.dp,
                        onClick = { executeSearch(ev.title.take(12)) },
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("${ev.logicalDate} · ${ev.scene}", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                            Text(ev.title, style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Text(ev.summary, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary, maxLines = 2)
                        }
                    }
                }
            } else if (recentBookmarks.isEmpty()) {
                item {
                    LiquidGlassCard(cornerRadius = 16.dp) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                            Text("随时检索你说过的每一句话", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                            Text(
                                "输入人名、项目词或日期范围即可秒搜原话与事件，并让 AI 带原声时间戳帮你查证。",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                            )
                        }
                    }
                }
            }
        }
    }
}
