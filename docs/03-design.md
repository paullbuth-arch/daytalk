# 03 设计：DayTalk — 24 小时人生档案馆（Lifelog）+ AI 复盘（v2）

日期：2026-12-11（基于 v1 深度评审与 24h Lifelog 定位重构）。状态：待确认。输入：[01 调研](01-research.md)、[02 需求](02-requirements.md)、[07 差异化战略](07-differentiation-vs-taosheng.md)。

## 选定方案

原生 Kotlin 单模块应用（仅 `arm64-v8a`）。核心架构拆分为**四条解耦链路**：

1. **24h 双档采集链路（常驻低功耗）**：`microphone` 前台服务支持两档自适应切换——**高保真防漏档（白天默认）**持续编码 30s Opus/Ogg 音频块；**省电监听档（夜间/低活跃/手动可切）**前端挂轻量 `Silero VAD` + 2 秒 PCM 环形预缓冲，有人声才唤醒编码写盘（按 `★ 标记` 立刻落盘当前缓冲）。配合 `AudioPlaybackCallback` 本机扬声器外放过滤与六类即时封口，保证每块内部时间轴严格线性。
2. **Stage 1 增量音频流水线（微批断点续跑）**：解码并强制重采样至 16 kHz Float32 → `silero_vad`（保护书签块与边界缓冲，挂起尾部未闭合人声）→ `SenseVoice`（默认锁定 `zh`，M0 评估 QNN NPU）→ 改良可靠性评分 → 说话人分离与本人声纹匹配 → 写入 Room `@Fts4` 全文检索索引。
3. **Stage 2 人生事件封口、复盘与百度精校链路**：事件按自定义“每日分界点（默认凌晨 `04:00`）”归属逻辑日 `logicalDate`，自动区分 `工作 / 会议 / 生活 / 灵感自述`；仅对已封口（`SEALED`）事件携带书签调用 DeepSeek 复盘；云端精校默认对接**百度短语音极速版（`pro_api`, `dev_pid=80001`）**，精校后支持刷新复盘。
4. **证据级跨天检索链路（`MemoryRecallUseCase`）**：支持本地 FTS4 秒搜原话，以及按需“回忆查证”（FTS4 召回 Top 20 原话片段 + DeepSeek 严格出处总结，零向量库、零幻觉）。

| 放弃的备选 | 原因 |
| --- | --- |
| 录音时同步做 VAD 并丢弃静音 | 漏判会永久丢音频；延后到 Stage 1 且保护书签块，漏判可回听与云端重转 |
| 边录边转写 | 全天占 CPU，增加耗电与被杀风险；用户不需要实时字幕 |
| 单次 WorkManager 跑完一整天 | WorkManager 单次硬上限 10 分钟，3–5 小时音频必超时被杀；改为微批 Checkpoint 续跑 |
| 录音中与增量转写同步封口对话/生成日报 | 会截断正在进行的对话并反复重跑烧 token；改为 Stage 1 / Stage 2 状态机解耦 |
| 云端重转写死 OpenAI `/audio/transcriptions` | 与已有免费可用的百度 `pro_api` 协议不兼容；改为 `CloudAsrClient` 双适配器 |
| 采购百度「语音识别大模型」资源包 | 与现有 `AppID=<YOUR_APP_ID>` 的 `vop.baidu.com` 产品线不互通；先零成本复用现有极速版免费额度 |

## 架构

```text
[通知栏动作] 暂停/恢复 / 标记 / 停止
        │
        ▼
┌──────────────────────────────────────────────────────────┐
│ RecordingService（FOREGROUND_SERVICE_TYPE_MICROPHONE）    │
│ AudioRecord 16 kHz mono → MediaCodec Opus (+CSD)         │
│ → MediaMuxer Ogg（30s / 暂停 / 静音 / 停止 即时封口）      │
│ AudioRecordingCallback → 封口 + gaps；AudioDeviceCallback │
└───────────────────────────┬──────────────────────────────┘
                            │ chunks / gaps / bookmarks
                            ▼
┌──────────────────────────────────────────────────────────┐
│ Stage 1: AudioProcessWorker（微批 ≤15块/≤6分钟 + 续排）    │
│ 1 AudioDecoderResampler（强制 48k→16k Float32）           │
│ 2 VadSegmenter（TAIL_OPEN 挂起 + 书签/边界保护删空块）     │
│ 3 Transcriber（SenseVoice zh）→ 4 ReliabilityScorer       │
│ 5 SpeakerTagger（Diarization / 滑窗平滑 + 无时间戳回退）   │
└───────────────────────────┬──────────────────────────────┘
                            │ segments / turns
                            ▼
┌──────────────────────────────────────────────────────────┐
│ Stage 2: ReviewWorker（仅处理 SEALED 对话 + 晚间/手动日报） │
│ 6 ConversationGrouper（≥180s 无语音或会话结束才 SEALED）   │
│ 7 DeepSeek LlmClient（注入 bookmarks + 模糊来源校验）      │
│ + 本地计算沟通画像 + daily_usage 持久化熔断                 │
└───────────────────────────┬──────────────────────────────┘
                            │
        ┌───────────────────┴───────────────────┐
        ▼                                       ▼
┌─────────────────────────────┐  ┌──────────────────────────┐
│ CloudAsrClient（按需确认）   │  │ AudioSliceExtractor &    │
│ 默认: BaiduShortAsrClient    │  │ Media3 跨块无缝回放       │
│  OAuth缓存 + pro_api(80001)  │  │ (60s书签 / 跨块段 / 句跳) │
│  >55s自动切片 + 日次数熔断    │  │ Compose: 首页/时间线/    │
│ 可选: server_api / OpenAI    │  │          复盘/书签/设置  │
└─────────────────────────────┘  └──────────────────────────┘
```

