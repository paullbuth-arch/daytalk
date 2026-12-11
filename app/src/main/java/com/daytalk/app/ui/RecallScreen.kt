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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daytalk.app.AppContainer
import com.daytalk.app.core.LogicalClock
import com.daytalk.app.data.TranscriptLineEntity
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch

@Composable
fun RecallScreen(
    container: AppContainer,
    onOpenPrivacySheet: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<TranscriptLineEntity>>(emptyList()) }
    var searched by remember { mutableStateOf(false) }

    fun executeSearch(term: String) {
        val trimmed = term.trim()
        query = trimmed
        if (trimmed.isEmpty()) return
        scope.launch {
            results = container.database.transcriptDao().searchLinesFtsWithExactFilter(trimmed)
            searched = true
        }
    }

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
                    Text("离线秒搜历史原话 · 点击直听原声", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    Text("回忆回溯", style = MaterialTheme.typography.titleLarge, color = palette.textPrimary)
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.glassElevated)
                        .border(1.dp, palette.rimTop, RoundedCornerShape(999.dp))
                        .clickable(onClick = onOpenPrivacySheet)
                        .padding(horizontal = 11.dp, vertical = 6.dp),
                ) {
                    Text("🛡️ 0 联网", style = MaterialTheme.typography.labelMedium, color = palette.green)
                }
            }
        }

        item {
            LiquidGlassCard(cornerRadius = 22.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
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
                                Text("搜往事原话、人名或专业术语...", fontSize = 13.5.sp, color = palette.textSecondary)
                            }
                            inner()
                        },
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.textPrimary)
                            .clickable { executeSearch(query) }
                            .padding(horizontal = 13.dp, vertical = 6.dp),
                    ) {
                        Text("查证", style = MaterialTheme.typography.labelMedium, color = palette.canvas)
                    }
                }
            }
        }

        if (searched && results.isEmpty()) {
            item {
                LiquidGlassCard(cornerRadius = 22.dp) {
                    Text(
                        text = "未在本地原话档案中找到「$query」。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textSecondary,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        } else if (results.isNotEmpty()) {
            items(results, key = { it.id }) { line ->
                val displayText = line.cloudText ?: line.text
                LiquidGlassCard(
                    cornerRadius = 20.dp,
                    onClick = {
                        scope.launch {
                            val chunk = container.database.audioChunkDao().getById(line.chunkId)
                            if (chunk != null) {
                                container.player.playFile(
                                    filePath = chunk.filePath,
                                    titleLine = displayText.take(32),
                                    subtitle = "${line.logicalDate} ${LogicalClock.formatHms(line.startAtMs)} · 原声查证",
                                )
                            }
                        }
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
                            Text("▶ 回听原声", fontSize = 11.sp, color = palette.green)
                        }
                        Text(displayText, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                    }
                }
            }
        } else {
            item {
                Text("快捷回溯", style = MaterialTheme.typography.labelMedium, color = palette.textTertiary)
            }
            val presets = listOf("答应", "固件", "方案", "灵感")
            items(presets) { word ->
                LiquidGlassCard(cornerRadius = 18.dp, onClick = { executeSearch(word) }) {
                    Text(
                        text = "💬 搜索包含「$word」的历史原话",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.textPrimary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    )
                }
            }
        }
    }
}
