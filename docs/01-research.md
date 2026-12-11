# 01 调研：DayTalk — 24 小时人生档案馆（Lifelog）+ AI 复盘（v2）

调研日期：2026-12-10（v2 24h Lifelog 定位更新：2026-12-11）。状态：已确认（**24 小时人生档案馆**；双档自适应采集 + 端侧主转写 + 百度短语音极速版按需精校 + DeepSeek 复盘与证据级回忆查证）。

## 本调研要支撑的决定

选定“24 小时双档收音 → 端侧转写 + 云端按需精校 → 每日人生复盘 + 证据级回忆查证”的技术路线，使第一版能在真我 GT8 上稳定撑满 24 小时工作、生活与独处灵感记录，产出没听懂错题本、每日人生复盘、自我与沟通画像、话题时间线及跨天回忆查证；并吸收开源项目 [0xCoach/TaoSheng（涛声）](https://github.com/0xCoach/TaoSheng) 的低功耗工程优点，同时走出独立产品灵魂（详见 [07 差异化战略](07-differentiation-vs-taosheng.md)）。

## 用户已确认的方向

| 问题 | 选择 |
| --- | --- |
| 产品定位 | **24 小时人生档案馆（Lifelog）**：覆盖工作对话、生活社交与独处自言自语灵感 |
| 录音方式 | **双档自适应 24h 采集**：白天/重要场景用 30s 连续块防漏录；夜间/低活跃时段可切前端 Silero VAD + 2s 环形预缓冲省电监听（支持本机外放屏蔽与可选睡眠静默时段） |
| 每日时间边界 | 支持自定义“每日分界点”（默认凌晨 `04:00`），深夜对话与灵感自然归入同一逻辑日 |
| 转写位置 | 混合：端侧为主（sherpa-onnx + SenseVoice），疑难/标记片段按需上传云端精校 |
| 云端重转引擎 | **百度短语音识别极速版**（已有 `AppID=<YOUR_APP_ID>`，2026-12-11 实测可用，优先走免费额度）；可选切标准版或 OpenAI 兼容接口 |
| 复盘与回忆查证 | **DeepSeek**（OpenAI 兼容接口，只传文字不传音频）+ 本地 Room `@Fts4` 原话直搜与证据级「回忆查证」 |
| 核心产出 | 没听懂错题本、每日人生复盘（工作/生活/灵感/承诺）、沟通与自我画像、话题时间线、跨天回忆查证 |
| 音频保留期 | 7 天自动过期删除音频文件，文字、事件、复盘与检索索引永久保留 |
| 设备 | 真我 GT8：骁龙 8 至尊版，7000mAh，Android 16 + realme UI 7.0（[官网](https://www.realme.com/cn/realme-gt-8)） |

## 术语

- **前台服务（FGS）**：用户可见的后台任务，通知栏常驻。持续录音只能用 `microphone` 类型前台服务。
- **VAD（人声活动检测）**：判断音频里有没有人说话，用来自动切段、丢弃纯静音块。
- **ASR（语音识别）**：把录音转成文字，也叫转写。
- **说话人分离 / 声纹识别**：区分一段录音里“我 / 对方”谁在说话，是沟通画像时长占比的前提。
- **可靠性评分**：因 sherpa-onnx 不输出词级置信度，综合信噪比、净语速、乱码/异常语种和可选双模型差异得出的可信度指标。
- **端侧 / 云端**：在手机本地算 / 把数据发到服务商的服务器算。
- **Opus**：高压缩比音频编码，16 kHz 单声道 24 kbps 约 10.8 MB/小时；注意 Opus 解码默认输出 48 kHz，送端侧模型前必须重采样回 16 kHz。
- **Token**：大模型计费的文字单位，中文通常约 1 个字对应 1 个 token。

## 硬约束（已核实）

| 约束 | 事实 | 影响 |
| --- | --- | --- |
| 后台录音 FGS | 必须用 `FOREGROUND_SERVICE_TYPE_MICROPHONE`；Android 12+ 必须在可见界面内启动；Android 14+ 需声明 `FOREGROUND_SERVICE_MICROPHONE` | 通知栏常驻；每天需手动在首页点一次开始 |
| 通知权限 | Android 13+ 必须动态申请 `POST_NOTIFICATIONS` | 未授权时常驻通知及“暂停/标记/停止”按钮不可见，启动录音前须强制校验 |
| 开机自启 | Android 14/15 起禁止开机广播启动麦克风前台服务 | 手机重启后不能自动恢复录音 |
| 后台处理时长上限 | 普通 `WorkManager` 单次运行上限 **10 分钟**；Android 15/16 对 `dataSync` / `mediaProcessing` 前台服务有 **24 小时累计 6 小时上限**，超时触发 `Service.onTimeout()` 未及时 `stopSelf()` 会直接崩溃 | 端侧批量转写（3–5 小时音频可能需 30–90 分钟）必须设计为**微批可断点续跑**，且若使用 `mediaProcessing` FGS 必须实现 `onTimeout()` 安全退回 |
| 通话与线上会议 | `VOICE_CALL` 仅限系统应用；高优先级应用占麦时本应用被静音（`isClientSilenced()`） | 电话和手机语音/视频会议录不到；静音开始时必须封口当前音频块以防时间轴漂移 |
| 拾音与音频源 | 手机麦近场清晰、远场衰减；`VOICE_RECOGNITION` 常关闭硬件 AGC，远场可能音量偏小 | 真机必须对比 `MIC`、`VOICE_RECOGNITION`、`CAMCORDER` 的远场 WER；支持蓝牙/USB 外接麦热切换 |
| Opus 编解码特性 | Android `MediaCodec(audio/opus) + MediaMuxer(MUXER_OUTPUT_OGG)` 需正确处理 `csd-0`/`csd-1`，部分机型编码偏好 48 kHz，且 Opus 解码器通常输出 **48 kHz** | 解码端必须读取真实 `sampleRate` 并显式重采样至 16 kHz 单声道 Float32；异常时回退 AAC-LC/M4A |
| 厂商后台策略 | realme UI 需手动放行：后台锁定、关闭速冻、允许自启、允许后台行为 | 首次使用引导设置；仍需 8 小时真机实测验证 |
| 隐私与合规 | 办公室、会议室通常属私密空间，未经同意录制有隐私风险（民法典 1032、1033 条） | 录音状态常驻可见、一键暂停和物理删除、音频仅存私有目录且 7 天自动过期、无导出/分享 |

## 方案对比

### 转写与云端重转

| 方案 | 协议 / 模型 | 费用估算 | 优点 | 代价与限制 | 角色 |
| --- | --- | --- | --- | --- | --- |
| 端侧 sherpa-onnx + SenseVoice | 本地 ONNX（int8，约 229 MB） | ¥0 | 音频不出手机，离线可用，带 ITN 标点 | 远场准确率待实测；需充电分批处理 | **主力转写** |
| **百度短语音识别极速版（已验证）** | REST `https://vop.baidu.com/pro_api`，`dev_pid=80001`，OAuth 2.0 + RAW 16k PCM | **实名免费额度 5 万次（永久有效）**；超额后付费 4.2 元/千次（资源包 3 元/千次） | **现有 `AppID=<YOUR_APP_ID>` 已开通且 2026-12-11 实测可用**；中文普通话专有 GPU，速度快自带标点；按需重转月成本约 **¥0** | **单次上限 60 秒**；需 OAuth token 缓存（30 天有效）；不支持字级时间戳；非 OpenAI 格式 | **默认云端重转** |
| 百度短语音识别标准版（已验证） | REST `https://vop.baidu.com/server_api`，`dev_pid=1537`（普通话）/ `1737`（英语）/ `1637`（粤语） | 实名免费额度 5 万次；超额后付费 3.4 元/千次 | 同一 `AppID=<YOUR_APP_ID>` 已开通且实测可用；支持英语/方言 | 单次上限 60 秒；普通话精度略低于极速版 | **备选（英文/方言重转）** |
| 百度实时语音识别（已验证） | WSS `wss://vop.baidu.com/realtime_asr`，`dev_pid=15372` | 实名免费额度 10 小时；超额约 1.8–3 元/小时 | 同一 `AppID=<YOUR_APP_ID>` 已开通且实测可用；无 60 秒限制 | 流式协议较重；`START` 帧 `data` 必须同时携带 `appid`+`appkey`+`access_token` | **预留（长段/全云端退路）** |
| 百度语音识别大模型（一句话/实时大模型） | `aip.baidubce.com/.../publiccloudspeech/v1/...` | 3 万次资源包 ¥27.90（千次 ¥0.93） | 新一代大模型抗噪/方言更强，单价更低 | **与现有 `vop.baidu.com` 产品线及资源包不互通**；现有凭证直调 WS 报 `-3004/-3008` | **暂不采购**（仅在免费额度耗尽或需重度云转写时再评估迁移） |
| 火山引擎 录音文件识别 2.0 | 异步文件识别 API | 0.8 元/小时（全天 8h×22d 约 ¥141/月） | 长文件高精度，适合推翻端侧路线时兜底 | 音频全量上传；需额外开通账号 | 全云端备选 |
| 阿里云 录音文件识别 | 异步文件识别 API | 2.5 元/小时（约 ¥440/月） | 成熟稳定 | 价格高，音频全量上传 | 放弃 |

> **百度现有凭证核实结论（2026-12-11）**：
> - 凭证仅存放在用户本地环境或通过 App 内 Android Keystore AES-GCM 加密录入，严禁写入 Git 或公开文档。
> - OAuth `scope` 包含 `brain_speech_realtime`、`brain_enhanced_asr`、`audio_voice_assistant_get`，三路接口均已实测返回 `err_no=0`。
> - **重要**：不要在百度控制台误购「语音识别大模型」资源包去抵扣旧接口；也不要把密钥提交进 Git 或文档，App 内统一通过 Keystore 加密存储。

### 端侧模型候选

| 模型 | 体积 | 语言 / 用途 | 备注 |
| --- | --- | --- | --- |
| SenseVoice int8（2025-09-09） | 约 229 MB | 中/英/日/韩/粤（建议默认锁定 `zh` 防乱码） | 非自回归，速度快，自带 ITN 标点；需用户显式触发下载或本地导入；实测需核对 `use_itn=true` 下时间戳是否完整 |
| Paraformer 中文 int8 | 约 60–220 MB（视版本） | 中文 | 可作为低可靠性交叉校验的第二模型 |
| silero VAD | 约 0.6 MB | 人声检测 | 随 APK 打包 |
| 3D-Speaker CAM++（`3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`） | 约 28 MB | 中文 16 kHz 声纹提取 | 随 APK 或首次导入；可配合 pyannote 分割做离线说话人分离 |
| pyannote-segmentation-3-0（可选） | 约 6 MB | 说话人边界切分 | 搭配 `sherpa-onnx` 内置 `OfflineSpeakerDiarization` 比固定 1.5s 盲滑窗更准 |

### 分析模型

- **云端大模型（已确认：DeepSeek，OpenAI 兼容）**：只上传转写文字和用户标记，不上传音频。按每天 6–10 万字估算，输入+输出合计约 10–15 万 token/天，DeepSeek 费用约 ¥0.1–0.3/天（约 ¥3–10/月）。
- **端侧小模型（放弃用于 v1/v2）**：Qwen3-0.6B 约 586 MB，长对话推理质量不足。

### 客户端技术栈

原生 Kotlin + Jetpack Compose，只构建 `arm64-v8a`。工具链统一指向 `E:\personal\devtools`（JDK 21、Android SDK 34–37、Gradle 9.8.0），通过 `local.properties` 配置，项目内不放工具链。

## 推荐方案（v2 · 24 小时人生档案馆）

1. **双档自适应 24h 采集**：前台服务 + `AudioRecord`（16 kHz 单声道）→ 白天/重要会议采用「高保真防漏档」（Opus/Ogg 30 秒连续封口）；夜间/独处可切换「省电监听档」（前端 Silero VAD + 2 秒 PCM 环形预缓冲，有人声才唤醒编码写盘）；支持本机扬声器外放自动暂停（`AudioPlaybackCallback`）与可选睡眠静默时段。
2. **增量处理（Stage 1）**：微批可断点续跑，解码并强制重采样到 16 kHz Float32 → `silero_vad`（保护书签重叠块与边界缓冲，挂起尾部未闭合语音）→ `SenseVoice`（默认 `zh`，M0 评估骁龙 8 至尊版 QNN NPU 加速）→ 改良可靠性评分 → 说话人分离与本人声纹匹配 → 写入 SQLite `@Fts4` 全文索引。
3. **封口、复盘与回忆查证（Stage 2）**：事件单元按 `logicalDate`（默认 `04:00` 分界）归属，仅在后续 ≥180 秒无语音或会话结束时封口，携带用户书签送入 DeepSeek 生成工作/生活/灵感分类摘要、承诺与没听懂错题本；跨天提问先用 FTS4 召回真实原话再由 DeepSeek 生成严格带出处锚点的「回忆查证」回答。
4. **云端按需精校**：默认对接已有可用的**百度短语音极速版（`pro_api`, `dev_pid=80001`）**，按需确认后直传 16 kHz PCM（超 55 秒自动切片），重转后可刷新所属事件复盘。

## 什么会推翻这个推荐

- 24 小时双档组合（高保真 10h + 省电监听 14h）耗电超过 35%，或服务频繁被 realme UI 杀掉 → 全天改用前端 Silero VAD 省电监听档，或引入自研 `reGlasses` 智能眼镜/独立录音硬件分担拾音。
- 真实会议场景端侧转写远场错误率过高（>20%）→ 改为默认用百度极速版/实时版或火山引擎 2.0 云端转写。
- 手机放桌面/口袋时 1 米外对方语音普遍录不清 → 增加蓝牙领夹麦/USB-C 麦克风支持或后续接入 `reGlasses` 眼镜拾音。
- 百度免费额度耗尽且云端重转频次大增 → 迁移至百度「语音识别大模型-一句话识别大模型」（¥0.93/千次）或火山引擎 2.0。

## 待验证（开发前/里程碑 1 必须真机实测）

1. 真我 GT8 上双档功耗对比：高保真 30s 连续编码（8h）vs 前端 Silero VAD + 2s 预缓冲省电监听（14h）的耗电（含 `PARTIAL_WAKE_LOCK` 开 vs 关）、首字漏字率、机身温度与后台存活率。
2. `MediaCodec(audio/opus) + MediaMuxer(MUXER_OUTPUT_OGG)` 在真我 GT8 上 16 kHz 编码与解码采样率（是否输出 48 kHz）验证。
3. 音频源 `MIC` / `VOICE_RECOGNITION` / `CAMCORDER` 在 1 米外远场录音下的 WER 对比。
4. SenseVoice（`use_itn=true`、`language="zh"`）在骁龙 8 至尊版上的 RTF（对比 QNN NPU vs CPU 4 线程）及 `timestamps` 完整性。
5. 说话人分离方案对比：`OfflineSpeakerDiarization`（pyannote + CAM++）vs 滑窗 CAM++ 在 10 段真实双人对话上的准确率。

## 开放问题（仅剩确认项）

1. 百度控制台核对 `AppID=<YOUR_APP_ID>` 当前免费额度剩余量，以及是否关闭了“免费额度用尽自动转按量后付费”（防止意外扣费）。
2. 默认阈值是否合适：24h 双档耗电 ≤ 35%、远场 WER ≤ 20%、说话人准确率 ≥ 80%、默认每日分界点 `04:00`。
3. （已确认）夜间睡觉默认开启 **「省电监听档（前端 Silero VAD + 2s 预缓冲，有人声/梦话才录）」**；睡眠静默停录时段作为设置页可选项保留。

## 来源

- 前台服务后台启动限制：https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- 前台服务类型与权限（Android 14）：https://developer.android.com/about/versions/14/changes/fgs-types-required
- Android 15 行为变更（开机广播限制、FGS 6 小时超时）：https://developer.android.com/about/versions/15/behavior-changes-15
- Android 16 后台任务与 FGS 变更：https://developer.android.com/develop/background-work/services/fgs/changes
- 通话音频源权限：https://developer.android.com/reference/android/media/MediaRecorder.AudioSource
- 麦克风共享与静音：https://developer.android.com/guide/topics/media/sharing-audio-input
- realme UI 后台运行设置：https://support.oppo.com/cn/answer/?aid=2088176
- 百度短语音识别极速版 API：https://ai.baidu.com/ai-doc/SPEECH/Jlbxdezuf
- 百度实时语音识别 WebSocket API：https://ai.baidu.com/ai-doc/SPEECH/jlbxejt2i
- 百度语音识别大模型接口与计费：https://console.bce.baidu.com/ai-engine/speech/purchaseAll/index
- 火山引擎语音模型价格：https://docs.volcengine.com/docs/6561/1359370
- 阿里云智能语音交互计费：https://help.aliyun.com/document_detail/207373.htm
- sherpa-onnx 文档与 Android 集成：https://k2-fsa.github.io/sherpa/onnx/
- SenseVoice int8 模型：https://modelscope.cn/models/poloniumrock/SenseVoiceSmallOnnx
- 隐私与录音合法性（律师解读）：http://www.sina.cn/news/detail/5317293249662988.html