## 模块

单 Gradle 模块，按包分层：

| 包 | 职责 |
| --- | --- |
| `capture` | `AudioCapture`（PCM 采集与设备路由监听）、`ChunkWriter`（Opus/Ogg 含 CSD 与 AAC-LC 兜底、即时封口） |
| `service` | `RecordingService`（`microphone` FGS、通知栏动作、`AudioRecordingCallback`、可选 `WakeLock`） |
| `audio` | `AudioDecoderResampler`（解码并统一重采样到 16 kHz mono Float32/PCM16）、`AudioSliceExtractor`（跨块精确切片与静音覆写重封装） |
| `process` | `AudioProcessWorker`、`ReviewWorker`、`VadSegmenter`、`Transcriber`、`ReliabilityScorer`、`SpeakerTagger`、`ConversationGrouper`、`ProfileStatsCalculator` |
| `cloudasr` | `CloudAsrClient` 接口、`BaiduOAuthManager`（30 天 token 加密缓存与刷新）、`BaiduShortAsrClient`（`pro_api`/`server_api` + >55s 切片）、`OpenAiAsrClient` |
| `llm` | `LlmClient`（DeepSeek / OpenAI 兼容）、Prompt 构造（含书签标注）、JSON 解析、模糊来源校验、长对话重叠切分 |
| `data` | Room 实体与 DAO、加密 DataStore（Keystore AES-GCM）、过期清理 Worker、物理删除协调器 |
| `player` | Media3 `ConcatenatingMediaSource` 跨块播放器（统一虚拟时间轴与句级 seek） |
| `ui` | Compose 页面与 ViewModel（首页 / 时间线 / 复盘四页签 / 书签 / 设置与权限引导） |

## 关键流程

### 1. 录音与时间轴线性保障

1. **前置检查**：首页点击“开始”前检查 `RECORD_AUDIO` 与 `POST_NOTIFICATIONS`（Android 13+），任一缺失则引导授权；检查可用存储 ≥ 500 MB。
2. **启动前台服务**：Activity 在前台调用 `startForegroundService`，`RecordingService` 在 5 秒内调用 `startForeground(id, notification, FOREGROUND_SERVICE_TYPE_MICROPHONE)`。是否常持 `PARTIAL_WAKE_LOCK` 由真机功耗对照实测决定（优先测试仅靠 `AudioRecord` HAL 保活的耗电）。
3. **双档自适应采集与编码封装**：
   - `AudioCapture` 读取 16 kHz 单声道 PCM16（20 ms/帧），支持运行时无缝切换两种模式（默认 `08:00–22:00` 高保真、`22:00–08:00` 自动切**省电监听档**，有人声/梦话才录；设置页保留可选的睡眠静默免打扰时段）：
     - **高保真防漏档 (`HIGH_FIDELITY`)**：所有 PCM 直接送入 `ChunkWriter` 持续编码为 30 秒块，处理阶段再跑 VAD，零漏录风险。
     - **省电监听档 (`LOW_POWER_VAD`)**：维护一个 2 秒（64 KB）PCM 环形预缓冲（Ring Buffer）并实时送入轻量 `Silero VAD`（~0.6 MB）；静默期零编码、零磁盘写；检测到人声立即把 2 秒预缓冲 + 后续语音送 `ChunkWriter` 开块编码，人声结束 2 秒后封口休眠；**静默期用户若点 `★ 标记`，直接将环形缓冲并继续录满后 30 秒落盘**，确保不丢突发灵感。
   - `ChunkWriter` 首选 `MediaCodec(audio/opus, 24 kbps)` + `MediaMuxer(MUXER_OUTPUT_OGG)`：启动后等待 `INFO_OUTPUT_FORMAT_CHANGED` 拿到含 `csd-0`（OpusHead）与 `csd-1`（OpusTags）的 `outputFormat` 再调用 `muxer.addTrack()` 与 `muxer.start()`，跳过 `BUFFER_FLAG_CODEC_CONFIG` 包不重复写入。若真机编码器拒绝 16 kHz，支持送入 48 kHz 编码或直接回退至 `AAC-LC（32 kbps, M4A）`（此时 AC-05 上限为 180 MB）。
   - `chunks` 表同时记录 `codec`（`OPUS` / `AAC`）、`sampleRate` 与 `captureMode`（`HIGH_FIDELITY` / `LOW_POWER_VAD`），便于解码端与 Stage 1 精确处理。
