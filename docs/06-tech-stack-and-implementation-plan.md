# 06 技术栈、工程蓝图与开发实施计划（DayTalk v3 敲板执行版）

日期：2026-12-11（已合并 [08 涛声源码拆解与敲板规划](08-taosheng-source-teardown-and-decision-plan.md) 的 `1A/2A/3A/4A/5A/6A` 决策与 7 项源码级纠偏）。
目标：直接指导 `E:\personal\daytalk` 原生 Android 工程的 M0 → M4 编码落地。

---

## 1. 完整技术栈选型（已对齐本机 `E:\personal\devtools`）

| 层次 | 选型 | 推荐/已验证版本 | 选型理由与关键约束 |
| --- | --- | --- | --- |
| 开发语言 | Kotlin | **2.2.10**（AGP 9.3 内置） | AGP 9.x 原生内置 Kotlin 支持，**不要**再单独声明 `kotlin-android` 插件 |
| 构建工具 | Gradle + AGP + JDK | Gradle **9.8.0** · AGP **9.3.1** · Temurin **JDK 21** | 已在 `E:\personal\devtools` 实测可用；需强制对齐 `kotlin-stdlib:2.2.10` 防传递依赖带入 Gradle 9.8 的 2.4 元数据 |
| Android 目标 | Compile / Target / Min SDK | `compileSdk = 36` · `targetSdk = 36` · `minSdk = 29` | 仅构 `arm64-v8a`，目标验收机为真我 GT8（Android 16） |
| UI 框架 | Jetpack Compose + Material 3 | Compose BOM `2026.06.00` · `activity-compose 1.13.0` · Navigation Compose | 声明式状态驱动，适配多状态录音主控、时间线与复盘四页签 |
| 异步与状态 | Kotlin Coroutines + StateFlow | `lifecycle 2.10.0` | 单向数据流（UDF）：Repository/Service 暴露 Flow → ViewModel → Compose |
| 录音与编解码 | `AudioRecord` + `MediaCodec` + 纯 Kotlin `OggOpusWriter` | Android Platform API 29–36 | 16 kHz PCM16（息屏 240ms 批读 + `PcmBatchClock`）→ 两阶段 `.recording/.confirmed` → 纯 Kotlin RFC 7845 `OggOpusWriter` 24 kbps + `OggGuard` 24h AAC-LC/M4A 熔断回退 |
| 跨块回放 | AndroidX Media3 ExoPlayer | `media3-exoplayer` + `media3-common` | 支持 `ClippingConfiguration` + `ConcatenatingMediaSource`，无缝播放跨块 60s 书签与语音段（配悬浮歌词条 `PlayerBar`） |
| 端侧 AI 引擎 | ONNX Runtime + `:local_asr` 独立进程 (`sherpa-onnx`) | ORT Java (Silero VAD / CAM++) + `:local_asr` 独立进程 SenseVoice | 主进程跑 VAD/CAM++；`:local_asr` 空闲 360s `killProcess` 彻底回收；M0 CPU 起步，M1/M2 `patchelf` 隔离双 ORT 接入 GT8 `SM8750` QNN HTP V79 NPU |
| 本地数据库 | Room + KSP2 | `room-runtime` / `room-ktx` / `room-compiler` | **14 张精简表** + 纯 SQLite 递归 CTE Bigram `FTS4`（`@Fts4(contentEntity = Any::class)`）+ `history_bounds` 毫秒级区间表 + `digest_pending` 崩溃安全表 |
| 配置与加密 | DataStore Preferences + Android Keystore | `datastore-preferences` + `javax.crypto` AES-256-GCM | 避免废弃的 `EncryptedSharedPreferences`，直接用 Keystore 密钥做 AES-GCM 加解密后存 DataStore |
| 后台调度 | WorkManager | `work-runtime-ktx` | 双队列（`AUTO_CHARGING` 与 `MANUAL`）+ 微批续排，规避 10 分钟执行限制 |
| 网络与序列化 | OkHttp + `kotlinx.serialization` | OkHttp `4.12.0` + `kotlinx-serialization-json` | 无反射、R8 裁剪友好，同时服务 DeepSeek REST 与百度 OAuth/`pro_api` REST |
| 依赖注入 | 手工构造 `AppContainer`（单模块推荐） | 无重型 DI 框架 | 个人单模块应用用 `AppContainer` 清晰直观，避免 Hilt/KAPT 在 AGP 9.x 上的额外编译坑 |
| 测试框架 | JUnit 4 + Coroutines Test + OkHttp MockWebServer + Room InMemory | `junit 4.13.2` + `mockwebserver` | 完整覆盖核心算法、云端契约、删除一致性与设备集成测试 |

