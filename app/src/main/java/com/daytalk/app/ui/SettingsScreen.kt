package com.daytalk.app.ui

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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daytalk.app.AppContainer
import com.daytalk.app.BuildConfig
import com.daytalk.app.asr.ExternalAudioImporter
import com.daytalk.app.asr.HomophoneCorrector
import com.daytalk.app.asr.LocalAsrService
import com.daytalk.app.audio.CaptureRunState
import com.daytalk.app.audio.CaptureService
import com.daytalk.app.core.AsrDailyProfile
import com.daytalk.app.core.AsrLanguageMode
import com.daytalk.app.core.AudioInputMode
import com.daytalk.app.core.AudioRetentionWorker
import com.daytalk.app.core.CloudAsrProvider
import com.daytalk.app.core.DayTalkSettings
import com.daytalk.app.core.KeepAliveHealthStatus
import com.daytalk.app.core.KeepAliveHelper
import com.daytalk.app.core.LocalBackupManager
import com.daytalk.app.core.PlaybackPolicy
import com.daytalk.app.core.SecretStore
import com.daytalk.app.core.SogasoThemeStyle
import com.daytalk.app.core.StorageBreakdown
import com.daytalk.app.data.HotwordEntity
import com.daytalk.app.diagnostics.M0BenchRunner
import com.daytalk.app.ui.components.LiquidGlassCard
import com.daytalk.app.ui.components.SogasoTriModePill
import com.daytalk.app.ui.theme.LocalSogasoPalette
import kotlinx.coroutines.launch
import java.time.LocalDate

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
    val asrSnap by container.asrQueue.snapshot.collectAsState()
    val digestState by container.localDigest.state.collectAsState()

    var versionTapCount by remember { mutableIntStateOf(0) }
    var labUnlocked by remember { mutableStateOf(false) }
    var showLabSheet by remember { mutableStateOf(false) }
    var showHotwordSheet by remember { mutableStateOf(false) }
    var showKeepAliveSheet by remember { mutableStateOf(false) }
    var showDualCloudSheet by remember { mutableStateOf(false) }
    var showDigestRulesSheet by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableIntStateOf(0) }
    var storage by remember { mutableStateOf<StorageBreakdown?>(null) }

    val backupExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    LocalBackupManager.exportBackupToUri(context, container.database, container.preferences, uri)
                }.onSuccess { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(context, "备份失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val backupRestoreLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    LocalBackupManager.restoreBackupFromUri(context, container.database, container.preferences, uri)
                }.onSuccess { msg ->
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(context, "恢复失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val audioImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                runCatching {
                    ExternalAudioImporter.importFromUri(context, container.database, uri, settings.dayBoundaryHour)
                }.onSuccess { res ->
                    container.asrQueue.kick(forceImmediate = true)
                    Toast.makeText(context, "已导入「${res.fileName}」并开始转写", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(context, "导入失败：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(resumeTick) {
        storage = AudioRetentionWorker.inspectStorage(context)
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
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 176.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column {
                Text("够用 · 稳定 · 隐私自主", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Text("设置与档案", style = MaterialTheme.typography.titleLarge, color = palette.textPrimary)
            }
        }

        // 双模状态与模型中心横幅
        item {
            LiquidGlassCard(
                cornerRadius = 18.dp,
                obsidianContrast = true,
                onClick = onOpenPrivacySheet,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = if (settings.cloudLlmEnabled || settings.cloudAsrEnabled) {
                                "双模架构：全本地保底 + 可选云端已启用"
                            } else {
                                "100% 全本地离线运行 · 0 静默上传"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.green,
                        )
                        val stText = storage?.let {
                            "总占用 ${AudioRetentionWorker.formatBytes(it.totalDayTalkBytes)}（音频 ${AudioRetentionWorker.formatBytes(it.audioBytes)}）· 仅 2 项权限"
                        } ?: "点击管理本地语音/声纹/大模型权重"
                        Text(stText, style = MaterialTheme.typography.bodySmall, color = palette.obsidianMuted)
                    }
                    Text("›", style = MaterialTheme.typography.titleLarge, color = palette.obsidianMuted)
                }
            }
        }

        // 组 1：采集与音源
        item {
            SectionTitle("采集与音源")
            LiquidGlassCard(cornerRadius = 18.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SettingRow(
                        title = "24h 后台常驻保护",
                        subtitle = if (keepAliveHealth.ignoringBatteryOptimizations) "电池已放行 · 独立进程隔离" else "建议完成电池白名单与自启放行",
                        badgeText = if (keepAliveHealth.fullyProtected) "已保护" else "去体检",
                        badgeGreen = keepAliveHealth.fullyProtected,
                        onClick = { showKeepAliveSheet = true },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "麦克风音源策略",
                        subtitle = "当前：${captureSnap.activeSourceLabel} · 断开自动回切机身麦",
                        badgeText = if (settings.audioInputMode == AudioInputMode.AUTO_EXTERNAL) "蓝牙/外接优先" else "仅机身麦",
                        badgeGreen = settings.audioInputMode == AudioInputMode.AUTO_EXTERNAL,
                        onClick = {
                            val next = if (settings.audioInputMode == AudioInputMode.AUTO_EXTERNAL) {
                                AudioInputMode.BUILTIN_ONLY
                            } else {
                                AudioInputMode.AUTO_EXTERNAL
                            }
                            scope.launch { container.preferences.setAudioInputMode(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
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
                    SettingToggleRow(
                        title = "前台实时流式字幕",
                        subtitle = "默认关闭以保持 :capture 极低内存；开启后仅首页可见时加载",
                        checked = settings.streamingCaptionEnabled,
                        onCheckedChange = { scope.launch { container.preferences.setStreamingCaptionEnabled(it) } },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "逻辑日分界点",
                        subtitle = "深夜聊天不割裂到第二天（默认凌晨 04:00）",
                        badgeText = "%02d:00".format(settings.dayBoundaryHour),
                        onClick = {
                            val choices = listOf(0, 2, 4, 5, 6)
                            val next = choices[(choices.indexOf(settings.dayBoundaryHour) + 1) % choices.size]
                            scope.launch { container.preferences.setDayBoundaryHour(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "导入外部录音文件",
                        subtitle = "支持 m4a / mp3 / wav / ogg，也可从其他 App 分享到 DayTalk",
                        badgeText = "选择文件",
                        onClick = { audioImportLauncher.launch(arrayOf("audio/*")) },
                    )
                }
            }
        }

        // 组 2：转写、硬件加速、降噪、声纹与词典
        item {
            SectionTitle("转写引擎、NPU 加速、降噪与说话人")
            LiquidGlassCard(cornerRadius = 18.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // 推理硬件加速（默认 NPU，支持 NPU / CPU 一键切换）
                    val socLabel = remember {
                        val soc = LocalAsrService.normalizedSocModel()
                        "$soc · ${LocalAsrService.htpArchForSoc(soc)}"
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 15.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("离线转写硬件加速", style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                                Text(
                                    text = buildString {
                                        append(socLabel)
                                        append(" · ")
                                        append(if (asrSnap.npuReady) "QNN NPU 就绪" else "将自动回退 CPU")
                                        if (asrSnap.activeEngineName.isNotBlank()) {
                                            append(" · 当前：${asrSnap.activeEngineName}")
                                        }
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.textSecondary,
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(if (settings.preferQnnNpu && asrSnap.npuReady) palette.greenSoft else palette.accentSoft)
                                    .padding(horizontal = 9.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = if (settings.preferQnnNpu) "NPU 优先" else "纯 CPU",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (settings.preferQnnNpu && asrSnap.npuReady) palette.green else palette.accent,
                                )
                            }
                        }
                        SogasoTriModePill(
                            options = listOf("高通 NPU 优先 (默认)", "纯 CPU 模式"),
                            selectedIndex = if (settings.preferQnnNpu) 0 else 1,
                            onSelect = { idx ->
                                scope.launch { container.preferences.setPreferQnnNpu(idx == 0) }
                            },
                        )
                    }
                    HorizontalDivider(color = palette.rimSoft)
                    // 两级精度 / 功耗日常转写档位
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 15.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("日常转写档位（两级精度/功耗）", style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                            Text(
                                text = "${settings.asrDailyProfile.shortHint}；单句可随时在时间轴点「本地精校」",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.textSecondary,
                            )
                        }
                        SogasoTriModePill(
                            options = listOf("省电 NPU", "粤语方言", "语义高精度"),
                            selectedIndex = when (settings.asrDailyProfile) {
                                AsrDailyProfile.ECO_NPU -> 0
                                AsrDailyProfile.DIALECT_FUNASR -> 1
                                AsrDailyProfile.QUALITY_QWEN3 -> 2
                            },
                            onSelect = { idx ->
                                val next = when (idx) {
                                    0 -> AsrDailyProfile.ECO_NPU
                                    1 -> AsrDailyProfile.DIALECT_FUNASR
                                    else -> AsrDailyProfile.QUALITY_QWEN3
                                }
                                scope.launch { container.preferences.setAsrDailyProfile(next) }
                            },
                        )
                    }
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "识别语种（普通话 / 粤语 / 英文）",
                        subtitle = "默认「自动」同时兼容普通话、粤语与中英混读",
                        badgeText = settings.asrLanguage.label,
                        badgeGreen = settings.asrLanguage == AsrLanguageMode.AUTO,
                        onClick = {
                            val all = AsrLanguageMode.entries
                            val next = all[(all.indexOf(settings.asrLanguage) + 1) % all.size]
                            scope.launch { container.preferences.setAsrLanguage(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingToggleRow(
                        title = "GTCRN 远场语音降噪",
                        subtitle = if (asrSnap.denoiserReady) "535 KB 降噪器已就绪 · 自动过滤街边/咖啡馆/空调底噪" else "请先在模型中心下载 0.5 MB GTCRN 降噪模型",
                        checked = settings.gtcrnDenoiseEnabled,
                        onCheckedChange = { scope.launch { container.preferences.setGtcrnDenoiseEnabled(it) } },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingToggleRow(
                        title = "Pyannote 3.0 多人说话人分离",
                        subtitle = if (asrSnap.diarizationReady) "模型已就绪 · 单人快速跳过，多人自动切分「我 / 对话人 A/B」" else "需同时安装 Pyannote 3.0 (1.5 MB) 与 CAM++ (28 MB)",
                        checked = settings.diarizationEnabled,
                        onCheckedChange = { scope.launch { container.preferences.setDiarizationEnabled(it) } },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingToggleRow(
                        title = "息屏省电批转",
                        subtitle = "息屏未充电时每 10 分钟集中转写，亮屏/充电/会议立即转",
                        checked = settings.asrPowerSaveBatch,
                        onCheckedChange = { scope.launch { container.preferences.setAsrPowerSaveBatch(it) } },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingToggleRow(
                        title = "本机 CAM++ 声纹认人",
                        subtitle = if (asrSnap.voiceprintReady) "模型已就绪 · 在「复盘 → 人物声纹」录入自己与熟人" else "请先在模型中心下载 28 MB CAM++ 模型",
                        checked = settings.voiceprintEnabled,
                        onCheckedChange = { scope.launch { container.preferences.setVoiceprintEnabled(it) } },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "个人术语 & 错听纠错词典",
                        subtitle = "${hotwords.size} 条 · 支持中英热词与「杰米尼=>Gemini」别名纠错",
                        badgeText = "管理 ›",
                        onClick = { showHotwordSheet = true },
                    )
                }
            }
        }

        // 组 3：双模 AI（本地 + 可选云端）与整理规则
        item {
            SectionTitle("双模 AI 与整理规则")
            LiquidGlassCard(cornerRadius = 18.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SettingRow(
                        title = "本地离线模型中心",
                        subtitle = "下载 / SAF 导入 / 删除 ASR、声纹与 Qwen3 GGUF",
                        badgeText = settings.localModelTier.label,
                        badgeGreen = true,
                        onClick = onOpenPrivacySheet,
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "可选云端大模型 & 云端转写",
                        subtitle = "默认关闭 · 自填 Key（DeepSeek / 硅基流动 / OpenAI / 百度）",
                        badgeText = if (settings.cloudLlmEnabled || settings.cloudAsrEnabled) "已开启" else "默认关闭",
                        badgeGreen = settings.cloudLlmEnabled || settings.cloudAsrEnabled,
                        onClick = { showDualCloudSheet = true },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "定时后台自动整理",
                        subtitle = "有新原话才执行，无新对话零消耗",
                        badgeText = if (settings.autoDigestIntervalHours == 0) "仅手动" else "每 ${settings.autoDigestIntervalHours} 小时",
                        onClick = {
                            val opts = listOf(0, 2, 4, 8, 24)
                            val next = opts[(opts.indexOf(settings.autoDigestIntervalHours) + 1) % opts.size]
                            scope.launch { container.preferences.setAutoDigestIntervalHours(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "我的整理口径（自定义规则）",
                        subtitle = if (settings.customDigestRules.isBlank()) "可写个人口径，例如「别人的待办不记」「重点提炼嵌入式讨论」" else settings.customDigestRules.take(28),
                        badgeText = "编辑 ›",
                        onClick = { showDigestRulesSheet = true },
                    )
                }
            }
        }

        // 组 4：存储清理、本地备份与排障
        item {
            SectionTitle("存储、隐私与备份")
            LiquidGlassCard(cornerRadius = 18.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SettingRow(
                        title = "原声自动清理周期",
                        subtitle = "过期仅删原音频（保留文字与标星/书签原声），防止长期挂机爆盘",
                        badgeText = "${settings.audioRetentionDays} 天",
                        onClick = {
                            val opts = listOf(3, 7, 14, 30, 90)
                            val next = opts[(opts.indexOf(settings.audioRetentionDays) + 1) % opts.size]
                            scope.launch { container.preferences.setAudioRetentionDays(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "立即清理过期原声",
                        subtitle = storage?.let {
                            "当前音频 ${AudioRetentionWorker.formatBytes(it.audioBytes)} · 手机剩余 ${AudioRetentionWorker.formatBytes(it.freeBytes)}"
                        } ?: "计算存储占用中…",
                        badgeText = "清理",
                        onClick = {
                            scope.launch {
                                val rep = AudioRetentionWorker.runCleanup(container.database, settings.audioRetentionDays)
                                storage = AudioRetentionWorker.inspectStorage(context)
                                Toast.makeText(
                                    context,
                                    "已清理 ${rep.deletedFiles} 个过期音频（释放 ${AudioRetentionWorker.formatBytes(rep.freedBytes)}，保护 ${rep.protectedByBookmarkOrStar} 个标星/书签段）",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "本地 ZIP 备份（不含密钥）",
                        subtitle = "打包全部原话、复盘、人物声纹、词典与设置到手机文件夹",
                        badgeText = "导出备份",
                        onClick = { backupExportLauncher.launch("daytalk-backup-${LocalDate.now()}.zip") },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "从本地 ZIP 备份恢复",
                        subtitle = "换机或重装后一键恢复历史档案",
                        badgeText = "选择备份",
                        onClick = { backupRestoreLauncher.launch(arrayOf("application/zip", "*/*")) },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "导出脱敏排障诊断日志",
                        subtitle = "含机型、CPU 采样、磁盘与最近错误码，绝不含原话与密钥",
                        badgeText = "分享日志",
                        onClick = {
                            scope.launch {
                                LocalBackupManager.buildAndShareSanitizedDiagnostics(
                                    context = context,
                                    settings = settings,
                                    cpuTelemetry = container.cpuTelemetry,
                                    lastAsrError = asrSnap.lastError,
                                    lastDigestError = digestState.lastError,
                                )
                            }
                        },
                    )
                }
            }
        }

        // 组 5：外观与关于
        item {
            SectionTitle("外观与关于")
            LiquidGlassCard(cornerRadius = 22.dp) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    SettingRow(
                        title = "光学界面主题",
                        subtitle = "钛灰光学（默认） / 曜石青光 / 纯净浅白",
                        badgeText = settings.themeStyle.label,
                        onClick = {
                            val all = SogasoThemeStyle.entries
                            val next = all[(all.indexOf(settings.themeStyle) + 1) % all.size]
                            scope.launch { container.preferences.setThemeStyle(next) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "首页 24H 声学透镜微距底图",
                        subtitle = "深色主题下展示定制 3D 钛灰声学表圈景深背景，关闭后切为纯净光影场",
                        badgeText = if (settings.heroBackdropEnabled) "已开启" else "已关闭",
                        onClick = {
                            scope.launch { container.preferences.setHeroBackdropEnabled(!settings.heroBackdropEnabled) }
                        },
                    )
                    HorizontalDivider(color = palette.rimSoft)
                    SettingRow(
                        title = "关于 DayTalk",
                        subtitle = if (labUnlocked) "开发者实验室已解锁（点此打开）" else "点击版本号 5 次解锁开发者实验室",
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

    if (showDualCloudSheet) {
        ModalBottomSheet(
            onDismissRequest = { showDualCloudSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            DualCloudConfigSheet(container = container, settings = settings)
        }
    }

    if (showDigestRulesSheet) {
        ModalBottomSheet(
            onDismissRequest = { showDigestRulesSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = palette.sheetBg,
        ) {
            CustomDigestRulesSheet(
                initialRules = settings.customDigestRules,
                onSave = { rules ->
                    scope.launch { container.preferences.setCustomDigestRules(rules) }
                    Toast.makeText(context, "已保存自定义整理口径", Toast.LENGTH_SHORT).show()
                    showDigestRulesSheet = false
                },
            )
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
private fun SectionTitle(text: String) {
    val palette = LocalSogasoPalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = palette.textTertiary,
        modifier = Modifier.padding(start = 4.dp, bottom = 6.dp),
    )
}

@Composable
private fun SettingRow(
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
            .padding(horizontal = 15.dp, vertical = 13.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(9.dp))
                .background(if (badgeGreen) palette.greenSoft else palette.accentSoft)
                .padding(horizontal = 9.dp, vertical = 4.dp),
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
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = LocalSogasoPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 15.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun DualCloudConfigSheet(
    container: AppContainer,
    settings: DayTalkSettings,
) {
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current

    var llmEnabled by remember(settings.cloudLlmEnabled) { mutableStateOf(settings.cloudLlmEnabled) }
    var llmBaseUrl by remember(settings.cloudLlmBaseUrl) { mutableStateOf(settings.cloudLlmBaseUrl) }
    var llmModel by remember(settings.cloudLlmModel) { mutableStateOf(settings.cloudLlmModel) }
    var llmKeyDraft by remember { mutableStateOf("") }
    var llmTestStatus by remember { mutableStateOf("") }

    var asrEnabled by remember(settings.cloudAsrEnabled) { mutableStateOf(settings.cloudAsrEnabled) }
    var asrProvider by remember(settings.cloudAsrProvider) { mutableStateOf(settings.cloudAsrProvider) }
    var asrBaseUrl by remember(settings.cloudAsrBaseUrl) { mutableStateOf(settings.cloudAsrBaseUrl) }
    var asrModel by remember(settings.cloudAsrModel) { mutableStateOf(settings.cloudAsrModel) }
    var asrKeyDraft by remember { mutableStateOf("") }
    var baiduKeyDraft by remember { mutableStateOf("") }
    var baiduSecretDraft by remember { mutableStateOf("") }
    var savedMsg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("双模可选云端配置（默认全关 · 本地保底）", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
        Text(
            "所有密钥仅加密存储在 Android Keystore；断网或未开开关时自动走 100% 离线本机模型。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )

        // 1) 可选云端 LLM
        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("可选云端大模型（复盘 & 证据查证）", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text("开启后优先走云端，断网自动回退本机 Qwen3", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    }
                    Switch(checked = llmEnabled, onCheckedChange = { llmEnabled = it })
                }

                // 快捷预设
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PresetPill("DeepSeek") {
                        llmBaseUrl = "https://api.deepseek.com/v1"
                        llmModel = "deepseek-chat"
                    }
                    PresetPill("硅基流动 Qwen3") {
                        llmBaseUrl = "https://api.siliconflow.cn/v1"
                        llmModel = "Qwen/Qwen3-32B"
                    }
                    PresetPill("Gemini 兼容") {
                        llmBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"
                        llmModel = "gemini-2.5-flash"
                    }
                    PresetPill("局域网 Ollama") {
                        llmBaseUrl = "http://192.168.1.10:11434/v1"
                        llmModel = "qwen3:8b"
                    }
                }

                OutlinedTextField(
                    value = llmBaseUrl,
                    onValueChange = { llmBaseUrl = it },
                    label = { Text("Base URL (OpenAI 兼容)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = llmModel,
                    onValueChange = { llmModel = it },
                    label = { Text("模型名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = llmKeyDraft,
                    onValueChange = { llmKeyDraft = it },
                    label = { Text("API Key（当前：${container.secretStore.maskedPreview(SecretStore.KEY_CLOUD_LLM_API_KEY)}）") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = {
                            if (llmKeyDraft.isNotBlank()) {
                                container.secretStore.putSecret(SecretStore.KEY_CLOUD_LLM_API_KEY, llmKeyDraft)
                                llmKeyDraft = ""
                            }
                            scope.launch {
                                container.preferences.setCloudLlmConfig(llmEnabled, llmBaseUrl, llmModel)
                                savedMsg = "云端大模型配置已加密保存"
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("保存大模型配置")
                    }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.accentSoft)
                            .clickable {
                                val keyToTest = llmKeyDraft.trim().ifBlank { container.secretStore.getEffectiveCloudLlmApiKey() }
                                llmTestStatus = "正在测试连接…"
                                scope.launch {
                                    llmTestStatus = runCatching {
                                        container.openAiLlmClient.testConnection(llmBaseUrl, keyToTest, llmModel)
                                    }.getOrElse { e -> "失败：${e.message}" }
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                    ) {
                        Text("测试连接", style = MaterialTheme.typography.labelMedium, color = palette.accent)
                    }
                }
                if (llmTestStatus.isNotBlank()) {
                    Text(
                        text = llmTestStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (llmTestStatus.startsWith("连通成功")) palette.green else palette.rose,
                    )
                }
            }
        }

        // 2) 可选云端 ASR（支持全量切云端或仅单段点「云端精校」）
        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("可选云端语音转写（粤语/术语增强）", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
                        Text("关闭时仅用于单段点击「云端精校」；开启后自动优先云端转写", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                    }
                    Switch(checked = asrEnabled, onCheckedChange = { asrEnabled = it })
                }

                SogasoTriModePill(
                    options = listOf("Whisper / 硅基兼容", "百度极速版"),
                    selectedIndex = if (asrProvider == CloudAsrProvider.OPENAI_COMPAT) 0 else 1,
                    onSelect = { asrProvider = if (it == 0) CloudAsrProvider.OPENAI_COMPAT else CloudAsrProvider.BAIDU_PRO },
                )

                if (asrProvider == CloudAsrProvider.OPENAI_COMPAT) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        PresetPill("硅基流动 SenseVoice") {
                            asrBaseUrl = "https://api.siliconflow.cn/v1/audio/transcriptions"
                            asrModel = "FunAudioLLM/SenseVoiceSmall"
                        }
                        PresetPill("OpenAI Whisper") {
                            asrBaseUrl = "https://api.openai.com/v1/audio/transcriptions"
                            asrModel = "whisper-1"
                        }
                        PresetPill("Groq Whisper v3") {
                            asrBaseUrl = "https://api.groq.com/openai/v1/audio/transcriptions"
                            asrModel = "whisper-large-v3-turbo"
                        }
                    }
                    OutlinedTextField(
                        value = asrBaseUrl,
                        onValueChange = { asrBaseUrl = it },
                        label = { Text("转写接口地址") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = asrModel,
                        onValueChange = { asrModel = it },
                        label = { Text("转写模型名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = asrKeyDraft,
                        onValueChange = { asrKeyDraft = it },
                        label = { Text("API Key（当前：${container.secretStore.maskedPreview(SecretStore.KEY_CLOUD_ASR_API_KEY)}）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = baiduKeyDraft,
                        onValueChange = { baiduKeyDraft = it },
                        label = { Text("百度 API Key（当前：${container.secretStore.maskedPreview(SecretStore.KEY_BAIDU_API_KEY)}）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = baiduSecretDraft,
                        onValueChange = { baiduSecretDraft = it },
                        label = { Text("百度 Secret Key（当前：${container.secretStore.maskedPreview(SecretStore.KEY_BAIDU_SECRET_KEY)}）") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Button(
                    onClick = {
                        if (asrKeyDraft.isNotBlank()) {
                            container.secretStore.putSecret(SecretStore.KEY_CLOUD_ASR_API_KEY, asrKeyDraft)
                            asrKeyDraft = ""
                        }
                        if (baiduKeyDraft.isNotBlank()) {
                            container.secretStore.putSecret(SecretStore.KEY_BAIDU_API_KEY, baiduKeyDraft)
                            baiduKeyDraft = ""
                        }
                        if (baiduSecretDraft.isNotBlank()) {
                            container.secretStore.putSecret(SecretStore.KEY_BAIDU_SECRET_KEY, baiduSecretDraft)
                            baiduSecretDraft = ""
                        }
                        scope.launch {
                            container.preferences.setCloudAsrConfig(asrEnabled, asrProvider, asrBaseUrl, asrModel)
                            savedMsg = "云端转写配置已加密保存"
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("保存云端转写配置")
                }
            }
        }

        if (savedMsg.isNotBlank()) {
            Text(savedMsg, style = MaterialTheme.typography.bodySmall, color = palette.green)
        }
        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun PresetPill(label: String, onClick: () -> Unit) {
    val palette = LocalSogasoPalette.current
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(palette.glassElevated)
            .border(1.dp, palette.rimSoft, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
    ) {
        Text(label, fontSize = 11.sp, color = palette.textPrimary)
    }
}

@Composable
private fun CustomDigestRulesSheet(
    initialRules: String,
    onSave: (String) -> Unit,
) {
    val palette = LocalSogasoPalette.current
    var draft by remember(initialRules) { mutableStateOf(initialRules) }
    val examples = listOf(
        "别人的事不要记成我的待办",
        "讨论 Gemini、AI 与嵌入式固件的决策请重点总结",
        "闲聊与影视外放不提炼条目",
    )

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("我的整理口径（最多 500 字）", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
        Text(
            "一行一条补充你的个人规则，本地 Qwen3 与可选云端整理都会遵循。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )
        LiquidGlassCard(cornerRadius = 14.dp, highlightedBorder = true) {
            BasicTextField(
                value = draft,
                onValueChange = { if (it.length <= 500) draft = it },
                textStyle = TextStyle(color = palette.textPrimary, fontSize = 14.sp, lineHeight = 20.sp),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier.fillMaxWidth().height(120.dp).padding(12.dp),
                decorationBox = { inner ->
                    if (draft.isEmpty()) Text("点击下方示例一键添加，或手写你的规则…", fontSize = 13.sp, color = palette.textTertiary)
                    inner()
                },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            examples.forEach { ex ->
                PresetPill("+ $ex") {
                    draft = if (draft.isBlank()) ex else "$draft\n$ex".take(500)
                }
            }
        }
        Button(onClick = { onSave(draft) }, modifier = Modifier.fillMaxWidth()) {
            Text("保存口径（${draft.length}/500）")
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
        Text("24h 后台常驻体检", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
        Text(
            text = "已识别本机系统：${health.oem.displayName}。完成以下放行后，锁屏待机与日常切后台可持续伴随记录。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )

        LiquidGlassCard(cornerRadius = 16.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HealthCheckRow("独立采集进程 (:capture)", if (health.captureProcessAlive) "后台运行中" else "待机", health.captureProcessAlive, "运行中", "待机")
                HorizontalDivider(color = palette.rimSoft)
                HealthCheckRow("系统电池优化白名单", if (health.ignoringBatteryOptimizations) "已放行，息屏不断录" else "未放行，息屏可能被挂起", health.ignoringBatteryOptimizations, "已放行", "待放行")
                HorizontalDivider(color = palette.rimSoft)
                HealthCheckRow("前台通知常驻权限", if (health.notificationsEnabled) "已允许状态栏保活与提醒" else "未开启", health.notificationsEnabled, "已开启", "未开启")
            }
        }

        LiquidGlassCard(cornerRadius = 16.dp) {
            SettingToggleRow(
                title = "防误划后台保护（隐藏多任务卡片）",
                subtitle = "一键清理最近任务时不会误杀录音；点通知栏或图标随时回到 App",
                checked = excludeFromRecents,
                onCheckedChange = onToggleExcludeFromRecents,
            )
        }

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (health.ignoringBatteryOptimizations) palette.greenSoft else palette.accent)
                    .clickable(onClick = onRequestBatteryWhitelist)
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = if (health.ignoringBatteryOptimizations) "✓ 电池已放行" else "1. 放行电池优化",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (health.ignoringBatteryOptimizations) palette.green else Color.White,
                )
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(palette.accentSoft)
                    .clickable(onClick = onOpenOemSettings)
                    .padding(vertical = 11.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("2. 本机后台权限", style = MaterialTheme.typography.labelMedium, color = palette.accent)
            }
        }

        LiquidGlassCard(cornerRadius = 14.dp) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("本机推荐设置路径", style = MaterialTheme.typography.labelMedium, color = palette.textPrimary)
                Text("• ${health.oem.batteryPathHint}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Text("• ${health.oem.lockCardHint}", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
                Text("• 下拉控制中心可添加「DayTalk 伴随」快捷磁贴随时开关。", style = MaterialTheme.typography.bodySmall, color = palette.textSecondary)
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
                .clip(RoundedCornerShape(8.dp))
                .background(if (ok) palette.greenSoft else palette.accentSoft)
                .padding(horizontal = 9.dp, vertical = 4.dp),
        ) {
            Text(if (ok) okLabel else pendingLabel, style = MaterialTheme.typography.labelMedium, color = if (ok) palette.green else palette.accent)
        }
    }
}

@Composable
private fun HotwordSheetContent(
    container: AppContainer,
    hotwords: List<HotwordEntity>,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    var draft by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("个人术语 & 错听纠错词典", style = MaterialTheme.typography.titleMedium, color = palette.textPrimary)
        Text(
            "支持三种格式：纯中文热词（如 李明）、英文/嵌入式术语（如 Gemini、ESP32-S3）、错听别名规则（如 杰米尼=>Gemini、爱吐西=>I2C）。",
            style = MaterialTheme.typography.bodySmall,
            color = palette.textSecondary,
        )

        LiquidGlassCard(cornerRadius = 14.dp) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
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
                        if (draft.isEmpty()) Text("输入术语或 杰米尼=>Gemini", fontSize = 13.sp, color = palette.textSecondary)
                        inner()
                    },
                )
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(palette.accent)
                        .clickable {
                            val w = draft.trim()
                            if (w.length >= 2) {
                                scope.launch {
                                    container.database.memoryDao().insertHotword(
                                        HotwordEntity(
                                            word = w,
                                            source = if (w.contains("=>") || w.contains("->")) "ALIAS" else "MANUAL",
                                        ),
                                    )
                                }
                                draft = ""
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Text("加入", style = MaterialTheme.typography.labelMedium, color = Color.White)
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(11.dp))
                .background(palette.accentSoft)
                .clickable {
                    scope.launch {
                        for (term in HomophoneCorrector.AI_AND_EMBEDDED_PRESET) {
                            container.database.memoryDao().insertHotword(
                                HotwordEntity(
                                    word = term,
                                    source = if (term.contains("=>")) "ALIAS" else "PRESET",
                                ),
                            )
                        }
                        Toast.makeText(
                            context,
                            "已导入 ${HomophoneCorrector.AI_AND_EMBEDDED_PRESET.size} 条 AI & 嵌入式常用词包",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                .padding(vertical = 9.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("+ 一键导入 AI（Gemini/MCP）与嵌入式（ESP32/I2C/FreeRTOS）词包", style = MaterialTheme.typography.labelMedium, color = palette.accent)
        }

        if (hotwords.isEmpty()) {
            Text(
                "尚未添加词条（内置 120+ 常用词护盾防误改已生效）",
                style = MaterialTheme.typography.bodySmall,
                color = palette.textSecondary,
            )
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                hotwords.forEach { hw ->
                    LiquidGlassCard(cornerRadius = 11.dp) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 9.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(hw.word, style = MaterialTheme.typography.bodyMedium, color = palette.textPrimary)
                                Text(
                                    text = "${if (hw.word.contains("=>")) "错听映射" else "术语热词"} · 命中 ${hw.hitCount} 次",
                                    fontSize = 10.5.sp,
                                    color = palette.textTertiary,
                                )
                            }
                            Text(
                                text = "删除",
                                style = MaterialTheme.typography.labelMedium,
                                color = palette.rose,
                                modifier = Modifier
                                    .clickable {
                                        scope.launch { container.database.memoryDao().deleteHotword(hw.id) }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HiddenDeveloperLabSheet(container: AppContainer) {
    val scope = rememberCoroutineScope()
    val palette = LocalSogasoPalette.current
    var running by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<M0BenchRunner.GateResult>>(emptyList()) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("开发者实验室（GT8 五项门禁）", style = MaterialTheme.typography.titleMedium, color = palette.accent)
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
            Text(if (running) "正在跑五项门禁..." else "一键运行 M0 全部 5 项门禁")
        }

        results.forEach { r ->
            LiquidGlassCard(cornerRadius = 14.dp) {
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
    }
}