4. **六类即时封口事件**（保证每个 chunk 内 `wallTime = chunk.startAt + offsetMs` 严格线性，绝不在单块内夹带时间跳变）：
   - **满 30 秒**：发送 EOS drain `MediaCodec` → `muxer.stop()` → 写入 `chunks(closed=true, durationMs=实际样本数/16)` → 无缝开下一块。
   - **点击暂停**：立即停止读麦并封口当前块，插入 `gaps(reason=PAUSE)`；恢复时闭合 gap 并以当前墙上时间开新块（同 `sessionId`）。
   - **系统静音（`isClientSilenced() == true`）**：立即封口当前块，插入 `gaps(reason=SILENCED)`；取消静音后闭合 gap 并开新块。
   - **本机扬声器外放媒体（`AudioManager.AudioPlaybackCallback`）**：检测到活跃 `USAGE_MEDIA`/`USAGE_GAME` 播放且当前音频路由为**内置扬声器**（非耳机/蓝牙输出）时，立即封口当前块并写 `gaps(reason=MEDIA_PLAYBACK)`，外放停止后自动恢复新块，无需无障碍权限即可彻底杜绝把短视频/微信语音外放误录为会议。
   - **蓝牙/USB 麦切换或 `AudioRecord` 读错（`AudioDeviceCallback`）**：封口当前块，记短 `gaps(reason=DEVICE_SWITCH)`，退避重开 `AudioRecord`（最多重试 3 次，连续失败才停录并通知）。
   - **手动停止 / 到达每日定时自动停录时间**：立即封口当前块，更新 `sessions.endedAt` 与 `endReason=USER_STOP | AUTO_SCHEDULE`，入队处理任务。
5. **标记（Bookmark）**：通知栏“标记”按钮触发 `PendingIntent`，1 秒内写入 `bookmarks(sessionId, createdAt, startAt=max(sessionStart, T-30s), endAt=T+30s)`；若会话在 `T+30s` 前停止，结束时把 `endAt` 裁剪为 `session.endedAt`。

### 2. 处理编排与防 WorkManager 10 分钟超时

为了解决 WorkManager 单次运行 10 分钟硬上限以及手动/充电触发冲突，采用**双队列 + 微批 Checkpoint 续跑**：

| 队列名 | 触发入口 | Constraints | 行为 |
| --- | --- | --- | --- |
| `daytalk_auto_process` | 充电连接、录音停止、30 分钟兜底 PeriodicWork | `requiresCharging = true` | 跑完 Stage 1 微批后，若仍有未处理块则链式续排；无剩余块时转入 Stage 2 |
| `daytalk_manual_process` | 用户手动点“立即处理” | **无** `requiresCharging`（电量 < 15% 时 UI 二次确认） | 若从前台启动，挂 `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING` 展示进度，同时实现 `onTimeout()` 安全取消并无缝降级回普通微批续跑 |

- **微批预算**：`AudioProcessWorker` 每次运行最多处理 **15 个音频块（约 7.5 分钟录音）或累计耗时 ≤ 6 分钟**（留足 4 分钟安全余量防系统强杀）。每完成一个音频块（或合并段）即提交 Room 事务推进游标；批次结束若库中仍有 `closed=true && processed=false` 的块，调用 `enqueueUniqueWork(..., APPEND_OR_REPLACE)` 续排下一批。

### 3. Stage 1：增量音频流水线

仅处理 `closed = true && processed = false` 的音频块（录音进行中也可安全运行）：

1. **解码与强制重采样（`AudioDecoderResampler`）**：
   - 使用 `MediaExtractor` + `MediaCodec` 解码 `.ogg`/`.m4a`。
   - **关键修正**：必须从解码器 `INFO_OUTPUT_FORMAT_CHANGED` 读取真实 `KEY_SAMPLE_RATE`（Android Opus 解码器默认输出 **48 kHz**！）与 `KEY_CHANNEL_COUNT`，混单声道并通过抗混叠下采样（48 kHz→16 kHz 为整 3 倍低通抽取，其他采样率用线性/sinc 插值）统一输出 **16 kHz 单声道 Float32 PCM**。
2. **人声检测与跨块拼接（`VadSegmenter`）**：
   - 逐块送 `silero_vad.onnx`（16 kHz）。
   - **尾部挂起态（`TAIL_OPEN`）**：若当前批次最后一块音频尾部处于人声活动态，且所属 `session.endedAt == null`（录音仍在进行），不强行截断该段，将尾部语音状态保留待下一块封口后再闭合；若会话已结束则立即闭合。
   - 跨块相接的语音区间合并；超过 30 秒的长区间在 20–30 秒能量最低处切开（记录原始连续关系）。回放范围前后各扩 1.5 秒（可跨块读取，不强行截死在单块边界）。
3. **受保护的空块删除**：
   - 对 `hasSpeech == false` 的音频块，删除前必须同时满足两个保护条件，否则保留（标 `protectedReason`）：
     1. 不与任何 `bookmarks` 的 `[startAt, endAt]` 区间重叠；
     2. 不为相邻 `hasSpeech == true` 块的边缘段（距边界 < 2 秒）提供 1.5 秒回放前后缓冲。