---

## 2. 本地工具链与关键工程配置蓝图

### 2.1 `local.properties`（严格 `.gitignore`，禁止提交）

```properties
sdk.dir=E:\\personal\\devtools\\android-sdk

# 可选：仅用于 Debug 真机联调时预填设置页测试凭证（严禁提交至 Git！）
# DAYTALK_DEBUG_BAIDU_APP_ID=
# DAYTALK_DEBUG_BAIDU_API_KEY=
# DAYTALK_DEBUG_BAIDU_SECRET_KEY=
# DAYTALK_DEBUG_DEEPSEEK_API_KEY=
```

### 2.2 `.gitignore` 必须包含项

```gitignore
local.properties
.gradle/
build/
app/build/
*.apk
*.aab
*.jks
*.keystore
app/src/main/assets/models/*.onnx
!app/src/main/assets/models/silero_vad.onnx
```

### 2.3 `app/build.gradle.kts` 关键要点（适配本地 Gradle 9.8.0 + AGP 9.3.1）

```kotlin
plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp) // KSP2 对齐 Kotlin 2.2.10
}

android {
    namespace = "com.daytalk.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.daytalk.app"
        minSdk = 29
        targetSdk = 36
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// 关键：与 AGP 9.3 内置 Kotlin 编译器 (2.2.10) 对齐，避免 Gradle 9.8 带入 2.4 元数据冲突
configurations.configureEach {
    resolutionStrategy.force(
        "org.jetbrains.kotlin:kotlin-stdlib:2.2.10",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.2.10",
        "org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.2.10",
    )
}
```

### 2.4 `AndroidManifest.xml` 权限与服务骨架

```xml
<uses-permission android:name="android.permission.RECORD_AUDIO" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROCESSING" />
<uses-permission android:name="android.permission.WAKE_LOCK" />
<uses-permission android:name="android.permission.INTERNET" />

<application android:name=".DayTalkApp" ...>
    <service
        android:name=".service.RecordingService"
        android:exported="false"
        android:foregroundServiceType="microphone" />

    <!-- WorkManager 手动触发长时处理使用 mediaProcessing FGS -->
    <service
        android:name="androidx.work.impl.foreground.SystemForegroundService"
        android:foregroundServiceType="mediaProcessing"
        tools:node="merge" />
</application>
```

---

## 3. 完整工程目录结构

