# DayTalk — 100% 本地离线 24 小时人生档案馆（AI 时代的伴随 · 复盘 · 成长）

DayTalk 是一款 **100% 本机离线、零静默联网、全程可飞行模式运行** 的 Android 原生 24 小时语音记忆与 AI 复盘应用（`Kotlin` + `Jetpack Compose` + `Room WAL / SQLite Bigram FTS4` + `sherpa-onnx QNN HTP` + `llama.cpp`）。

> **核心理念**：把全天对话、灵感与承诺安全留在你的手机私有目录中——前端低功耗人声监听、高通 Hexagon NPU / CPU 自由切换多档离线转写、GTCRN 远场降噪、Pyannote + CAM++ 多人说话人分离、本机大模型结构化复盘，所有数据 0 离机。

---

## 核心特性（`v0.10.0`）

| 模块 | 实现方案 |
|---|---|
| **视觉与交互** | Jetpack Compose Material 3 液态玻璃光学美学（钛灰光学 / 曜石青光 / 纯净浅白）+ 5×7 点阵数据仪表 + 4 Tab 极简架构（`今天` / `复盘` / `回忆` / `我的`） |
| **24h 声学前端** | `AudioSource.VOICE_RECOGNITION` + Silero VAD v6.2 省电监听档（240ms 息屏批读 + 1s 预缓冲 + 专注会议连录切换）+ 蓝牙/外接麦自动切换 + 纯 Kotlin RFC 7845 32 kbps `OggOpusWriter`（`OggCrashGuard` 24h AAC 熔断）+ 外部录音导入/分享 |
| **高通 NPU / CPU 可切换离线 ASR** | **默认高通 Hexagon QNN HTP NPU（V75/V79/V81）**：内置 QNN 运行时与 `libdaytalk_ort.so` 符号隔离（与 Silero VAD 的 `libonnxruntime.so` 零冲突），支持在设置中一键切换 **高通 NPU 优先（默认） / 纯 CPU 模式**，NPU 不可用时自动回退 CPU<br>**两级精度/功耗日常档位**：① 省电 NPU 档（`SenseVoice QNN 30s` / CPU 回退）② 粤语与多方言强化档（`Fun-ASR-Nano int8`，覆盖粤语与 7 大方言 + 原生热词）③ 语义高精度档（`Qwen3-ASR-0.6B int8`）<br>**时间轴单句深度精校**：点击任意原话一键触发 **「✨ 本地精校 (`Qwen3-ASR-1.7B int8`)」**，零流量重转并保留原文对照<br>**实时流式字幕（可选）**：`x-asr-480ms-punct`（带标点双语流式 Zipformer2 int8，兼容回退旧版 Zipformer） |
| **降噪、多人分离与本机认人** | **GTCRN 远场语音降噪器（535 KB）**：串联在离线转写前端，过滤街边/咖啡馆/空调底噪（默认开，可在设置开关）<br>**Pyannote 3.0（1.5 MB）+ CAM++（28 MB）多人说话人分离**：内置 3s 窗单人快速预检（单人自语直接跳过省电），多人会议自动切分发言轮次并联合熟人声纹库标注「我 / 熟人 / 对话人 A/B」<br>**个人术语词典**：0.4ms 多音字拼音同音 + 英文/嵌入式术语别名纠错（如 `杰米尼=>Gemini`） |
| **本机 AI 复盘大脑（GGUF + GBNF）** | 原生交叉编译 `libdaytalk_llama.so`（`llama.cpp` ARM64 `armv8.2-a+dotprod+fp16`，16 KB 页对齐 + `LLAMA_LOAD_MODE_NONE` + `Q8_0` KV Cache + Flash Attention）+ 原生 GBNF 强 JSON 约束，三档可选：**满血 16 GB (`Qwen3.5-9B Q4_K_M`，GT8 实测峰值 RSS ~5.66 GiB)** / **均衡 12 GB (`Qwen3-4B`)** / **轻量 8 GB (`Qwen3-1.7B`)**，闲置 60s 自毁归还 100% 内存；另支持可选云端大模型与云端精校（默认全关） |
| **多进程、保活与备份** | 三大隔离进程（`:capture` / `:local_asr` / `:local_llm`）+ 隐私急刹一键物理抹除 + 原声保留周期自动清理 + 本地 ZIP 一键备份/恢复（不含密钥）+ 仅 2 项运行时权限（`RECORD_AUDIO` + `POST_NOTIFICATIONS`） |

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