4. **端侧转写（`Transcriber`）**：
   - 语音段送 `SenseVoice`（int8，2025-09-09，`language = "zh"` 默认锁定中文防噪声误识为日/韩文，`use_itn = true`，2–4 线程）。
   - **时间戳校验**：落库前检查 `timestamps.size == tokens.size && timestamps.isNotEmpty()`；若实测发现 `use_itn = true` 导致时间戳缺失或偏移，支持切换 `use_itn = false` 对比，或在无时间戳时启用下述“声纹段级归属 + 整段播放”退化路径。
5. **改良可靠性评分（`ReliabilityScorer`）**：
   - 在 `segments.reliability` 存综合分（0–1），并在 `reliabilityDetail` 存分项 JSON 便于排查和阈值标定：
     - **信噪比（SNR）**：相对同会话静音噪声底估算；
     - **净语速异常**：**仅对有效人声净时长 ≥ 3 秒的段**检查“< 1 字/秒 或 > 8 字/秒”（避免“好 / 收到 / 嗯”等正常短回应被误杀）；
     - **内容异常**：空转写、单字/短语连续异常重复（CTC 塌缩）、非预期语种字符（如中文会话中出现日/韩假名或乱码比例 > 15%）；
     - **可选交叉校验**：阈值标定不达标（“不可靠段中 WER > 30% 占比 < 60%”）时，对疑似段启用 `Paraformer 中文 int8` 复核，编辑距离差异 > 40% 判不可靠。
6. **说话人分离与本人声纹标注（`SpeakerTagger`）**：
   - **声纹注册**：引导用户在正常办公环境下朗读 2–3 句（共 15–20 秒），校验平均音量与信噪比合格后，提取多段嵌入取 L2 归一化均值作为 `enrolledEmbedding`。
   - **分离方案（真机实测二选一，优先方案 A）**：
     - **方案 A（推荐）**：调用 `sherpa-onnx` 内置 `OfflineSpeakerDiarization`（`pyannote-segmentation-3-0.onnx` + `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`）先切出干净的说话人边界，再对每个说话人簇的平均声纹与 `enrolledEmbedding` 做余弦相似度比对，高于阈值标 `ME`，否则标 `OTHER`。
     - **方案 B（备选轻量滑窗）**：1.5 秒窗口 / 0.75 秒步长提取 CAM++ 声纹，经 3 窗中值滤波 + 滞回双阈值（如进入 `ME` ≥ 0.62、退出 < 0.54）消除切换抖动。
   - **Token 归属与无时间戳兜底**：有有效 `timestamps` 时，按时间戳将 token 归入对应 `turns`；若 `timestamps` 不可用，则退化为“每个声纹切分出的子段单独送转写”或“整段按主说话人归属”，确保说话人功能不崩溃。

### 4. Stage 2：事件封口、DeepSeek 人生复盘、证据级「回忆查证」与自我画像

1. **事件归并与逻辑日归属（支持 24h 自然跨午夜）**：
   - 相邻语音段间隔 > 180 秒拆为两段独立事件（`conversations` 表，涵盖多人对话与单人自言自语灵感）；
   - **逻辑日 `logicalDate` 计算**：以用户设定的“每日分界点”（默认凌晨 `04:00`）划分，`startAt` 在当天 `00:00–03:59` 的深夜事件自动归入前一个逻辑日，熬夜复盘不断层。
   - **场景自动识别 (`sceneTag`)**：全部轮次均标为 `ME` 时自动标 `SOLO_IDEA`（灵感自述）；多人对话由 DeepSeek 结合上下文归类为 `WORK` / `MEETING` / `LIFE`。
   - 一段事件只有在以下任一条件满足时才标记为 `sealed = true` 并进入 LLM 分析：
     - 其最后一段语音之后，已处理完成的音频时间已前进 **≥ 180 秒且无新语音**；
     - 所属录音会话已结束（`sessions.endedAt != null`）。
2. **证据级「回忆查证」（`MemoryRecallUseCase`，零向量库方案）**：
   - **模式 A（纯本地毫秒直搜）**：查询 Room `search_fts`（`@Fts4`），支持关键词 + `sceneTag` + `logicalDate` 区间过滤，1 秒内列出原话与回听按钮，零网络请求。
   - **模式 B（按需 AI 回忆查证）**：用户输入自然语言问题（如“上个月我跟老张约的测试时间是什么？”），客户端先用本地分词提取关键词查 `search_fts`（必要时做近义时间词解析如“上周/上个月”转为 `logicalDate` 过滤），取相关性 Top 20 原话片段连同 `[episodeId, segmentId, logicalDate, time, speaker, text]` 发给 DeepSeek；DeepSeek 严格只基于召回片段作答并标注 `[segmentId]` 出处，经 `SourceVerifier` 校验后展示可点击跳回原记录的证据卡片；召回为空时直接本地提示“档案中未找到相关记录”，不调大模型。