```text
E:\personal\daytalk\
├── README.md                          # 产品总蓝图与文档总索引
├── docs/
│   ├── 01-research.md                 # 调研与技术选型 (v2)
│   ├── 02-requirements.md             # 需求与验收标准 AC-01~AC-27 (v2)
│   ├── 03-design.md                   # 系统架构与核心设计 (v2)
│   ├── 04-v1-review.md                # V1 评审问题与 V2 修订清单
│   ├── 05-ui-ux-spec.md               # UI/UX 视觉与交互规范
│   └── 06-tech-stack-and-implementation-plan.md  # 本文档
├── settings.gradle.kts
├── build.gradle.kts
├── gradle/libs.versions.toml
├── local.properties                   # gitignored，指向 E:\personal\devtools\android-sdk
└── app/
    ├── build.gradle.kts
    ├── libs/                          # 推荐放入官方预编译 sherpa-onnx-*.aar
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── assets/models/         # silero_vad.onnx（随包）
        │   └── java/com/daytalk/app/
        │       ├── DayTalkApp.kt                  # Application + AppContainer 初始化 + 过期清理入队
        │       ├── MainActivity.kt                # Compose 入口 + Navigation + 全局 MiniPlayerBar
        │       ├── capture/
        │       │   ├── AudioCapture.kt            # AudioRecord + AudioDeviceCallback 热切换恢复
        │       │   ├── LowPowerVadGate.kt         # 省电监听档：前端 Silero VAD + 2s PCM 环形预缓冲
        │       │   ├── ChunkWriter.kt             # 接口 + OpusOggChunkWriter(含CSD) + AacM4aChunkWriter
        │       │   └── RecordingSessionManager.kt # 双档切换、六类即时封口编排、gaps 与 bookmarks 落库
        │       ├── service/
        │       │   ├── RecordingService.kt        # microphone FGS、通知栏动作、AudioRecordingCallback
        │       │   └── NotificationFactory.kt     # 录音常驻通知（3 按钮）与处理进度通知
        │       ├── audio/
        │       │   ├── AudioDecoderResampler.kt   # MediaCodec 解码 + 强制 48k→16k Float32/PCM16 重采样
        │       │   └── AudioSliceExtractor.kt     # 跨块精确切片（供重转）与共享块静音覆写重封装（供删除）
        │       ├── process/
        │       │   ├── ProcessScheduler.kt        # 双队列调度（AUTO_CHARGING / MANUAL）+ 链式续排
        │       │   ├── AudioProcessWorker.kt      # Stage 1 微批（≤15块/≤6分钟）+ onTimeout 安全退回
        │       │   ├── ReviewWorker.kt            # Stage 2 对话 SEALED 判定、LLM 复盘、日报生成
        │       │   ├── VadSegmenter.kt            # Silero VAD + TAIL_OPEN 挂起 + 书签/边界保护删空块
        │       │   ├── Transcriber.kt             # SenseVoice (zh, ITN) + Paraformer 可选复核
        │       │   ├── ReliabilityScorer.kt       # SNR + ≥3s 净语速 + CTC 重复/乱码检测
        │       │   ├── SpeakerTagger.kt           # 声纹注册质检 + OfflineSpeakerDiarization / 滑窗平滑
        │       │   ├── ConversationGrouper.kt     # >180s 拆对话 + localDate 跨午夜归属
        │       │   └── ProfileStatsCalculator.kt  # 本地沟通画像（占比、提问、口头禅、单声道打断估算）
        │       ├── cloudasr/
        │       │   ├── CloudAsrClient.kt          # 统一接口与结果模型
        │       │   ├── BaiduOAuthManager.kt       # OAuth 2.0 30 天 token 加密缓存与刷新
        │       │   ├── BaiduShortAsrClient.kt     # pro_api(80001)/server_api(1537) + >55s 切片 + 熔断
        │       │   ├── OpenAiAsrClient.kt         # 可选 /audio/transcriptions 适配器
        │       │   └── CloudRetranscribeUseCase.kt# 确认→切片→调用→写回 turns/segments→标对话 STALE
        │       ├── llm/
        │       │   ├── LlmClient.kt               # DeepSeek / OpenAI 兼容 HTTP 客户端 + 重试/熔断
        │       │   ├── PromptBuilder.kt           # 事件复盘（含书签与场景分类）、日报与回忆查证 Prompt
        │       │   ├── MemoryRecallUseCase.kt     # FTS4 原话直搜 + Top20 召回 + DeepSeek 证据级回忆查证
        │       │   ├── LongConversationSplitter.kt# >6万字按停顿切分 + 800 字 overlap + 合并去重
        │       │   └── SourceVerifier.kt          # 去标点子串 + 相似度≥0.85 模糊校验与原文回填
        │       ├── data/
        │       │   ├── db/                        # DayTalkDatabase, Entities, DAOs, Migrations
        │       │   ├── prefs/                     # SettingsStore (DataStore) + KeystoreCrypto (AES-GCM)
        │       │   ├── cleanup/                   # ExpiryCleanupWorker (7天音频清理) + DeletionCoordinator
        │       │   └── model/                     # ModelManager (本地 SAF 导入 / 显式下载 / SHA256 校验)
        │       ├── player/
        │       │   └── MultiChunkAudioPlayer.kt   # Media3 ConcatenatingMediaSource 跨块统一播放器
        │       └── ui/
        │           ├── theme/                     # Material 3 语义色、排版 Token
        │           ├── onboarding/                # 4 步首次引导
        │           ├── home/                      # Tab 1 今日主控与进度
        │           ├── timeline/                  # Tab 2 时间线、筛选与对话详情
        │           ├── bookmarks/                 # 60s 书签专页
        │           ├── review/                    # Tab 3 复盘四子页签（没听懂/日报/画像/话题）
        │           ├── settings/                  # Tab 4 设置、声纹注册、模型管理、realme 指引
        │           └── components/                # MiniPlayerBar、重转确认弹窗、删除确认弹窗
        └── test/                                  # JVM 单元测试 + MockWebServer 契约测试
```

