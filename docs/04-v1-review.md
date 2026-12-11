# 04 V1 评审记录与 V2 修订清单

评审日期：2026-12-11。评审对象：`01-research.md`、`02-requirements.md`、`03-design.md`（v1）及已有百度语音识别资产核查。

---

## 一、P0 级硬伤（不修正会导致核心功能失败、崩溃或严重违反验收标准）

| # | 问题与遗漏 | V1 现状 | 风险 / 后果 | V2 解决方案 |
| --- | --- | --- | --- | --- |
| P0-1 | **云端重转协议与百度现有 API 冲突** | `03-design` 写死 OpenAI 兼容 `/audio/transcriptions` 上传 WAV；`01-research` 未纳入已验证可用的百度 `AppID=<YOUR_APP_ID>` | 无法复用现有免费的百度短语音极速版（`pro_api`, `dev_pid=80001`），且可能误购不互通的「语音识别大模型」资源包 | 新增 `CloudAsrClient` 双适配器，默认 `BaiduShortAsrClient`（OAuth 2.0 30 天缓存 + RAW 16k PCM POST + >55s 自动切片 + 日调用上限熔断 + 3301/3302/3305 分级处理），保留可选 `OpenAiAsrClient` |
| P0-2 | **WorkManager 10 分钟硬上限 + 手动触发与充电约束冲突** | `ProcessWorker` 单次跑完 1–7 步且绑定 `requiresCharging`，同时承担手动触发与自动处理 | 3–5 小时全天音频端侧转写必触发 10 分钟超时强杀；不插电时点“手动处理”根本不运行；Android 15/16 使用 `mediaProcessing` FGS 未处理 `onTimeout()` 会触发崩溃 | 改为**双队列 + 微批 Checkpoint 续跑**（每批 ≤15 块或 ≤6 分钟，每块落库续排）；手动队列不加 `requiresCharging`，前台触发挂 `mediaProcessing` FGS 并实现 `onTimeout()` 降级 |
| P0-3 | **边录边处理引发“对话提前封口 + 日报反复烧 Token”** | 允许录音中跑 `ProcessWorker`，却在同一任务内串联第 6 步归并对话和第 7 步生成日报 | 白天临时充电时，正在进行的对话被切碎送大模型，当日报告被提前生成或每 30 分钟重复消耗 Token | 严格解耦 **Stage 1（增量音频处理 + VAD `TAIL_OPEN` 挂起）** 与 **Stage 2（仅对后续 ≥180s 无语音或会话已结束的 `SEALED` 对话调 LLM；日报仅在无进行中会话/晚间设定点/手动触发生成）** |
| P0-4 | **Opus 48 kHz 解码采样率陷阱 & 暂停/静音不封口导致时间轴撕裂** | 仅写“解码成 16 kHz float PCM”，未处理 Opus 解码默认输出 **48 kHz**；暂停和系统静音只停写不封口当前块 | 48 kHz 直接喂 16 kHz VAD/SenseVoice 导致 3 倍慢放全量误识；单块内夹带静音/暂停跳变导致书签和缺口时间全偏移 | `AudioDecoderResampler` 强制读取真实 `KEY_SAMPLE_RATE` 并抗混叠重采样回 16 kHz；满 30s / 暂停 / 系统静音 / 停止 / 设备切换**五类事件全部即时封口**，并用样本数精确记 `durationMs` |
| P0-5 | **VAD 删除空块误删用户书签与边界 1.5s 缓冲** | 第 8 步无条件删除 `hasSpeech == false` 的音频块 | 对方远场小声说话时用户点“标记”，一旦 VAD 漏检则刚标记的 60 秒音频被直接删掉，连云端重转机会都失去；跨块边缘语音丢失前后 1.5s 缓冲 | 删空块前增加双保护：`protectedReason = BOOKMARK`（与任意书签重叠永不因 VAD 删除）与 `BOUNDARY`（为相邻块边缘 <2s 语音保留 1.5s 上下文） |

---

## 二、P1 级重要逻辑、模型与数据缺陷

