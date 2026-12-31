<div align="center">
  <img src="docs/logo.png" alt="声阅 VoiceRead 图标" width="116" />
  <h1>声阅 · VoiceRead</h1>
  <p><strong>导入中文书即可听 · 离线分角色朗读与声音克隆</strong></p>
  <p>
    <a href="README.md">English</a> &nbsp;|&nbsp;
    <a href="README_ZH.md"><strong>简体中文</strong></a>
  </p>
  <p>
    <a href="https://github.com/zhaoyibo2014/VoiceRead/actions/workflows/build-android.yml"><img src="https://github.com/zhaoyibo2014/VoiceRead/actions/workflows/build-android.yml/badge.svg" alt="Android CI" /></a>
    <a href="https://github.com/zhaoyibo2014/VoiceRead/releases/latest"><img src="https://img.shields.io/github/v/release/zhaoyibo2014/VoiceRead?color=0A6655&style=flat-square" alt="最新版本" /></a>
    <img src="https://img.shields.io/badge/平台-Android%2010%2B%20(ARM64)-0A6655?style=flat-square" alt="Android 10+" />
    <img src="https://img.shields.io/badge/安装包体积-~39%20MiB-0A6655?style=flat-square" alt="APK 体积" />
    <img src="https://img.shields.io/badge/离线运行-100%25%20本地推理-10B981?style=flat-square" alt="100% 离线" />
    <img src="https://img.shields.io/badge/界面框架-Jetpack%20Compose-4285F4?style=flat-square" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/开源协议-MIT-blue?style=flat-square" alt="MIT 协议" />
  </p>
</div>