---

## 4. 外部接口与 Prompt 工程契约

### 4.1 百度短语音识别极速版契约（`BaiduShortAsrClient`）

1. **获取 OAuth Token**：
   - `POST https://aip.baidubce.com/oauth/2.0/token`
   - Body (`application/x-www-form-urlencoded`): `grant_type=client_credentials&client_id={API_KEY}&client_secret={SECRET_KEY}`
   - 响应：`{ "access_token": "...", "expires_in": 2592000, "scope": "... brain_enhanced_asr ..." }`
   - 缓存策略：AES-GCM 加密存 DataStore，记录 `expiresAt = now + (expires_in - 60) * 1000`。
2. **极速版识别请求（默认）**：
   - `POST https://vop.baidu.com/pro_api?dev_pid=80001&cuid={stableDeviceId}&token={access_token}`
   - Header：`Content-Type: audio/pcm;rate=16000`
   - Body：原始 16 kHz / 16-bit LE / mono PCM 字节流（**严格 ≤ 55 秒 / 1,760,000 字节**；更长音频由客户端在低能量点切片串行调用）。
   - 成功响应：`{ "err_no": 0, "err_msg": "success.", "result": ["识别文本。"], "sn": "..." }`
3. **标准版切换（可选，英文/方言）**：
   - `POST https://vop.baidu.com/server_api?dev_pid=1537`（`1737` 英语、`1637` 粤语、`1837` 四川话），其余参数完全一致。
4. **错误码处理表**：

| `err_no` | 含义 | App 处理动作 |
| --- | --- | --- |
| `0` | 成功 | 落库 `cloudText`，`daily_usage.cloudAsrCallsUsed += 1`，父对话标 `STALE` |
| `3301` | 音频质量差 / 纯静音 | 不重试，UI 提示“该段音频过轻或无明显人声” |
| `3302` | Token 无效 / 权限或配额不足 | 强制刷新 OAuth Token 重试 1 次；仍 3302 则提示检查百度控制台免费额度或密钥 |
| `3305` | 并发超限（QPS 流控） | 退避 1s / 2s 重试最多 2 次 |
| 其他非 0 | 服务端或参数异常 | 记录脱敏错误码，UI 提示失败并保留原文 |

### 4.2 DeepSeek 单段对话分析 Prompt 契约

- **System Prompt 核心约束**：
  1. 你是严谨的个人沟通复盘助理。严格基于输入对话文本与用户背景进行分析，**严禁编造对话中未出现的内容**。
  2. 标注有 `★用户标记` 的段落代表用户当时没听清或重点关注，必须在 `unclear` 中优先给出解释（即使解释不了也要输出并设 `needsContext = true`）；若该段标有 `⚠低可靠`，说明端侧转写不准，请结合上下文推测并提示用户“建议云端重转”。
  3. 普通未标记的 `⚠低可靠` 段落不要编造 `unclear` 条目。
  4. 所有 `quote` 字段**必须直接摘抄原句（保持原词顺序）**，并填写准确的整数 `segmentId`。
  5. 仅输出合法 JSON，不加 Markdown 代码块说明。