2. **单段对话 DeepSeek 分析**：
   - **输入构造**：按时间顺序传入该对话的 `turns`（优先使用 `effectiveText = cloudText ?: text`），并把落在该对话时间范围内的 **`bookmarks` 显式注入对应段号**，格式示例：
     `[段12] [对方] ... ★用户标记(备注: 没听清这个参数)`
     对低可靠性且未重转的普通段，标记 `[低可靠-已跳过明细]` 不进入没听懂清单；但若该段**同时被用户手动标记**，仍保留传入并要求大模型标注“原转写不可靠，建议先云端重转”。
   - **长对话切分**：超过 6 万字时，优先在相邻停顿最长的轮次边界切分，并保留 **800 字前后重叠上下文（overlap）**，各块分别分析后合并并对重复的承诺/待跟进/话题做去重。
   - **请求参数**：`POST {baseUrl}/chat/completions`，`Authorization: Bearer {key}`，默认推荐非推理模型（如 `deepseek-chat`），`temperature = 0.2`，`response_format = {"type":"json_object"}`，`max_tokens = 4096`，附加参数 JSON 合并进请求体。超时 10s/120s；429/5xx 指数退避重试 3 次；401/402 不重试直接报错；若返回 `finish_reason == "length"`，自动缩小单次输入字数上限后重试一次。
   - **来源校验（防过脆误丢）**：
     - `segmentId` 必须属于当前对话；
     - `quote` 匹配采用两级策略：（a）去标点后为该段 `effectiveText` 子串 → 通过；（b）否则在段内做滑窗字符编辑相似度（Levenshtein / LCS ratio），**≥ 0.85** 视为口语轻度顺滑通过，并**自动将原段精确子串回填展示**；低于 0.85 则丢弃并记录丢弃计数（供调试统计）。
3. **当日报告与沟通画像**：
   - **当日报告触发门控**：仅在当日无进行中录音会话（或已到用户设定的晚间复盘时间，如 21:00 / 用户手动点击“生成/刷新今日复盘”），且当日所有 `sealed` 对话处于 `DONE` / `SKIPPED` / `FAILED` 终态时生成。后续若补录或云端重转刷新了某段对话，可将当日报告标为 `STALE` 供一键更新。
   - **沟通画像（本地计算，不耗 LLM Token）**：
     - 我 / 对方说话时长占比：按 `turns` 有效时长汇总（AC-20 未验证通过时显示“未验证”）；
     - 我的提问占比：我方 `turns` 中包含问号或中文疑问句式规则（吗/呢/是不是/能不能/怎么/为什么/多少/哪/啥）的轮次占比；
     - 我的口头禅前 5 项：对我方文本做内置口语填充词/高频 2–4 字短语统计（如“然后”“那个”“就是说”“其实”等，支持用户自定义忽略词）；
     - **打断次数（明确单声道估算口径）**：因单声道无重叠语音分离，统计 `OTHER → ME` 轮次切换中，**间隔 < 300 ms 且上一条 `OTHER` 轮次不以句末标点（`。？！?!`）结尾**的次数，界面明确标注“基于停顿与标点的单声道估算”。
4. **持久化费用熔断（`daily_usage` 表）**：
   - 每次 LLM 成功响应即累加 `daily_usage.llmTokensUsed`（存 Room，杀进程不清零），超每日上限（默认 200 万 token）暂停当日复盘并提示。

### 5. 云端重转（默认百度短语音极速版，双协议适配）

```kotlin
interface CloudAsrClient {
    val providerId: String
    suspend fun transcribe(pcm16kMono: ByteArray, durationMs: Long): CloudAsrResult
}
```

1. **首选实现：`BaiduShortAsrClient`（复用已有 `AppID=<YOUR_APP_ID>`）**：
   - **鉴权 (`BaiduOAuthManager`)**：`POST https://aip.baidubce.com/oauth/2.0/token`（`grant_type=client_credentials&client_id={apiKey}&client_secret={secretKey}`）。获取的 `access_token` 与 `expiresAtEpochMs`（约 30 天）经 Keystore 加密存 DataStore，过期前 60 秒自动刷新；若接口报 `3302` 鉴权错误，自动强制刷新 token 重试 1 次。
   - **识别请求**：通过 `AudioSliceExtractor` 提取选中段（含前后 1.5 秒缓冲）或 60 秒书签对应的 16 kHz / 16-bit LE / 单声道 **RAW PCM**，直接发起：
     `POST https://vop.baidu.com/pro_api?dev_pid=80001&cuid={deviceCuid}&token={access_token}`
     Header：`Content-Type: audio/pcm;rate=16000`（可在设置页切换为标准版 `https://vop.baidu.com/server_api` + `dev_pid=1537/1737/1637` 用于英文或方言片段）。
   - **60 秒上限防护**：百度短语音接口硬上限 60 秒。若待重转音频 ≤ 55 秒则单次上传；若 > 55 秒（例如 60 秒书签），在 40–55 秒低能量处自动切成两片，**串行上传（并发=1，防 `3305` QPS 限流）**后拼接文字。
   - **多说话人段保真**：若选中语音段含多个不同说话人 `turns`（且有有效边界），优先按轮次分别切片上传百度重转并写回各 `turn.cloudText`，同步拼成 `segment.cloudText`；若单说话人或无轮次边界则整段上传。
   - **错误码分级处理**：
     - `err_no = 3301`（音频质量差/静音）：提示“音频过轻或为静音，百度未能识别”，不重试；
     - `err_no = 3302`（Token 失效或配额/权限不足）：自动刷新 token 重试 1 次；仍失败则明确提示检查百度控制台免费额度或权限，不继续扣试；
     - `err_no = 3305`（并发超限）：指数退避重试 2 次。
   - **每日调用上限熔断**：调用前检查 `daily_usage.cloudAsrCallsUsed < maxDailyAsrCalls`（默认 30 次/天，可调），防免费额度用尽后若控制台开了后付费而产生意外账单。
   - **重转后复盘闭环**：重转成功写入 `segments.cloudText`、`segments.asrProvider`、`segments.asrState = CLOUD_ENHANCED`（若原为 `UNRELIABLE`，自动升级为可靠），并将所属 `conversations.analysisState` 置为 `STALE`，时间线与复盘页提示“已更新转写，点击刷新本段复盘”（不自动静默调 LLM 扣费）。