| # | 问题与遗漏 | V1 现状 | V2 解决方案 |
| --- | --- | --- | --- |
| P1-1 | **用户“标记（Bookmark）”完全未接入大模型复盘** | 用户辛苦在交谈中点的“标记”，V1 没传给大模型，也没和没听懂清单联动 | 将对话内的 `bookmarks`（含备注）显式标注注入对应 `[段号]` 发给 DeepSeek，在没听懂清单置顶；低可靠标记段保留入口并提示先云端重转 |
| P1-2 | **云端重转后与说话人/复盘的闭环断裂** | 仅存 `segments.cloudText`，重转结果不更新 `turns`、也不触发原本被跳过的对话复盘 | 统一消费 `effectiveText = cloudText ?: text`，多说话人段支持按轮次切片重转保真；重转后标对话为 `STALE` 供一键刷新复盘（不静默扣费） |
| P1-3 | **说话人分离盲滑窗抖动 + 缺少无时间戳回退路径** | 固定 1.5s 滑窗易在轮次交替处抖动；若 SenseVoice `use_itn=true` 导致 `timestamps` 缺失，token 归属直接失效 | 优先采用 `sherpa-onnx` 内置 `OfflineSpeakerDiarization`（pyannote + CAM++），备选滑窗加 3 窗中值滤波与滞回双阈值；补齐无时间戳的段级回退与 15–20s 多句声纹注册质量校验 |
| P1-4 | **60 秒书签 & 跨块语音段的多文件回放缺失** | 音频块 30s 一个，60s 书签必跨 2–3 个文件，但 V1 未设计跨块拼接回放与切片 | 新增统一 `AudioSliceExtractor` 与 Media3 `ConcatenatingMediaSource` 虚拟时间轴播放器，同时服务段回听、60s 书签回听、句级 seek 与百度重转提取 |
| P1-5 | **AC-26 物理删除与共享 30s 音频块冲突 + Schema 缺口** | 多个段共享一个 30s chunk 时删单段无法安全删文件；`bookmarks` 缺 `sessionId`；每日 200 万 token 上限无持久化表；跨午夜归属未定义 | 按天/会话级联物理删除；按对话删除时独立块直删、共享边缘块静音覆写重封装；补齐外键、`localDate` 及 `daily_usage` 持久化熔断表 |
| P1-6 | **LLM 严格子串校验过脆 + 长对话硬切 + 截断未处理** | 大模型轻度顺滑口语即被精确子串校验误丢弃；6 万字硬切丢上下文；未处理 `finish_reason=length` | 升级为“去标点子串 OR 相似度 ≥0.85”并回填精确原文；长对话按停顿切分并保留 800 字 overlap；检测 `finish_reason=length` 缩窗重试；默认推荐非推理模型 `deepseek-chat` |
| P1-7 | **可靠性评分误杀正常短句 & 多语言乱码漏检** | `< 1 字/秒` 对“好/收到/嗯”等短句全量误报不可靠；SenseVoice 未锁定 `zh` 易将噪声误识为日/韩文 | 仅对净人声 ≥3 秒段应用语速下限；新增 CTC 重复与非预期语种字符检测；SenseVoice 默认设 `language="zh"` |
| P1-8 | **AC-14 零网络承诺与首次模型自动下载矛盾** | AC-14 要求零网络请求，同时设计允许首次使用下载 229 MB 模型 | 明确模型获取必须由用户显式点击“本地导入”或“点击下载”，严禁启动自动联网 |

---

## 三、P2 级平台细节与文档一致性修正

1. **三份文档口径统一**：`01-research.md` 仍写“豆包 2.1 lite 待核实”与开放问题问大模型/云转写用哪家，而 `02-requirements.md` 已确认 DeepSeek；V2 三份文档已全部统一为 **DeepSeek + 百度短语音极速版（`AppID=<YOUR_APP_ID>`）**。
2. **Android 13–16 权限与音频硬件补全**：补上 `POST_NOTIFICATIONS`（否则通知栏按钮不可见，违反 AC-01/AC-24）、`FOREGROUND_SERVICE_MEDIA_PROCESSING`、`AudioDeviceCallback` 蓝牙/USB 麦热切换恢复；把 `PARTIAL_WAKE_LOCK` 开关与 `MIC`/`VOICE_RECOGNITION`/`CAMCORDER` 远场对比纳入里程碑 1 真机实测。
3. **AC-19 单声道“打断次数”口径落定**：明确单声道无重叠语音分离，以 `OTHER → ME` 切换间隔 `< 300 ms` 且前句无句末标点作为可复现估算口径。
4. **修正 `sherpa-onnx` 依赖坐标拼写错误**：V1 写成 `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.6`（groupId 多写了 `.sherpa-onnx`），V2 修正为 `com.github.k2-fsa:sherpa-onnx:<release-tag>`，并推荐直接从 GitHub Releases 放预编译 `.aar` 到 `app/libs/`。
5. **合规与密钥安全**：明确百度现有凭证仅保存在服务器个人私有配置，**绝不写入本项目文档或 Git**，App 内统一由设置页录入并通过 Android Keystore AES-GCM 加密落盘。