**Android 10+ · ARM64** · [下载 VoiceRead 1.0.0-alpha9 (APK)](https://github.com/zhaoyibo2014/VoiceRead/releases/download/release-android-alpha9-windows-1.0.3/VoiceRead-v1.0.0-alpha9-arm64.apk) · [六语快速指南](docs/ANDROID.md#简体中文)

**Windows x64 桌面版** · [下载 VoiceRead 1.0.3 (EXE)](https://github.com/zhaoyibo2014/VoiceRead/releases/download/release-android-alpha9-windows-1.0.3/VoiceRead-1.0.3-Windows-x64-Setup.exe) · [使用与编译说明](windows/README.md)

Windows 1.0.3 内置 Mili-TTS v0.2.0 三种 Q8 普通话音色。按 **Ctrl+O** 打开中文 TXT 或 EPUB，点「朗读」。新安装默认由林溪读旁白、苏晴读女角、陆川读男角。升级会保留已保存的选择。可在「声线」里选择「Mili-TTS · 按角色分声」、固定音色、Windows 系统语音或已导入的本地双声线。

桌面版界面跟随 Windows 显示语言，支持简体中文、繁体中文、英语、日语、韩语和西班牙语。请参阅 [Windows 六语快速指南](windows/README.md#简体中文)。

---

## Android 版 · 导入中文书，马上听

1. 在「书架 → 导入书籍」选一本 EPUB 或 TXT，打开书后点播放。Android 1.0.0-alpha9 内置 Mili-TTS v0.2.0，首次使用无需联网、录音或下载模型。
2. 默认由**林溪读旁白、苏晴读女角、陆川读男角**。在「角色配音台」可单独调整。阅读器右下角的设置支持「按角色分声」或固定一种音色。播放时换声会从当前句开头重读。
3. 点「缓存本章」提前生成音频。回听时点正文里的任意一句，再选「从此句听」。

**从公开版 alpha8 升级**可直接覆盖安装。若已有可用的引擎选择，应用会保留它。要试用新音色，在「模型 → 朗读与配音 → Mili-TTS」点「切换使用」。MeloTTS 双声线包和 Qwen3-TTS 录音克隆仍可用。自行编译或从 Actions 下载的测试包可能使用不同签名，请在卸载前备份数据。

**内置音色使用普通话。** 三份 Q8 音色与共享的多音字、停顿模型共 16.34 MiB，首次使用会解压到应用私有目录。需要其他朗读语种时，可在 Qwen3-TTS 模式下选择。

**Android 界面语言**默认跟随系统，支持简体中文、繁体中文、英语、日语、韩语和西班牙语。系统按偏好顺序选择可用语言，均不匹配时显示英文。Android 13 及以上也可在系统的应用语言设置中单独选择。界面使用系统字体。切换界面语言会保留书籍原文、角色姓名、用户设置的声线名称和朗读语种。

---

## 界面预览

<div align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/screenshots/bookshelf.png" width="165" alt="多人有声剧书架" /><br /><sub><b>有声剧书架</b></sub></td>
      <td align="center"><img src="docs/screenshots/reader_paper.png" width="165" alt="暖色纸感伴读" /><br /><sub><b>暖色纸感伴读</b></sub></td>
      <td align="center"><img src="docs/screenshots/reader_theater.png" width="165" alt="暗夜沉浸剧场" /><br /><sub><b>沉浸剧场演播</b></sub></td>
      <td align="center"><img src="docs/screenshots/voice_studio.png" width="165" alt="声线工坊" /><br /><sub><b>声线采集工坊</b></sub></td>
      <td align="center"><img src="docs/screenshots/model_hub.png" width="165" alt="本地模型与 AI 导演台" /><br /><sub><b>本地模型与 AI 导演台</b></sub></td>
    </tr>
  </table>
</div>

---

## 核心特性

### 1. 按用途选择本地模型

| 模型页分类 | 可选模型 | 何时使用 |
|---|---|---|
| 朗读与配音 | 内置 Mili-TTS 三声线，另可导入 MeloTTS 双声线包或下载 Qwen3-TTS 1.7B 搭配录音 | 实时合成语音或提前缓存章节 |
| AI 导演台 | Qwen3 1.7B（推荐，1.11 GB）、4B（精细，2.50 GB）、0.6B（轻量，397 MB） | 按需选一款，在朗读前标记对白说话人 |
| 录音处理 | pyannote、3D-Speaker、UVR、GTCRN、Silero VAD、SenseVoice | 区分说话人，按需减弱配乐、降噪、选段和转写 |

在「角色配音台 → AI 导演台」选择分析方式，点「分析全书」。导入时先用规则识别角色名单，导演从候选人中判断对白归属。长书建议保持应用在前台。中断后重新选择同一模型可以从已完成的章节继续。第一次构建导演运行库会下载并校验固定版本的 llama.cpp。

### 2. 章节音频缓存

应用按句保存单声道 PCM WAV，保留引擎的原生采样率。Mili 为 24 kHz，原双声线包为 44.1 kHz。缓存按书籍、章节、文本、引擎版本、音色、语速和朗读语种区分。切换后只补齐缺少的音频。停止预缓存会保留已完成的句子。缓存上限为 600 MiB，超出后优先清理最久未用的文件。

**真机记录** · 真我 GT 2，Android 14，测试短篇《末班船》共 19 段。Mili 首播产生 75.51 秒音频，自动切声 12 次，重启应用后复播 19 段全部命中缓存。1.5 倍速重新合成的音频长 50.01 秒。以上数据来自单章测试。

### 3. 多进程内存管理
录音处理和语音合成使用独立进程。导演分析在主进程的工作线程上运行，暂停或完成后释放模型。

```mermaid
flowchart TD
    UI[":main 主阅读器进程 (~85 MB)<br/>Jetpack Compose 书架 · 声线工坊 · 双态阅读器<br/>Room 数据库 · AudioTrack · 章节 WAV 缓存"]
    PURIFY[":purify 声线净化进程（用完即毁）<br/>MediaExtractor · GTCRN 降噪 · Silero VAD<br/>可选 SenseVoice 字幕识别 → killProcess() = 0 MB"]
    TTS[":tts 离线朗读进程（mediaPlayback 前台服务）<br/>Mili-TTS、MeloTTS 或 Qwen3-TTS<br/>大中性能核亲和绑定 · 暂停 60s 自动销毁 → 0 MB"]

    UI -- "多人声线提取" --> SPEAKERS[":speakers 多人声线处理进程<br/>完整音轨分段 · 跨段匹配 · 可选 UVR"]
    UI -- "声线采集 / 导入净化" --> PURIFY
    UI -- "AIDL 流式 PCM" --> TTS
    UI -- "读取已缓存音频" --> CACHE[(files/audio_cache/<br/>600 MiB LRU 音频缓存)]
```

- **三分区声线管理与阅读器实时切声**：
  - **声线工坊**清晰区分 **内置音色**、**本地录制声线（内录/麦克风）**、**本地上传/导入声线**；
  - **阅读器一键切声**：在调音抽屉中切换「按角色分声」和当前引擎的固定音色，播放中切换会从当前句重读。
  - **角色配音**跟随当前引擎。双声线 BERT 包由各角色共用两条内置声线，Qwen 使用可用的录音或导入声线。只有一条声线时，所有角色的声音都相同。
  - 已导入的书可在「角色配音台」点「重新识别」，更新角色排名并保留同名角色的声线和逐句修正。「智能配声」会重新分配当前角色的声线。应用并开始听书时会切回按角色分声。
  - 听书优先使用已保存的剧本和手动修正。删除导演模型仍可播放已完成的剧本。未预分析的章节沿用本地规则，播放时不会启动导演模型。
  - 完整蒸馏、训练、C0 520 句 100% 前端对齐与端侧落地教程见：[端侧离线真 BERT + 多角色音色全流程落地指南](docs/VOICEFORGE_BERT_VITS_GUIDE.md)。

### 4. 声线工坊与暖色纸感双态阅读器

**从一段视频提取多位说话人的声线（安卓）**

1. 打开「声线工坊 → 多人声线提取」，首次使用下载「多人声线识别」（约 45.6 MB）。如果配乐较响，可以在导入前下载并开启「人声与伴奏分离」（约 29.7 MB）。UVR 只处理选出的样本。
2. 在[导入页面](docs/screenshots/video_import.png)选择本地视频或音频。应用会在本机从头到尾扫描第一条音轨，合并不同时间出现的同一位说话人。原有的单人快捷导入仍只读取前 45 秒。
3. 也可以粘贴抖音、TikTok、B 站或 YouTube 的链接或整段分享文案，或通过安卓分享菜单发送到 VoiceRead。授权系统内录后，应用会打开原链接。请从头播放到结尾，避免同时播放其他媒体。可在通知栏结束内录后返回 VoiceRead，也可直接回到应用点「完成提取」。内录最长 4 小时，只分析录到的部分。播放器禁止内录时，请导入已获授权的本地文件。
4. 在[提取结果](docs/screenshots/video_voices.png)逐人试听、命名，单独保存，或点「全部保存」保存剩余声线。每人保留最长约 12 秒的代表性样本，供 Qwen3-TTS 配音使用。只说了几个字、多人重叠或音色相近时，可能漏识别或分错人。

仅使用已获授权的素材和声线。音频分析和声线保存都在本机完成。

- **三种声音采集方式**（支持左右滑动切页与桌面悬浮录制球）：
  - **手机内录**：严格调用 Android `AudioPlaybackCapture` 捕获应用内纯净原声；
  - **麦克风录制**：现场朗读 8~15 秒即可刻录个人声线；
  - **导入音视频文件**：原生 `MediaExtractor` 直接抽轨（0 FFmpeg 体积冗余）。
- **端侧人声净化流水线**：可选 `GTCRN` 降噪去混响 + `Silero VAD` 自动优选黄金人声片段 + 零模型 F0 基频男女声识别 + 可选 `SenseVoice INT8` 离线字幕转写（助力 ICL 语气还原）。
- **纸感伴读 ↔ 沉浸剧场双态阅读**：
  - 本地 **EPUB + TXT** 解析与智能断句，零模型 `FastCastScanner` 自动拆出 Top-X 主角台词与旁白；
  - 默认暖润纸感主题（`#F5ECE0` / `#FFFCF7` / `#0A6655`），支持一键切深色沉浸剧场模式、轻点任意句「从此句听 / 现场换说话人」、以及排版抽屉内一键切换离线朗读引擎。

---

## 真机实测数据（小米 14 Pro · 骁龙 8 Gen 3 · 纯 CPU）

测试环境：Android 16 / HyperOS 3.0，长篇中文小说正文（单句 48~49 字，对应 ~9.8~11.6 秒语音）：

| 运行模式 | 声纹提取耗时 | 单句合成耗时 | 实时率（RTF） | `:tts` 峰值内存 |
|---|---|---|---|---|
| **本地章节缓存命中** | — | **< 3 ms** | **0.000** | **0 MB** |
| **专属真 BERT 多角色引擎（44.1 kHz）** | 内置固化（`0 ms` 瞬切） | `1.37–3.22 s`（`bert 7–14 ms`） | **0.483–0.562**（实时 ~2× 速） | **623 MB PSS** |
| **极速克隆引擎（历史测试）**（`Matcha + Vocos + OpenVoice V2 XNNPACK`） | `57 ms`（`openvoice_se.bin`） | `4.80 s`（生成 `9.93 s` 音频，底座 `0.71 s` + 音色迁移 `4.08 s`） | **0.483**（实时 2.07× 速） | **729 MB** |
| **Qwen3-TTS 1.7B 旗舰**（定制 `i8mm + CPU_REPACK + LLAMAFILE`） | ~2.5 s（`speaker_emb_17b.bin`） | `11.07 s`（生成 `11.60 s` 音频，首块 `394 ms`） | **0.955**（实时 1.05× 速） | **1.94 GB** |

### 针对移动端 ARM64 的底层 C++ / GGML 深度优化（`third_party/qwentts.cpp`）
- 开启 **`-march=armv8.2-a+dotprod+fp16+i8mm`**、**`GGML_CPU_REPACK`**（自动重排 242 个线性量化权重含融合 QKV 为 `q4_K_8x8` / `q8_0_4x8`）与 **`GGML_LLAMAFILE`**（DAC 声码器卷积走 `tinyBLAS` FP16/F32 GEMM）。
- DAC `ConvTranspose1d` 权重保持 **FP16** + 1D 直接 FP16 `im2col` + **ARM64 NEON 4 路向量化融合 Snake 激活**，声码器解码耗时实现 **4.04× 提速**（`11.99 s → 2.96 s`）。
- 动态读取 `cpuinfo_max_freq` 并通过 `sched_setaffinity` 将推理线程精准绑定至大/中性能核，避开小核拖累同步栅栏。
- 针对移动端精简 `talker_kv` 长度并在权重加载完成后执行 `madvise(MADV_DONTNEED)`，`:tts` 峰值内存从 **`4.51 GB` 压降至 `1.94 GB`**。

---

## 工程模块结构

```text
voiceread-android/
├── app/                     # Jetpack Compose UI、Room 数据库、模型中心、章节 WAV 缓存、播放总控与录制服务
├── core-book-engine/        # 本地 EPUB / TXT 书籍解析与智能断句（SentenceSplitter）
├── core-cast-analyzer/      # 角色识别、可选的 llama.cpp 导演和本地剧本
├── core-audio-purify/       # 独立 :purify 进程（MediaExtractor、GTCRN、Silero VAD、SenseVoice）
├── core-tts-native/         # 独立 :tts 进程（Mili-TTS + MeloTTS + QwenTtsBridge JNI + CMake/NDK）
├── third-party-sherpa/      # sherpa-onnx Android AAR 封装模块
└── third_party/qwentts.cpp/ # 含 Android ARM64 深度优化的 qwentts.cpp + ggml 源码（MIT）
```

---

## 从源码编译

### 环境要求
- **JDK 17**
- **Android SDK**（compileSdk `35`，minSdk `29`）
- **Android NDK `27.2.12479018`** 与 **CMake `3.22.1`**

首次构建会下载并校验 16.34 MiB 的 Mili 权重，四个文件随 APK 分发。手机端无需下载。详见 [Mili 构建和运行库说明](core-tts-native/mili/README.md)。

### 编译步骤
```bash
git clone https://github.com/zhaoyibo2014/VoiceRead.git
cd VoiceRead

# 如有需要，配置本机 Android SDK 路径：
# echo "sdk.dir=/你的/Android/sdk/路径" > local.properties

# 编译 arm64-v8a Release 安装包
./gradlew :app:assembleRelease
```

编译产物位于：`app/build/outputs/apk/release/app-release.apk`。
也可直接前往 [GitHub Releases](https://github.com/zhaoyibo2014/VoiceRead/releases) 下载已编译好的 APK 安装体验。

---

## 开源致谢与模型许可说明

本项目自有应用源码采用 **MIT 开源协议**（见 [LICENSE](LICENSE)）。

特别鸣谢以下优秀开源项目：
- **[Mili-TTS v0.2.0](https://huggingface.co/kevinzhow/mili-tts/tree/v0.2.0)** 和 **[chibi_tts_flutter](https://github.com/kevinzhow/chibi_tts_flutter)** — Apache-2.0
- **[llama.cpp](https://github.com/ggml-org/llama.cpp)** — MIT License
- **[qwentts.cpp](https://github.com/Serveurperso/qwentts.cpp)** & **[ggml](https://github.com/ggml-org/ggml)** — MIT License
- **[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)** — Apache-2.0 License
- **[ONNX Runtime](https://github.com/microsoft/onnxruntime)** — MIT License
- **[OpenVoice V2](https://github.com/myshell-ai/OpenVoice)** & **[voiceclonnx/openvoice-v2](https://huggingface.co/voiceclonnx/openvoice-v2)** — MIT License

> **关于按需下载的第三方模型**：Mili 随 Android 安装包提供，其他朗读模型可按需下载或从本地导入。各模型权重遵循其各自的上游许可协议（例如 Qwen3-TTS 为 Apache-2.0、OpenVoice V2 为 MIT、`matcha-icefall-zh-baker` 所用 DataBaker 数据集限非商业用途）。请遵守当地法律法规，仅在合法授权范围内进行声音克隆与使用。