2. **备选与预留实现**：
   - `OpenAiAsrClient`：保留可选 OpenAI 兼容 `/audio/transcriptions`（multipart WAV）适配器。
   - 预留 `BaiduRealtimeAsrClient`（`wss://vop.baidu.com/realtime_asr`, `dev_pid=15372`）：v2 暂不启用，备忘历史实测约束——WebSocket `START` 帧 `data` 必须同时携带 `appid` + `appkey` + `access_token`。
   - **明确隔离**：不向 `aip.baidubce.com/.../publiccloudspeech/v1/...`（语音识别大模型）发请求，除非用户未来另行开通该产品线并显式切换配置。

### 6. 跨块无缝回放与音频切片（`player` + `AudioSliceExtractor`）

一个 60 秒书签必然跨越 2–3 个 30 秒音频块，跨块合并段也常跨 2 个块。设计统一时间区间映射器：

1. 给定任意 `[reqStartAt, reqEndAt]`，查询同 `sessionId` 且 `audioDeleted == false`、与该区间重叠的已封口 `chunks`（按 `startAt` 升序）。
2. **播放（`player`）**：为每个命中块构造带 `MediaItem.ClippingConfiguration(startPositionMs, endPositionMs)` 的切片项，通过 Media3 `ConcatenatingMediaSource` 组成连续播放列表，对外暴露单一虚拟时间轴 `[0, totalDurationMs]`，支持拖动进度条与句级 `seekTo(sentenceStartAt - reqStartAt)`。
3. **切片提取（`AudioSliceExtractor`）**：复用 `AudioDecoderResampler` 解码每个命中块并按起止采样点拼接为连续 16 kHz PCM16，供百度云重转使用（无二次压缩损耗）。

## 核心接口

```kotlin
// capture
interface ChunkWriter {
    fun start(file: File, startEpochMs: Long)
    fun write(pcm: ShortArray, count: Int)               // 16 kHz mono PCM16
    fun finish(): ChunkSealResult                        // 精确 durationMs(按样本计数), codec, sampleRate
}

// audio
interface AudioDecoderResampler {
    fun decodeTo16kMonoFloat(file: File, codec: AudioCodec): FloatArray
    fun decodeSliceTo16kMonoPcm16(chunks: List<ChunkSlice>): ByteArray
}

// process
class VadSegmenter(model: File) {
    fun processChunk(samples16k: FloatArray, isSessionEnded: Boolean): VadChunkOutput
    // VadChunkOutput 包含已闭合语音区间与可选 TAIL_OPEN 挂起缓冲
}

class Transcriber(model: File, tokens: File, language: String = "zh", useItn: Boolean = true, threads: Int = 2) {
    fun transcribe(samples16k: FloatArray): AsrResult
}
data class AsrResult(val text: String, val tokens: List<String>, val timestamps: List<Float>, val timestampsValid: Boolean)

class SpeakerTagger(diarizerOrExtractor: AutoCloseable, enrolled: FloatArray?) {
    fun tagSegment(samples16k: FloatArray, asr: AsrResult): List<TaggedTurn>
}

// cloudasr
interface CloudAsrClient {
    val providerId: String
    suspend fun transcribe(pcm16kMono: ByteArray, durationMs: Long): CloudAsrResult
}

// llm
interface LlmClient {
    suspend fun analyzeConversation(input: ConversationInput): ConversationAnalysis
    suspend fun dailyReport(input: DailyInput): DailyReport
}
```

## 数据模型（Room + 加密 DataStore）

音频文件存放在应用私有目录 `filesDir/audio/<sessionId>/<chunkSeq>.<ogg|m4a>`。

