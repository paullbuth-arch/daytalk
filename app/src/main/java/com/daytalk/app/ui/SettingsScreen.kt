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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daytalk.app.AppContainer
import com.daytalk.app.BuildConfig
import com.daytalk.app.audio.CaptureRunState
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.KeepAliveHealthStatus
import com.daytalk.app.core.KeepAliveHelper
import com.daytalk.app.core.PlaybackPolicy
import com.daytalk.app.core.SecretStore
import com.daytalk.app.core.SogasoThemeStyle
import com.daytalk.app.data.HotwordEntity
import com.daytalk.app.diagnostics.M0BenchRunner
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch

/**
 * 商业级极简「我的」页：
 * - 普通用户只见 5 项克制设置，零调试噪音；
 * - 连点「关于 DayTalk」版本号 5 次解锁隐藏的「开发者实验室（M0 五项真机门禁 & 极客云端外挂）」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    container: AppContainer,
    settings: DayTalkSettings,
    onOpenPrivacySheet: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val palette = LocalSogasoPalette.current
    val hotwords by container.database.memoryDao().observeHotwords().collectAsState(initial = emptyList())
    val captureSnap by CaptureService.snapshot.collectAsState()

    var versionTapCount by remember { mutableIntStateOf(0) }
    var labUnlocked by remember { mutableStateOf(false) }
    var showLabSheet by remember { mutableStateOf(false) }
    var showHotwordSheet by remember { mutableStateOf(false) }
    var showKeepAliveSheet by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val keepAliveHealth = remember(resumeTick, captureSnap.runState, settings.excludeFromRecents) {
        KeepAliveHelper.inspectHealth(
            context = context,
            captureProcessAlive = captureSnap.runState != CaptureRunState.STOPPED,
            excludeFromRecents = settings.excludeFromRecents,
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 8.dp, bottom = 168.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text("AI 时代的伴随 · 复盘 · 成长", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Text("我的档案", style = MaterialTheme.typography.titleLarge, color = palette.textPrimary)
            }
        }

        // 曜石撞色隐私护盾横幅
        item {
            LiquidGlassCard(
                cornerRadius = 24.dp,
                obsidianContrast = true,
                onClick = onOpenPrivacySheet,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("🛡️ 100% 全本地隐私护盾", style = MaterialTheme.typography.titleMedium, color = palette.green)
                        Text(
                            "仅需麦 + 通知 2 权限 · 音频 ${settings.audioRetentionDays} 天自动瘦身 · 0 静默上传",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.obsidianMuted,
                        )
                    }
                    Text("›", style = MaterialTheme.typography.titleLarge, color = palette.obsidianMuted)
                }
            }
        }

        // 核心设置卡片（含 24h 后台常驻保护）
        item {
            LiquidGlassCard(cornerRadius = 24.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SettingGlassRow(
                        title = "24h 后台常驻保护",
                        subtitle = buildString {
                            append("独立轻量采集进程")
                            append(if (keepAliveHealth.ignoringBatteryOptimizations) " · 电池已放行" else " · 建议放行电池")
                            if (settings.excludeFromRecents) append(" · 防误划已开")
                        },
                        badgeText = if (keepAliveHealth.fullyProtected) "已保护" else "去体检",
                        badgeGreen = keepAliveHealth.fullyProtected,
                        onClick = { showKeepAliveSheet = true },
                    )
                    HorizontalDivider(color = palette.rimSoft)

                    SettingGlassRow(
                        title = "本机外放策略",
                        subtitle = "插耳机不误判 · 外放默认不提待办",
                        badgeText = settings.playbackPolicy.label,
                        onClick = {
                            val entries = PlaybackPolicy.entries
                            val next = entries[(entries.indexOf(settings.playbackPolicy) + 1) % entries.size]
                            scope.launch { container.preferences.setPlaybackPolicy(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)

                    SettingGlassRow(
                        title = "本地 AI 模型中心",
                        subtitle = "离线语音转写 + 本机复盘大脑 · 全程 0 离机",
                        badgeText = settings.localModelTier.label,
                        badgeGreen = true,
                        onClick = onOpenPrivacySheet,
                    )
                    HorizontalDivider(color = palette.rimSoft)

                    SettingGlassRow(
                        title = "个人专属词典",
                        subtitle = "${hotwords.size} 个常用人名与术语 · 越用越懂你",
                        badgeText = "管理 ›",
                        onClick = { showHotwordSheet = true },
                    )
                    HorizontalDivider(color = palette.rimSoft)

                    SettingGlassRow(
                        title = "界面主题外观",
                        subtitle = "暖琥珀暗黑 / 极光青柠 / 瓷白撞色",
                        badgeText = settings.themeStyle.label,
                        onClick = {
                            val all = SogasoThemeStyle.entries
                            val next = all[(all.indexOf(settings.themeStyle) + 1) % all.size]
                            scope.launch { container.preferences.setThemeStyle(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)

                    SettingGlassRow(
                        title = "关于 DayTalk",
                        subtitle = if (labUnlocked) "开发者实验室已解锁（点此打开）" else "AI 时代的伴随 · 复盘 · 成长",
                        badgeText = "v${BuildConfig.VERSION_NAME}",
                        onClick = {
                            if (labUnlocked) {
                                showLabSheet = true
                            } else {
                                versionTapCount++
                                if (versionTapCount >= 5) {
                                    labUnlocked = true
                                    showLabSheet = true
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    if (showKeepAliveSheet) {
        ModalBottomSheet(
            onDismissRequest = { showKeepAliveSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            KeepAliveGuideSheet(
                health = keepAliveHealth,
                excludeFromRecents = settings.excludeFromRecents,
                onToggleExcludeFromRecents = { enabled ->
                    scope.launch { container.preferences.setExcludeFromRecents(enabled) }
                },
                onRequestBatteryWhitelist = { KeepAliveHelper.requestIgnoreBatteryOptimizations(context) },
                onOpenOemSettings = { KeepAliveHelper.openOemBackgroundSettings(context) },
                onOpenAppDetails = { KeepAliveHelper.openAppDetailsSettings(context) },
            )
        }
    }

    if (showHotwordSheet) {
        ModalBottomSheet(
            onDismissRequest = { showHotwordSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            HotwordSheetContent(container = container, hotwords = hotwords)
        }
    }

    if (showLabSheet) {
        ModalBottomSheet(
            onDismissRequest = { showLabSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            HiddenDeveloperLabSheet(container = container)
        }
    }
}

@Composable
private fun SettingGlassRow(
    title: String,
    subtitle: String,
    badgeText: String,
    badgeGreen: Boolean = false,
    onClick: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (badgeGreen) palette.greenSoft else palette.accentSoft)
                .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
            Text(
                text = badgeText,
                style = MaterialTheme.typography.labelMedium,
                color = if (badgeGreen) palette.green else palette.accent,
            )
        }
    }
}

@Composable
private fun KeepAliveGuideSheet(
    health: KeepAliveHealthStatus,
    excludeFromRecents: Boolean,
    onToggleExcludeFromRecents: (Boolean) -> Unit,
    onRequestBatteryWhitelist: () -> Unit,
    onOpenOemSettings: () -> Unit,
    onOpenAppDetails: () -> Unit,
) {
    val palette = LocalSogasoPalette.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("24h 后台常驻体检", style = MaterialTheme.typography.titleMedium, color = palette.accent)
        Text(
            text = "已识别本机系统：${health.oem.displayName}。完成下方设置后，锁屏待机与日常切后台可持续伴随记录。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )

        // 实时 3 项状态卡片
        LiquidGlassCard(cornerRadius = 20.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HealthCheckRow(
                    title = "独立轻量采集进程 (:capture)",
                    detail = if (health.captureProcessAlive) "正在后台独立守护（与界面隔离）" else "开启伴随记录后自动独立运行",
                    ok = health.captureProcessAlive,
                    okLabel = "运行中",
                    pendingLabel = "待机",
                )
                HorizontalDivider(color = palette.rimSoft)
                HealthCheckRow(
                    title = "系统电池优化白名单",
                    detail = if (health.ignoringBatteryOptimizations) "已不受省电策略限制，息屏不断录" else "未放行，息屏后可能被系统挂起",
                    ok = health.ignoringBatteryOptimizations,
                    okLabel = "已放行 ✓",
                    pendingLabel = "待放行",
                )
                HorizontalDivider(color = palette.rimSoft)
                HealthCheckRow(
                    title = "前台通知常驻权限",
                    detail = if (health.notificationsEnabled) "已允许状态栏静默驻留与异常提醒" else "未开启，前台服务可能失去系统保护",
                    ok = health.notificationsEnabled,
                    okLabel = "已开启 ✓",
                    pendingLabel = "未开启",
                )
            }
        }

        // 1. 防误划隐藏多任务保护
        LiquidGlassCard(cornerRadius = 20.dp) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onToggleExcludeFromRecents(!excludeFromRecents) }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("防误划后台保护（隐藏多任务卡片）", style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                    Text(
                        text = "开启后切回桌面不在最近任务显示，一键清理垃圾桶不会误杀录音；点通知栏或桌面图标随时回来。",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.textSecondary,
                    )
                }
                Switch(
                    checked = excludeFromRecents,
                    onCheckedChange = onToggleExcludeFromRecents,
                )
            }
        }

        // 2. 一键直达按钮组
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(if (health.ignoringBatteryOptimizations) palette.greenSoft else palette.accentSoft)
                    .border(
                        1.dp,
                        if (health.ignoringBatteryOptimizations) palette.green else palette.accent,
                        RoundedCornerShape(16.dp),
                    )
                    .clickable(onClick = onRequestBatteryWhitelist)
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (health.ignoringBatteryOptimizations) "✓ 电池已放行" else "1. 放行电池优化",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (health.ignoringBatteryOptimizations) palette.green else palette.accent,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.accentSoft)
                    .border(1.dp, palette.accent, RoundedCornerShape(16.dp))
                    .clickable(onClick = onOpenOemSettings)
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "2. 本机后台权限",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                )
            }
        }

        // 3. 对应 ROM 精确步骤 + 下拉磁贴提示
        LiquidGlassCard(cornerRadius = 18.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("本机推荐设置路径", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                Text("• ${health.oem.batteryPathHint}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Text("• ${health.oem.lockCardHint}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Text(
                    text = "• 下拉系统控制中心 → 编辑快捷开关，可添加「DayTalk 伴随」磁贴，1 秒随时开关。",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textSecondary,
                )
                Text(
                    text = "打开系统应用详情 ›",
                    style = MaterialTheme.typography.labelMedium,
                    color = palette.accent,
                    modifier = Modifier.clickable(onClick = onOpenAppDetails).padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun HealthCheckRow(
    title: String,
    detail: String,
    ok: Boolean,
    okLabel: String,
    pendingLabel: String,
) {
    val palette = LocalSogasoPalette.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (ok) palette.greenSoft else palette.accentSoft)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        ) {
            Text(
                text = if (ok) okLabel else pendingLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (ok) palette.green else palette.accent,
            )
        }
    }
}

@Composable
private fun HotwordSheetContent(
    container: AppContainer,
    hotwords: List<HotwordEntity>,
) {
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    var draft by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("个人同音词典（0.4ms 离线纠错飞轮）", style = MaterialTheme.typography.titleMedium, color = palette.accent)
        LiquidGlassCard(cornerRadius = 18.dp) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                BasicTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp),
                    cursorBrush = SolidColor(palette.accent),
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                    decorationBox = { inner ->
                        if (draft.isEmpty()) Text("输入专有名词或人名（≥2字汉字）", fontSize = 13.sp, color = palette.textSecondary)
                        inner()
                    },
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.accent)
                        .clickable {
                            val w = draft.trim()
                            if (w.length >= 2) {
                                scope.launch { container.database.memoryDao().insertHotword(HotwordEntity(word = w)) }
                                draft = ""
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("加入", style = MaterialTheme.typography.labelMedium, color = palette.canvas)
                }
            }
        }
        Text(
            text = if (hotwords.isEmpty()) "尚未添加自定义词条（内置常用词护盾防误改已生效）"
            else hotwords.joinToString(" · ") { it.word },
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )
    }
}

@Composable
private fun HiddenDeveloperLabSheet(container: AppContainer) {
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<M0BenchRunner.GateResult>>(emptyList()) }
    var baiduKey by remember { mutableStateOf("") }
    var baiduSecret by remember { mutableStateOf("") }
    var savedMsg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("🧪 隐藏开发者实验室（GT8 五项门禁）", style = MaterialTheme.typography.titleMedium, color = palette.accent)
        Button(
            enabled = !running,
            onClick = {
                running = true
                scope.launch {
                    results = container.m0BenchRunner.runAllGates()
                    running = false
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (running) "正在跑 GT8 五项门禁..." else "一键运行 M0 全部 5 项门禁")
        }

        results.forEach { r ->
            LiquidGlassCard(cornerRadius = 16.dp) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "[${r.id}] ${r.title} · ${if (r.passed) "通过 ✓" else "未通过 ✗"}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (r.passed) palette.green else palette.rose,
                    )
                    Text(r.detail, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                }
            }
        }

        HorizontalDivider(color = palette.rimSoft)
        Text("极客可选云端外挂（默认关闭 · Keystore 加密）", style = MaterialTheme.typography.labelMedium, color = palette.textSecondary)
        OutlinedTextField(
            value = baiduKey,
            onValueChange = { baiduKey = it },
            label = { Text("百度 API Key (${container.secretStore.maskedPreview(SecretStore.KEY_BAIDU_API_KEY)})") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = baiduSecret,
            onValueChange = { baiduSecret = it },
            label = { Text("百度 Secret Key") },
            visualTransformation = PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Button(
            onClick = {
                if (baiduKey.isNotBlank()) container.secretStore.putSecret(SecretStore.KEY_BAIDU_API_KEY, baiduKey)
                if (baiduSecret.isNotBlank()) container.secretStore.putSecret(SecretStore.KEY_BAIDU_SECRET_KEY, baiduSecret)
                baiduKey = ""
                baiduSecret = ""
                savedMsg = "已加密存入 Android Keystore"
            },
        ) {
            Text("加密保存可选云端 Key")
        }
        if (savedMsg.isNotEmpty()) {
            Text(savedMsg, style = MaterialTheme.typography.bodySmall, color = palette.green)
        }
    }
}