- **User Prompt 格式**：
  ```text
  【用户职业与领域背景】
  {settings.userBackground}

  【对话信息】
  日期：{localDate}  起止：{startTime}-{endTime}

  【对话记录】
  [段12] [对方] 我们下周把 PDM 增益和 AGC 门限拆开测。 ★用户标记(备注: 没听清PDM)
  [段13] [我] 好的，我明天上午先把三麦原始数据抓出来发你。
  [段14] [对方] [⚠低可靠-仅作背景参考] ...
  ```

- **严格 JSON Schema**：
  ```json
  {
    "title": "不超过18字的事件主题标题",
    "sceneTag": "WORK | MEETING | LIFE | SOLO_IDEA",
    "summary": "不超过100字的核心结论与脉络",
    "ideas": [
      { "text": "高价值灵感或反思（若为自言自语/讨论灵感）", "quote": "原话摘抄", "segmentId": 12 }
    ],
    "topics": [
      { "title": "话题标题", "startSegmentId": 12, "endSegmentId": 15 }
    ],
    "commitments": [
      { "text": "我做出的承诺或待办", "quote": "原话摘抄", "segmentId": 13 }
    ],
    "followUps": [
      { "text": "需要跟进确认的问题", "quote": "原话摘抄", "segmentId": 12 }
    ],
    "unclear": [
      {
        "term": "PDM 增益",
        "quote": "原句摘抄",
        "explanation": "通俗解释（结合用户背景）",
        "needsContext": false,
        "fromBookmark": true,
        "segmentId": 12
      }
    ]
  }
  ```

- **来源校验器 (`SourceVerifier`) 规则**：
  1. `segmentId` 不在本对话内 → 丢弃并计入 `droppedCount`。
  2. 对 `quote` 与该段 `effectiveText` 同时去除中英文标点与空白：
     - 若为精确子串 → 通过，保留原文子串；
     - 否则在 `effectiveText` 上做同长度窗口模糊匹配（归一化编辑相似度 ≥ `0.85`）→ 通过，**自动回填 `effectiveText` 中的真实原文切片**；
     - 相似度 < `0.85` → 丢弃并计入 `droppedCount`。

### 4.3 DeepSeek 当日报告 Prompt 契约

- **输入**：当日所有已分析对话的 `id`、`时间段`、`title`、`summary`、`commitments`、`followUps`、`unclear` 摘要。
- **输出 JSON**：
  ```json
  {
    "overview": "不超过150字的今日沟通总览",
    "highlights": ["关键进展或共识1", "关键进展或共识2"],
    "nextActions": [
      { "action": "建议优先行动", "sourceConversationId": 5, "sourceSegmentId": 13 }
    ]
  }
  ```

### 4.4 本地沟通画像规则（`ProfileStatsCalculator`）

- **说话时长占比**：`meMs / (meMs + otherMs)`；仅当声纹注册完成且用户通过真机校验标记（`voiceprintVerified = true`）才展示数值，否则显示“未验证”。
- **提问占比**：我方轮次中含 `?`/`？` 或匹配疑问词正则 `(吗|呢|是不是|能不能|要不要|怎么|为什么|多少|哪个|哪里|啥|几点|何时)[。，,.]?$` 的占比。
- **口头禅 Top 5**：内置默认高频填充词库（`然后、那个、就是、就是说、其实、对吧、怎么说呢、反正是、 basically、OK`）+ 高频 2–4 字 ngram 统计，排除用户忽略词表后取前 5。
- **单声道打断估算**：统计相邻轮次从 `OTHER` 切到 `ME` 时，同时满足 `meTurn.startAt - otherTurn.endAt < 300ms` 且 `otherTurn.text` 末尾**不含** `[。？！?!]` 的次数，界面恒定附注“单声道估算”。

