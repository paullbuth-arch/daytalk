package com.daytalk.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.AppContainer
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.HotwordEntity
import com.daytalk.app.data.SpeakerEntity
import com.daytalk.app.llm.LocalLlmModelRegistry
import com.daytalk.app.ui.components.DotMatrixText
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.SogasoTriModePill
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch
import org.json.JSONArray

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
    val logicalDate = remember(settings.dayBoundaryHour) {
        LogicalClock.todayLogicalDate(settings.dayBoundaryHour)
    }

    var subTab by remember(initialSubTab) { mutableIntStateOf(initialSubTab) }
    var newSpeakerName by remember { mutableStateOf("") }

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
    val digestState by container.localDigest.state.collectAsState()
    val llmInstalled = remember(settings.localModelTier) {
        LocalLlmModelRegistry.resolveInstalledModelFile(context, settings.localModelTier) != null
    }
    val topThree = remember(briefing?.topThreeJson) { parseJsonStringList(briefing?.topThreeJson) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 168.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("伴随 · 复盘 · 成长", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    Text("每日复盘", style = MaterialTheme.typography.titleLarge, color = palette.textPrimary)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.glassElevated)
                        .border(1.dp, palette.rimTop, RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenPrivacySheet)
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                ) {
                    Text(
                        text = if (llmInstalled) "🛡️ 离线大脑就绪" else "🛡️ 离线大脑",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.green,
                    )
                }
            }
        }

        item {
            SogasoTriModePill(
                options = listOf("3 分钟简报", "承诺与成长", "人物记忆"),
                selectedIndex = subTab,
                onSelect = { subTab = it },
            )
        }

        when (subTab) {
            0 -> {
                item {
                    LiquidGlassCard(cornerRadius = 26.dp, obsidianContrast = true) {
                        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(11.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "3 分钟每日减负简报 · 纯本机离线",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = palette.accent,
                                )
                                Text(
                                    text = logicalDate,
                                    fontSize = 11.sp,
                                    color = palette.obsidianMuted,
                                )
                            }

                            Text(
                                text = briefing?.oneLiner
                                    ?: "点击下方按钮，100% 在本机离线提炼今日「3 件关键事 + 双向承诺 + 成长盲区 + 1 句自我觉察」。",
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.obsidianText,
                            )

                            if (topThree.isNotEmpty()) {
                                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    topThree.forEachIndexed { idx, pt ->
                                        Text(
                                            text = "${idx + 1}. $pt",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.obsidianText.copy(alpha = 0.9f),
                                        )
                                    }
                                }
                            }

                            if (!briefing?.insight.isNullOrBlank()) {
                                Text(
                                    text = "✦ 觉察：${briefing!!.insight}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.accentSecondary,
                                )
                            }

                            if (digestState.isRunning) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = digestState.stageLabel,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.accent,
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(palette.obsidianMuted.copy(alpha = 0.25f)),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth(digestState.progress.coerceIn(0.08f, 1f))
                                                .height(4.dp)
                                                .background(Brush.horizontalGradient(listOf(palette.accent, palette.green))),
                                        )
                                    }
                                }
                            } else {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.Bottom,
                                ) {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        DotMatrixText(
                                            text = events.size.toString().padStart(2, '0'),
                                            dotSize = 3.dp,
                                            color = palette.obsidianText,
                                        )
                                        Text("今日核心事件数", fontSize = 11.sp, color = palette.obsidianMuted)
                                    }
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(999.dp))
                                            .background(palette.accent)
                                            .clickable {
                                                container.localDigest.triggerDailyDigest(logicalDate, settings.localModelTier)
                                            }
                                            .padding(horizontal = 15.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            text = if (briefing == null) "✦ 本机生成复盘" else "✦ 重新提炼今日",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = palette.canvas,
                                        )
                                    }
                                }
                            }

                            if (!digestState.lastError.isNullOrBlank()) {
                                Text(
                                    text = digestState.lastError!!,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.rose,
                                )
                            } else if (digestState.lastSummaryNote.isNotBlank()) {
                                Text(
                                    text = "🛡️ ${digestState.lastSummaryNote}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.green,
                                )
                            }
                        }
                    }
                }

                if (events.isNotEmpty()) {
                    item {
                        Text(
                            text = "今日 AI 提炼事件（${events.size}）",
                            style = MaterialTheme.typography.labelMedium,
                            color = palette.textTertiary,
                        )
                    }
                    items(events, key = { it.id }) { ev ->
                        val pts = remember(ev.pointsJson) { parseJsonStringList(ev.pointsJson) }
                        LiquidGlassCard(cornerRadius = 22.dp) {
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
                                pts.forEach { p ->
                                    Text("· $p", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                                }
                            }
                        }
                    }
                }
            }

            1 -> {
                if (items.isEmpty()) {
                    item {
                        LiquidGlassCard(cornerRadius = 24.dp) {
                            Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("暂无待跟进承诺或错题", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                                Text(
                                    "回到「3 分钟简报」点一次「✦ 本机生成复盘」，本机 AI 会自动把你今天说过的承诺、待办和成长复盘沉淀到这里。",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.textSecondary,
                                )
                            }
                        }
                    }
                } else {
                    items(items, key = { it.id }) { item ->
                        val isDone = item.status == "DONE"
                        LiquidGlassCard(cornerRadius = 22.dp) {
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
                                    if (isDone) Text("✓", fontSize = 12.sp, color = palette.canvas)
                                }
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = kindLabel(item.kind) +
                                            if (item.counterparty.isNotBlank()) " · ${item.counterparty}" else "",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = palette.accent,
                                    )
                                    Text(
                                        text = item.content,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            textDecoration = if (isDone) TextDecoration.LineThrough else TextDecoration.None,
                                        ),
                                        color = if (isDone) palette.textTertiary else palette.textPrimary,
                                    )
                                    if (item.explanation.isNotBlank()) {
                                        Text(
                                            text = "解释：${item.explanation}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.textSecondary,
                                        )
                                    }
                                    if (item.attributionUncertain) {
                                        Text("声纹待核对归属", fontSize = 11.sp, color = palette.textTertiary)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            else -> {
                item {
                    LiquidGlassCard(cornerRadius = 20.dp) {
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
                                        Text("添加重点人物（自动入同音词典）...", fontSize = 13.sp, color = palette.textSecondary)
                                    }
                                    inner()
                                },
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(palette.textPrimary)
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
                                Text("添加", style = MaterialTheme.typography.labelMedium, color = palette.canvas)
                            }
                        }
                    }
                }

                items(speakers, key = { it.id }) { sp ->
                    val openCount = items.count { it.counterparty == sp.name && it.status != "DONE" }
                    LiquidGlassCard(cornerRadius = 22.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .clip(CircleShape)
                                    .background(if (sp.isOwner) palette.greenSoft else palette.accentSoft)
                                    .border(1.dp, if (sp.isOwner) palette.green else palette.accent, CircleShape),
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
                                    text = "未兑现双向承诺 $openCount 条 · 已关联历史对话与个人词典",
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
}

private fun parseJsonStringList(raw: String?): List<String> = runCatching {
    if (raw.isNullOrBlank()) return emptyList()
    val arr = JSONArray(raw)
    List(arr.length()) { arr.optString(it).trim() }.filter { it.isNotEmpty() }
}.getOrDefault(emptyList())

private fun kindLabel(kind: String): String = when (kind) {
    "MY_PROMISE" -> "📤 我答应的"
    "THEIR_PROMISE" -> "📥 对方答应我"
    "CONFUSION" -> "❓ 没听懂错题"
    "IDEA" -> "💡 独处灵感"
    else -> "待办"
}