| 表 | 字段（v2 补全） | 说明 |
| --- | --- | --- |
| `sessions` | `id`, `startedAt`, `endedAt`, `endReason`, `noiseFloorDb` | 录音会话；`noiseFloorDb` 供 SNR 评分 |
| `chunks` | `id`, `sessionId`(FK), `seq`, `fileName`, `codec`, `sampleRate`, `captureMode`, `startAt`, `durationMs`, `closed`, `processed`, `hasSpeech`, `protectedReason`, `audioDeleted` | `captureMode`: `HIGH_FIDELITY`/`LOW_POWER_VAD`；`protectedReason` 标明 `BOOKMARK`/`BOUNDARY` 防误删 |
| `gaps` | `id`, `sessionId`(FK), `startAt`, `endAt`, `reason` | `PAUSE` / `SILENCED` / `MEDIA_PLAYBACK` / `SLEEP_QUIET` / `DEVICE_SWITCH` / `CRASH` |
| `bookmarks` | `id`, `sessionId`(FK), `createdAt`, `startAt`, `endAt`, `note` | 补齐 `sessionId` 外键，支持级联删除与按段注入 LLM |
| `speakers` | `id`, `name`, `isSelf`, `embeddingBlob`, `createdAt` | 默认含 `ME` 记录；预留可扩展结构，V2.5 零迁移支持命名常用熟人声纹 |
| `segments` | `id`, `sessionId`(FK), `conversationId`(FK?), `startAt`, `endAt`, `text`, `cloudText`, `asrProvider`, `reliability`, `reliabilityDetail`, `asrState` | `asrState`: `LOCAL_OK` / `UNRELIABLE` / `CLOUD_ENHANCED`；展示与复盘统一取 `cloudText ?: text` |
| `turns` | `id`, `segmentId`(FK), `speakerId`(FK?), `speaker`, `startAt`, `endAt`, `text`, `cloudText` | `speaker`: `ME` / `OTHER` / `UNKNOWN` |
| `conversations` | `id`, `sessionId`(FK), `logicalDate`, `sceneTag`, `startAt`, `endAt`, `sealed`, `title`, `summary`, `analysisState`, `error` | `logicalDate` 按 04:00 每日分界点归属；`sceneTag`: `WORK`/`MEETING`/`LIFE`/`SOLO_IDEA` |
| `topics` | `id`, `conversationId`(FK), `title`, `startAt`, `endAt` | 话题时间线 |
| `items` | `id`, `conversationId`(FK), `type`, `text`, `quote`, `segmentId`, `bookmarkId`?, `explanation`, `needsContext`, `priority`, `status` | `bookmarkId` 与 `priority` 支持用户标记置顶 |
| `daily_reports` | `date`(PK), `generatedAt`, `reportJson`, `statsJson`, `state` | `state`: `FRESH` / `STALE` |
| `daily_usage` | `date`(PK), `llmTokensUsed`, `cloudAsrCallsUsed`, `cloudAsrSecondsUsed` | **持久化每日熔断计数器**，防杀进程归零 |
| `search_fts`（`@Fts4`） | `entityType`, `entityId`, `localDate`, `content` | SQLite 轻量全文检索虚拟表（索引 `segments.effectiveText` 与 `items`，毫秒级直搜原话，不引入向量库） |

- **设置与密钥存储**：非敏感配置存 Preferences DataStore；DeepSeek API Key、百度 `APP_ID`/`API_KEY`/`SECRET_KEY` 及缓存的 `access_token` 经 Android Keystore AES-GCM 加密后存 DataStore。严禁硬编码或提交至仓库（开发联调期可选由 `.gitignore` 忽略的 `local.properties` 仅在 Debug 构建注入测试默认值）。
- **物理删除策略（AC-26）**：
  - **删除某天 / 某次会话**：直接物理删除全部关联音频文件，Room 事务级联清除该天/会话全部表（含 `bookmarks`、`daily_reports`）。
  - **删除某段对话**：先清除该对话的 `conversations`/`topics`/`items`/`segments`/`turns` 并将当日 `daily_reports.state` 置为 `STALE`；随后检查该对话关联的所有 `chunks`：若某块不再与任何其他存活 `segments` 或 `bookmarks` 重叠，直接物理删除文件并移除记录；若边缘块仍被邻段共享，由 `AudioSliceExtractor` 将该块中被删时间区间覆写为静音 PCM 后重新封装替换原文件，彻底消除音频残留。
- **7 天自动过期**：每日清理 Worker 删除 `startAt < now - 7d` 的音频文件并置 `audioDeleted = true`，保留所有文字、书签记录和复盘。

## 错误处理

| 情况 | 处理 |
| --- | --- |
| 麦克风或通知权限被拒 | 不启动录音，首页明确指出缺少哪项权限并引导系统设置 |
| `AudioRecord` 路由变更或瞬时读取错误 | 立即封口当前块，记 `DEVICE_SWITCH` gap，退避重开最多 3 次；仍失败才停录并通知 |
| 系统静音（来电/会议） | 立即封口当前块，写 `SILENCED` gap；恢复后新开块 |
| 进程被杀 | 下次启动清理所有 `closed=false` 未封口块，补写 `CRASH` gap，首页提示中断时间 |
| 剩余存储 < 500 MB | 封口当前块、停止录音并发出高优先级通知 |
| `ProcessWorker` 接近 10 分钟或收到 FGS `onTimeout()` | 当前块提交后立刻保存游标退出，并续排下一批普通 WorkManager 任务，不崩溃不丢进度 |
| 模型文件缺失 | 停留显式引导页，提供“本地导入”和“点击下载”两个手动按钮（零静默联网） |
| 百度 OAuth / `pro_api` 失败（3301/3302/3305） | 3301 提示静音/杂音；3302 自动刷新 token 一次后仍败则提示检查额度；3305 退避重试 |
| 超过每日 LLM Token 或百度重转次数上限 | 停止当天对应云端调用并明确提示，用户可在设置页手动调高上限 |
| 大模型返回截断（`finish_reason=length`）或 JSON 解析失败 | 截断时自动缩小分段上限重试一次；单条来源不通过记日志并丢弃，整段失败标 `FAILED` 支持单段重试 |