---

## 5. 分阶段开发实施计划（M0 → M4）

### M0：工程初始化与真机可行性门禁（预计 2–3 天）

- **目标**：搭好可构建运行的最小工程，并在**真我 GT8** 上跑通所有高风险硬件/模型实测，消灭架构未知数。
- **任务**：
  1. 用 `E:\personal\devtools\gradle\gradle-9.8.0` 初始化工程，配好 `local.properties`、AGP 9.3.1、`kotlin-stdlib:2.2.10` 对齐、Compose、Room、WorkManager、Media3、OkHttp、`sherpa-onnx` AAR。
  2. 写最小调试页完成 **5 项真机门禁实验**：
     - 实验 1：Opus/Ogg 24 kbps 编码（含 CSD）与解码输出采样率（确认 48 kHz 重采样路径），验证 AAC-LC 回退。
     - 实验 2：`MIC` / `VOICE_RECOGNITION` / `CAMCORDER` 在 1 米远场下各录 10 段对比 SenseVoice WER。
     - 实验 3：SenseVoice（`language="zh"`, `use_itn=true` vs `false`）在骁龙 8 至尊版上的 RTF（顺带评估 QNN NPU vs CPU 4 线程）与 `timestamps` 完整性。
     - 实验 4：`OfflineSpeakerDiarization`（pyannote + CAM++）vs 滑窗 CAM++ 在 10 段双人对话上的准确率对比。
     - 实验 5：真我 GT8 息屏双档功耗实测——8 小时高保真连续编码 vs 14 小时前端 Silero VAD + 2s 环形预缓冲省电监听（含 `WakeLock` 开 vs 关对比）、首字漏字率、温度与后台存活率。
- **退出门禁（DoD）**：落定 7 项“由实测决定的参数”，确认路线无需推翻。

### M1：全天录音、通知栏控制与跨块回放闭环（预计 3–4 天）

- **目标**：实现可靠的白天采集、五类即时封口、书签与 60s 跨块无缝回放。
- **任务**：
  1. 实现 `AudioCapture`（含 `AudioDeviceCallback`）、`LowPowerVadGate`（前端 Silero VAD + 2s 预缓冲）、`ChunkWriter`（Opus/Ogg + AAC 回退）、`RecordingService`（`microphone` FGS + `AudioRecordingCallback` 静音检测 + `AudioPlaybackCallback` 本机外放过滤 + 双档时段切换/睡眠静默）。
  2. 实现 Room `sessions` / `chunks` / `gaps` / `bookmarks` 表与崩溃重启未封口块清理。
  3. 实现通知栏 3 按钮（暂停/恢复、标记、停止）及首页主控 UI、权限校验（`RECORD_AUDIO` + `POST_NOTIFICATIONS`）。
  4. 实现 `AudioDecoderResampler`、`AudioSliceExtractor` 与 Media3 `MultiChunkAudioPlayer` 跨块无缝播放。
- **退出门禁（DoD）**：AC-01、AC-05、AC-06、AC-07、AC-15、AC-16（段/书签级）、AC-24、AC-25 全部通过设备测试。

### M2：Stage 1 端侧微批处理流水线（预计 4–5 天）

- **目标**：离线完成 VAD 切段、受保护空块清理、SenseVoice 转写、可靠性评分、声纹注册与说话人分离。
- **任务**：
  1. 实现 `ModelManager`（首次显式本地导入 / 手动下载，零静默联网）。
  2. 实现 `VadSegmenter`（`TAIL_OPEN` 挂起 + 跨块合并 + 30s 低能量切分 + `BOOKMARK`/`BOUNDARY` 保护删空块）。
  3. 实现 `Transcriber`、`ReliabilityScorer`（SNR + ≥3s 净语速 + 乱码检测 + 可选 Paraformer 复核）、`SpeakerTagger`（含多句注册质检页与无时间戳兜底）。
  4. 实现 `ProcessScheduler` + `AudioProcessWorker`（双队列、≤15 块/≤6 分钟微批 Checkpoint 续排、`mediaProcessing` FGS + `onTimeout()`）。
  5. 实现基础时间线页（含 Room `@Fts4` 本地原话直搜框）与对话详情页（句级点击跳转播放）。
