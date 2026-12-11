# DayTalk — 100% 本地离线 24 小时人生档案馆（AI 时代的伴随 · 复盘 · 成长）

DayTalk 是一款 **100% 本机离线、零静默联网、全程可飞行模式运行** 的 Android 原生 24 小时语音记忆与 AI 复盘应用（`Kotlin` + `Jetpack Compose` + `Room WAL / SQLite Bigram FTS4` + `sherpa-onnx` + `llama.cpp`）。

> **核心理念**：把全天对话、灵感与承诺安全留在你的手机私有目录中——前端低功耗人声监听、端侧 2026 双引擎语音转写、本机大模型结构化复盘，所有数据 0 离机。

---

## 核心特性（`v0.9.0-keepalive`）

| 模块 | 实现方案 |
|---|---|
| **视觉与交互** | Jetpack Compose Material 3 液态玻璃美学 + 5×7 点阵数据仪表 + 三套主题（暖琥珀暗黑 / 极光青柠 / 瓷白撞色）+ 4 Tab 极简信息架构（`今天` / `复盘` / `回忆` / `我的`） |
| **24h 声学前端** | `AudioSource.VOICE_RECOGNITION` + Silero VAD v6.2 省电监听档（240ms 息屏批读 + 1s 无装箱预缓冲 + 专注会议连录切换）+ 纯 Kotlin RFC 7845 32 kbps `OggOpusWriter`（`OggCrashGuard` 24h AAC 熔断）+ `-20 dBFS` 自适应 RMS 归一化与 `tanh` 软限幅 |
| **双引擎本地 ASR（Apache-2.0）** | **引擎 A（实时字幕）**：`x-asr-480ms-punct`（2026.06 带标点双语流式 Zipformer2 int8，自动回退旧版 Zipformer）<br>**引擎 B（高精度定稿）**：`Qwen3-ASR-0.6B`（2026.03 int8，支持原生个人热词注入 + `SenseVoice-Small` 轻量回退）+ 能量语音门限 + 自回归复读幻觉拦截 + 0.4ms 拼音同音个人词典 |
| **本机 AI 复盘大脑（Apache-2.0 / MIT）** | 原生交叉编译 `libdaytalk_llama.so`（`llama.cpp` ARM64 `armv8.2-a+dotprod+fp16`，16 KB 页对齐 + `LLAMA_LOAD_MODE_NONE` + `Q8_0` KV Cache + Flash Attention）+ 原生 GBNF 强 JSON 约束，按设备 RAM 自动分级运行 `Qwen3-4B` / `Qwen3-1.7B`，闲置自动杀进程归还 100% 内存 |
| **多进程与 24h 常驻架构** | 三大隔离进程：`:capture`（独立采集前台服务，UI 被回收/划掉不断录 + 30s 心跳与断录缺口补记）、`:local_asr`（离线转写后自动释放内存）、`:local_llm`（复盘后自动归零内存）+ 防误划多任务隐藏保护 (`setExcludeFromRecents`) + 国产 ROM 保活体检向导 + 下拉控制中心快捷磁贴 (`DayTalkTileService`) + 合规开机恢复提醒 (`BootRecoveryReceiver`) |
| **隐私与合规** | 仅 2 项运行时权限（`RECORD_AUDIO` + `POST_NOTIFICATIONS`）、`allowBackup=false`、0 静默上传、纯本机 SQLite Bigram FTS4 全文检索、一键导出单日 Markdown 日记 |

---

## 目录结构

```text
app/
├── libs/
│   └── sherpa-onnx-static-link-onnxruntime-2.0.4.aar   # 静态链 ORT（消除与 Silero VAD 冲突）
└── src/
    ├── main/
    │   ├── assets/models/silero_vad.onnx               # 内置 Silero VAD v6.2 (2.1 MB)
    │   ├── cpp/daytalk_llama_jni.cpp                   # llama.cpp JNI + 原生 GBNF 采样桥
    │   ├── jniLibs/arm64-v8a/libdaytalk_llama.so       # 16 KB 页对齐 arm64-v8a 原生库
    │   └── java/com/daytalk/app/
    │       ├── audio/          # :capture 独立进程、Silero VAD、OggOpusWriter、Binder 桥、磁贴、开机提醒
    │       ├── asr/            # :local_asr、Qwen3-ASR-0.6B / x-asr-480ms / SenseVoice、同音词典
    │       ├── llm/            # :local_llm、llama.cpp JNI 桥、GBNF 约束、每日复盘协调器
    │       ├── data/           # Room 13 张核心表 + SQLite Bigram FTS4 + history_bounds 触发器
    │       ├── core/           # KeepAliveHelper、PreferencesStore、Keystore、Markdown 导出
    │       └── ui/             # 液态玻璃主题、今天时间轴、复盘简报、回忆检索、我的档案
    └── test/                   # 40 项纯 JVM 单元测试（全绿）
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

### 离线模型放置路径（ADB 侧载或设备导入）
模型文件存放在应用私有不可云备份目录 `/data/user/0/com.daytalk.app/no_backup/`：

- **实时流式字幕（引擎 A，Apache-2.0）**：`no_backup/asr-models/x-asr-480ms-punct/`
  - `tokens.txt`, `encoder.int8.onnx`, `decoder.onnx`, `joiner.int8.onnx`
- **高精度离线定稿（引擎 B，Apache-2.0）**：`no_backup/asr-models/qwen3-asr-0.6b/`
  - `conv_frontend.onnx`, `encoder.int8.onnx`, `decoder.int8.onnx`, `tokenizer/{vocab.json, merges.txt, tokenizer_config.json}`
- **本机复盘大模型（Apache-2.0）**：`no_backup/llm-models/`
  - `qwen3-4b-instruct-q4_k_m.gguf`（12 GB+ 机型）或 `qwen3-1.7b-instruct-q4_k_m.gguf`（6–8 GB 机型）

---

## 开源组件许可说明

本项目所集成的推理框架与推荐端侧模型均采用商业友好许可（Apache-2.0 / MIT）：
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) — Apache-2.0
- [llama.cpp](https://github.com/ggml-org/llama.cpp) — MIT
- [Silero VAD](https://github.com/snakers4/silero-vad) — MIT
- [Qwen3-ASR / Qwen3](https://github.com/QwenLM/Qwen3-ASR) — Apache-2.0
- [X-ASR](https://github.com/Gilgamesh-J/X-ASR) — Apache-2.0

---

## 设计与规划文档

详见 [`docs/`](docs/) 目录（含需求验收标准、架构设计、端侧模型选型及离线可点击 HTML 交互原型）。
