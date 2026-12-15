# DayTalk — 个人离线语音外脑（Local Voice Memory）

DayTalk 是一款 **离线优先、隐私自主、开箱即用** 的 Android 原生语音记忆与 AI 复盘工具（`Kotlin` + `Jetpack Compose` + `Room WAL / SQLite Bigram FTS4` + `sherpa-onnx QNN HTP` + `llama.cpp`）。

> **核心理念**：听见、记住、理清——后台低功耗收录全天对话与灵感，支持高通 Hexagon NPU / CPU 离线转写、GTCRN 远场降噪、Pyannote + CAM++ 多人声纹分离，以及「云端大模型优先 + 本地 4B/9B 离线保底」一键复盘，所有原声与文字默认保存在手机私有目录，随时可溯源、可检索、可物理抹除。

---

## 核心特性（`v0.10.2`）

| 模块 | 实现方案 |
|---|---|
| **视觉与交互** | 现代极简编辑风（`暖纸墨` 默认浅色 / `炭墨黑` / `森屿青`），首屏直出今日对话时间轴，紧凑收音舱 + 迷你 7 时段活跃条 + 清晰 4 Tab 标注底栏（`今日` / `复盘` / `记忆` / `设置`）与中央主录音/长按标重点键 |
| **智能声学前端** | `AudioSource.VOICE_RECOGNITION` + Silero VAD v6.2 日常监听（240ms 息屏批读 + 1s 预缓冲 + 会议连录切换）+ 通话/外放/回放智能避让 + 蓝牙麦防抢麦与僵尸全零麦自愈 + 纯 Kotlin RFC 7845 32 kbps `OggOpusWriter` + 外部录音导入/分享 |
| **全量一键下载离线 ASR** | **模型中心 10 个 ASR + 3 个 LLM 全部支持国内直连一键下载**（GTCRN 与 Pyannote 3.0 已内置 APK 免下载；其余走 ModelScope 与本仓库 Release 加速镜），支持 **高通 Hexagon QNN HTP NPU（SM8750 等实测可用） / CPU** 自由切换、单句 `Qwen3-ASR-1.7B` 本地精校与可选实时字幕 |
| **降噪、多人分离与本机认人** | **GTCRN 远场语音降噪器（内置 535 KB）** + **Pyannote 3.0（内置 1.5 MB）+ CAM++（28 MB）多人说话人分离**，自动标注「我 / 熟人 / 对话人」 + 个人术语同音词典 |
| **云端优先 + 本地保底 AI 复盘** | 内置 13 家 OpenAI 兼容云端模型预填（DeepSeek、OpenRouter、SiliconFlow、CommandCode、OpenCode Zen 等，API Key 加密存储），断网或未填 Key 自动无缝回退本机 `llama.cpp`（`Qwen3-4B` 日常疾速保底 / `Qwen3.5-9B` 插电智能双档，GBNF 强 JSON 约束，闲置 60s 自毁释内存） |
| **多进程、保活与备份** | 三大隔离进程（`:capture` / `:local_asr` / `:local_llm`）+ 快速抹除（删最近 5/15/30 分钟或整日）+ 原声留存自动清理 + 本地 ZIP 备份/恢复 + 仅 2 项运行时权限（`RECORD_AUDIO` + `POST_NOTIFICATIONS`） |

---

## 目录结构