- **退出门禁（DoD）**：AC-04、AC-08、AC-09、AC-10、AC-11、AC-12、AC-14（抓包零网络请求）、AC-20 通过测试。

### M3：百度云按需重转与 Stage 2 DeepSeek 复盘闭环（预计 3–4 天）

- **目标**：打通百度短语音极速版重转、DeepSeek 四项复盘与本地沟通画像。
- **任务**：
  1. 实现 `KeystoreCrypto`（AES-GCM）+ 加密 DataStore；实现设置页云端配置与“测试联通/测试鉴权”。
  2. 实现 `BaiduOAuthManager` + `BaiduShortAsrClient`（`pro_api/80001` & `server_api/1537`、>55s 切片、`3301/3302/3305` 处理、多轮次保真、日次数熔断）与可选 `OpenAiAsrClient`。
  3. 实现 `CloudRetranscribeUseCase`（二次确认弹窗 → 重转 → 原文/云端切换 → 对话标 `STALE` → 一键刷新复盘）。
  4. 实现 `ConversationGrouper`（`SEALED` 判定 + 按 `04:00` 分界计算 `logicalDate` + `SOLO_IDEA` 检测）、`PromptBuilder`（含书签注入与 `sceneTag`）、`MemoryRecallUseCase`（FTS4 召回 + DeepSeek 证据级「回忆查证」）、`LongConversationSplitter`、`SourceVerifier`（模糊匹配回填）、`LlmClient`、`ReviewWorker`、`ProfileStatsCalculator`。
  5. 实现复盘 4 子页签（没听懂置顶书签 / 每日报告 / 沟通画像 / 话题时间线）与书签专页。
- **退出门禁（DoD）**：MockWebServer 契约测试全过；真机端到端验证 AC-13、AC-17、AC-18、AC-19、AC-21、AC-22、AC-23。

### M4：隐私清理、Onboarding 精修与全天 8 小时验收（预计 2–3 天）

- **目标**：补齐物理删除、7 天过期、引导体验，完成真我 GT8 全工作日验收并打包正式侧载 APK。
- **任务**：
  1. 实现 `DeletionCoordinator`（按天/会话级联删；按对话删除共享边缘块静音覆写重封装）与 `ExpiryCleanupWorker`（7 天自动过期）。
  2. 完善 4 步 Onboarding 与 realme UI 7.0 后台放行检查清单。
  3. 跑完 AC-01 ~ AC-27 全量验收（重点：真我 GT8 真实工作日 8 小时录音 + 晚间充电自动出复盘 + 抓包验证无静默联网）。
  4. 构建 Release 侧载 APK（开启 R8 裁剪与 ProGuard 规则验证，仅打 `arm64-v8a`）。
- **退出门禁（DoD）**：AC-01 ~ AC-27 全部打勾，真实工作日连续使用 3 天无崩溃与丢录音。

---

## 6. 常用构建与真机调试命令速查（Windows）

```powershell
# 1. 运行 JVM 单元测试（不依赖真机）
.\gradlew.bat testDebugUnitTest

# 2. 构建 Debug / Release APK（仅 arm64-v8a）
.\gradlew.bat assembleDebug
.\gradlew.bat assembleRelease

# 3. 安装到真我 GT8（ADB 已连接）
adb install -r app\build\outputs\apk\debug\app-debug.apk

# 4. 核查前台服务与 WorkManager 状态
adb shell dumpsys activity services com.daytalk.app
adb shell dumpsys jobscheduler | findstr daytalk

# 5. 检查应用私有目录音频体积（不泄露内容）
adb shell run-as com.daytalk.app du -sh files/audio
```