## 测试策略

- **JVM 单元测试**：五类封口与时间轴线性校验、48k→16k 重采样精度、`TAIL_OPEN` 跨块 VAD 合并与书签保护删空块、改良可靠性评分（短句豁免/乱码检测）、模糊来源校验与回填、单声道打断估算、沟通画像统计、每日熔断计数。
- **云端契约测试（MockWebServer）**：
  - 百度 OAuth token 缓存/过期提前刷新/`3302` 刷新重试；`pro_api` RAW PCM 上传、>55s 自动切片拼接、`3301`/`3305` 处理；
  - DeepSeek 请求体、书签注入、`finish_reason=length` 缩窗重试、429/5xx 退避、401/402 快速失败。
- **设备集成测试**：2 分钟录音+暂停+恢复+书签跨块回放（验证 60 秒书签无缝播放与时间对齐）、共享边缘块静音覆写删除验证、微批断点续跑验证、零静默联网抓包验证（AC-14）。
- **真机实测门禁（里程碑 1，真我 GT8）**：
  1. 8 小时息屏连续录音耗电（`WakeLock` 开 vs 关）、温度、中断次数；
  2. Opus/Ogg 16 kHz 编解码与解码输出采样率验证（确认 48 kHz 重采样路径）；
  3. `MIC` / `VOICE_RECOGNITION` / `CAMCORDER` 三音频源 1 米远场 WER 对比；
  4. SenseVoice（`language="zh"`, `use_itn=true` vs `false`）RTF、WER 与 `timestamps` 完整性验证；
  5. 说话人分离方案 A（`OfflineSpeakerDiarization`）vs 方案 B（滑窗平滑）在 10 段双人对话上的准确率对比；
  6. 真机端到端实测百度 `pro_api(80001)` 云端重转与 DeepSeek 复盘闭环。

## 由实测决定的参数

| 参数 | 决定规则 |
| --- | --- |
| 音频源（`MIC` / `VOICE_RECOGNITION` / `CAMCORDER`） | 远场测试集 WER 最低者 |
| 录音编码（Opus/Ogg 24 kbps 或 AAC-LC/M4A 32 kbps） | 真机 MediaCodec+Muxer 稳定性与解码无畸变者优先 Opus |
| `PARTIAL_WAKE_LOCK` 策略 | 8 小时息屏不中断前提下耗电更低者 |
| 说话人分离方案（方案 A `OfflineSpeakerDiarization` vs 方案 B 滑窗平滑） | 10 段双人对话时长加权准确率 ≥ 80% 且更高者 |
| 声纹相似度阈值 | 测试集上使“我 / 对方”准确率最高（方案 B 同时标定滞回双阈值） |
| 可靠性阈值 | 不可靠段中 WER > 30% 占比 ≥ 60%；不达标则启用 Paraformer 交叉校验 |
| SenseVoice `use_itn`、时间戳与执行后端 | 验证 `use_itn=true` 下时间戳完整性；同步评估真我 GT8 骁龙 8 至尊版 `sherpa-onnx` QNN NPU vs CPU 4 线程的 RTF 与稳定性，稳则开 NPU、不稳稳退 CPU |

## 依赖、权限与构建

- **AndroidManifest 权限清单**：
  - `RECORD_AUDIO`（运行时申请）
  - `POST_NOTIFICATIONS`（Android 13+ 运行时申请）
  - `FOREGROUND_SERVICE`
  - `FOREGROUND_SERVICE_MICROPHONE`（录音前台服务）
  - `FOREGROUND_SERVICE_MEDIA_PROCESSING`（手动处理可选前台服务，须实现 `onTimeout()`）
  - `WAKE_LOCK`（受实测结果控制开关）
  - `INTERNET`（仅在显式模型下载 / DeepSeek / 百度重转时使用）
- **工具链与配置**：
  - Gradle wrapper 由 `E:\personal\devtools\gradle\gradle-9.8.0` 生成；JDK 21；Android SDK 36（`minSdk 29`, `targetSdk 36`）。
  - `local.properties` 指向 `sdk.dir=E:\\personal\\devtools\\android-sdk`（遵循工作区规范，项目内不放工具链）。
  - 仅构建 `arm64-v8a`。
- **核心依赖**：
  - Jetpack Compose、Room、WorkManager、DataStore、Media3 ExoPlayer、OkHttp、kotlinx.serialization；
  - `sherpa-onnx`：JitPack 坐标修正为 `com.github.k2-fsa:sherpa-onnx:<release-tag>`（以最新官方稳定 tag 为准），**优先推荐直接下载 GitHub Releases 预编译 Android `.aar` 放入 `app/libs/` 本地集成**，避免 JitPack 网络波动或大体积 `.so` 拉取失败。
- **模型分发**：
  - `silero_vad.onnx`（约 629 KB）、`3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`（约 28 MB）与可选 `pyannote-segmentation-3-0.onnx`（约 6 MB）可随 APK 或统一由首次显式导入；
  - `SenseVoice int8`（约 229 MB）不随 APK，首次使用时由用户手动选择“本地导入”或“点击下载”。