```text
app/
├── libs/
│   └── sherpa-onnx-2.0.4-api.jar                  # sherpa-onnx 纯 Kotlin/Java API
└── src/
    ├── main/
    │   ├── assets/models/silero_vad.onnx          # 内置 Silero VAD v6.2 (2.1 MB)
    │   ├── cpp/daytalk_llama_jni.cpp              # llama.cpp JNI + 原生 GBNF 采样桥
    │   ├── jniLibs/arm64-v8a/
    │   │   ├── libdaytalk_llama.so                # llama.cpp arm64 原生库（支持 Qwen3.5 / Qwen3）
    │   │   ├── libsherpa-onnx-jni.so              # QNN 使能 sherpa-onnx JNI（重链接至 libdaytalk_ort.so）
    │   │   ├── libdaytalk_ort.so                  # 独立命名空间 ORT 1.28.2（与 VAD ORT 零冲突）
    │   │   └── libQnnHtp*.so / libQnnSystem.so    # 高通 Hexagon HTP V75/V79/V81 QNN 运行时
    │   └── java/com/daytalk/app/
    │       ├── audio/          # :capture 独立进程、Silero VAD、OggOpusWriter、蓝牙/外接麦路由、磁贴
    │       ├── asr/            # :local_asr、QNN NPU/CPU、GTCRN 降噪、Fun-ASR-Nano、Qwen3-ASR(0.6B/1.7B)、Pyannote+CAM++、同音词典
    │       ├── llm/            # :local_llm、llama.cpp JNI 桥、GBNF 约束、Qwen3.5-9B/4B/1.7B、可选云端双模
    │       ├── data/           # Room 13 张核心表 + SQLite Bigram FTS4 + history_bounds 触发器
    │       ├── core/           # KeepAliveHelper、PreferencesStore、Keystore、音频留存清理、ZIP 备份、隐私急刹
    │       └── ui/             # 光学玻璃主题、今天时间轴（含本地精校）、复盘简报、回忆检索、设置与模型中心
    └── test/                   # 纯 JVM 单元测试（全绿）
docs/                           # 产品规划、架构设计、交互原型 HTML
```

---

## 本地构建与测试

### 环境要求
- **JDK 21**、**Gradle 9.8.0**、**AGP 9.3.1**、**Android SDK 36**（`minSdk 29` / `targetSdk 36`，`arm64-v8a`）
- 在项目根目录创建 `local.properties` 指定本地 Android SDK 路径：
  ```properties
  sdk.dir=/path/to/android-sdk
  ```

### 构建与单元测试
```bash
gradle :app:testDebugUnitTest :app:assembleDebug
```

### 离线模型放置路径（应用内断点下载 / SAF 导入 / ADB 侧载）
模型文件存放在应用私有不可云备份目录 `/data/user/0/com.daytalk.app/no_backup/`：

- **NPU 省电转写**：`no_backup/asr-models/sensevoice-qnn-30s/{libmodel.so, tokens.txt}`（首次运行自动在端侧生成 `sensevoice_<SoC>.bin` 上下文缓存）
- **粤语/多方言转写**：`no_backup/asr-models/funasr-nano-int8/{encoder_adaptor.int8.onnx, embedding.int8.onnx, llm.int8.onnx, Qwen3-0.6B/*}`
- **语义高精度 / 单句精校**：`no_backup/asr-models/qwen3-asr-0.6b/` 与 `no_backup/asr-models/qwen3-asr-1.7b/`
- **轻量 CPU 备选**：`no_backup/asr-models/sensevoice-cpu/{model.int8.onnx, tokens.txt}`
- **远场降噪 / 多人分离 / 声纹认人**：`gtcrn-denoiser/gtcrn_simple.onnx`、`pyannote-seg-3.0/model.int8.onnx`、`voiceprint-campplus/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`
- **实时流式字幕**：`no_backup/asr-models/x-asr-480ms-punct/`
- **本机复盘大模型**：`no_backup/llm-models/` 下放置 `qwen3.5-9b-q4_k_m.gguf`（16 GB）、`qwen3-4b-instruct-q4_k_m.gguf`（12 GB）或 `qwen3-1.7b-instruct-q4_k_m.gguf`（6–8 GB）

---

## 开源组件许可说明

本项目所集成的推理框架与推荐端侧模型均采用商业友好许可（Apache-2.0 / MIT）：
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) — Apache-2.0
- [llama.cpp](https://github.com/ggml-org/llama.cpp) — MIT
- [Silero VAD](https://github.com/snakers4/silero-vad) / [GTCRN](https://github.com/Xiaobin-Rong/gtcrn) / [Pyannote](https://github.com/pyannote/pyannote-audio) — MIT
- [Qwen3.5 / Qwen3 / Qwen3-ASR / Fun-ASR-Nano](https://github.com/QwenLM) — Apache-2.0
- [X-ASR](https://github.com/Gilgamesh-J/X-ASR) / [3D-Speaker CAM++](https://github.com/modelscope/3D-Speaker) — Apache-2.0

---

## 设计与规划文档

详见 [`docs/`](docs/) 目录（含需求验收标准、架构设计、端侧模型选型及离线可点击 HTML 交互原型）。
