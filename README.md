<div align="center">
  <img src="docs/logo.png" alt="VoiceRead Logo" width="116" />
  <h1>VoiceRead (声阅)</h1>
  <p><strong>Offline audiobooks with a built-in Mandarin cast and optional voice cloning</strong></p>
  <p>
    <a href="README.md"><strong>English</strong></a> &nbsp;|&nbsp;
    <a href="README_ZH.md">简体中文</a>
  </p>
  <p>
    <a href="https://github.com/zhaoyibo2014/VoiceRead/actions/workflows/build-android.yml"><img src="https://github.com/zhaoyibo2014/VoiceRead/actions/workflows/build-android.yml/badge.svg" alt="Android CI" /></a>
    <a href="https://github.com/zhaoyibo2014/VoiceRead/releases/latest"><img src="https://img.shields.io/github/v/release/zhaoyibo2014/VoiceRead?color=0A6655&style=flat-square" alt="Latest Release" /></a>
    <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(ARM64)-0A6655?style=flat-square" alt="Android 10+" />
    <img src="https://img.shields.io/badge/APK%20Size-~39%20MiB-0A6655?style=flat-square" alt="APK Size" />
    <img src="https://img.shields.io/badge/Offline-100%25%20On--Device-10B981?style=flat-square" alt="100% Offline" />
    <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=flat-square" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT License" />
  </p>
</div>

**Android 10+ · ARM64** · [Download VoiceRead 1.0.0-alpha9 (APK)](https://github.com/zhaoyibo2014/VoiceRead/releases/download/release-android-alpha9-windows-1.0.3/VoiceRead-v1.0.0-alpha9-arm64.apk) · [Quick start in six languages](docs/ANDROID.md#english)

**Windows x64** · [Download VoiceRead 1.0.3 (EXE)](https://github.com/zhaoyibo2014/VoiceRead/releases/download/release-android-alpha9-windows-1.0.3/VoiceRead-1.0.3-Windows-x64-Setup.exe) · [Usage and build instructions](windows/README.md)

VoiceRead 1.0.3 for Windows includes three Q8 Mandarin voices from Mili-TTS v0.2.0. Press **Ctrl+O** to open a Chinese TXT or EPUB and choose **Read aloud**. On a fresh install, Linxi narrates, Suqing reads female roles and Luchuan reads male roles. Upgrades keep saved choices. In **Voices**, choose **Mili-TTS · Per character**, a single voice, **Windows voices** or an imported **Local two-voice pack**.

The desktop app follows the Windows display language and supports Simplified Chinese, Traditional Chinese, English, Japanese, Korean and Spanish. See the [Windows quick start in six languages](windows/README.md#english).

---

## Android · Listen to a Chinese book right away

1. Choose **Library → Import book** and open a local EPUB or TXT file. Press play. Android 1.0.0-alpha9 includes Mili-TTS v0.2.0 and works offline from the first launch, without a recording or model download.
2. **Linxi narrates, Suqing reads female roles and Luchuan reads male roles.** Edit individual assignments in **Cast**. In the reader, open the settings at the bottom right and choose **Per character** or a fixed voice. Switching voices restarts the current line.
3. Tap **Cache chapter** to prepare audio in advance. To replay a passage, tap a line and choose **Play from here**.

**Upgrading from the public alpha8 APK** keeps the app data and your previous engine choice if available. To try Mili, go to **Models → Speech** and tap **Use** on Mili-TTS. Dual-voice MeloTTS packs and Qwen3-TTS voice cloning remain available. Local builds and Actions artifacts may use different signing keys. Back up your data before uninstalling any build.

**The bundled voices speak Mandarin.** The three Q8 voices and shared pronunciation and phrasing model total 16.34 MiB. They are extracted to private app storage on first use. For other reading languages, switch to Qwen3-TTS.

**Android interface language** follows the system language list. VoiceRead supports English, Simplified and Traditional Chinese, Japanese, Korean, and Spanish, with English as the fallback. On Android 13 and later, you can also choose an app language in system settings. The app uses system fonts. Changing the interface language preserves book text, character names, custom voice names, and the reading language.

---

## Screenshots

<div align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/screenshots/bookshelf.png" width="165" alt="Bookshelf" /><br /><sub><b>Bookshelf</b></sub></td>
      <td align="center"><img src="docs/screenshots/reader_paper.png" width="165" alt="Warm Paper Reader" /><br /><sub><b>Warm Paper Reader</b></sub></td>
      <td align="center"><img src="docs/screenshots/reader_theater.png" width="165" alt="Immersive Theater" /><br /><sub><b>Immersive Theater</b></sub></td>
      <td align="center"><img src="docs/screenshots/voice_studio.png" width="165" alt="Voice Studio" /><br /><sub><b>Voice Studio</b></sub></td>
      <td align="center"><img src="docs/screenshots/model_hub.png" width="165" alt="Local models and AI director" /><br /><sub><b>AI director</b></sub></td>
    </tr>
  </table>
</div>

---

## Key Features

### 1. Choose local models by task

| Models tab | Options | When used |
|---|---|---|
| Speech | Use the three bundled Mili-TTS voices, import a dual-voice MeloTTS pack or use Qwen3-TTS 1.7B with recordings | Speech synthesis and chapter caching |
| AI director | Qwen3 1.7B (recommended, 1.11 GB), 4B (detailed, 2.50 GB), or 0.6B (light, 397 MB) | Assign dialogue to speakers before listening. Pick one model. |
| Recordings | pyannote, 3D-Speaker, UVR, GTCRN, Silero VAD, SenseVoice | Identify speakers, reduce background music and noise, select clips and transcribe speech |

In **Cast → AI director**, choose a method and select **Analyze book**. Local rules identify characters on import. The director uses context to choose among those characters. Keep the app open for long books. After interruption, select the same model to resume from the last completed chapter. The first native build downloads and verifies a pinned version of llama.cpp.

### 2. Chapter audio cache

VoiceRead stores each line as a mono PCM WAV at the engine’s native sample rate, 24 kHz for Mili and 44.1 kHz for the dual-voice pack. Book, chapter, text, engine version, voice, speed and reading language identify each entry. Only missing audio is synthesized. Stopping a cache job keeps the completed lines. The cache evicts the least recently used files when it exceeds 600 MiB.

**Device test** · On a realme GT 2 with Android 14, a 19-line Chinese chapter produced 75.51 seconds of Mili audio and 12 automatic voice changes. After a cold app restart, all 19 lines played from cache. Generating the chapter at 1.5× produced 50.01 seconds of audio. These figures cover one short chapter.

### 3. Process and memory management
Voice processing and speech synthesis use separate processes. The director runs on a worker thread in the main process and releases its model when analysis ends or pauses.

```mermaid
flowchart TD
    UI[":main Process (~85 MB)<br/>Jetpack Compose Bookshelf · Studio · Reader<br/>Room DB · AudioTrack · ChapterAudioCache"]
    PURIFY[":purify Process (Ephemeral)<br/>MediaExtractor · GTCRN Denoise · Silero VAD<br/>Optional SenseVoice ASR → killProcess() = 0 MB"]
    TTS[":tts Process (mediaPlayback FGS)<br/>Mili-TTS, MeloTTS or Qwen3-TTS<br/>Perf-core pinned · Auto-kills after 60s idle → 0 MB"]

    UI -- "Extract voices" --> SPEAKERS[":speakers Process<br/>Full audio scan · Speaker matching · Optional UVR"]
    UI -- "Voice capture / import" --> PURIFY
    UI -- "AIDL streaming PCM" --> TTS
    UI -- "Read cached audio" --> CACHE[(files/audio_cache/<br/>600 MiB LRU WAV)]
```

- **3-Section Voice Library & Instant Switching**:
  - **Voice Studio** clearly separates **Built-in voices**, **Locally Recorded Voices (Internal / Mic)**, and **Locally Imported Voices**.
  - Use the reader’s **voice switcher** to choose per-character casting or one fixed voice. Changes during playback restart the current line.
  - **Casting** uses the selected engine. The dual-voice BERT pack shares two built-in voices across the cast. Qwen uses available recordings and imports. With just one voice, every role sounds the same.
  - For existing books, open **Cast → Scan again** to update the rankings while keeping voice choices and line corrections for recognized characters. **Auto-assign** replaces active voice choices. **Apply and start listening** switches back to per-character playback.
  - Playback uses saved scripts and manual corrections. You can remove the director model after analysis. Unprepared chapters use local rules. Playback never loads the director model.
  - See [End-to-End True-BERT Multi-Speaker VoiceForge Guide](docs/VOICEFORGE_BERT_VITS_GUIDE.md) for the complete distillation, training, C0 520-sentence 100% G2P alignment, and Android deployment pipeline.

### 4. Voice Studio & Multi-Cast Drama Reader

**Extract voices from a video on Android**

1. Open **Voice Studio → Extract voices** and download **Multiple speakers** (45.6 MB). If the video has loud music, download and enable **Reduce background music** (29.7 MB) before importing. UVR runs only on the selected samples.
2. [Choose a video or audio file](docs/screenshots/video_import.png). VoiceRead scans the entire first audio track on the device and matches speakers across segments. The original single-voice shortcut still uses the first 45 seconds.
3. For Douyin, TikTok, Bilibili or YouTube, paste a link or share message, or send it to VoiceRead from the Android share menu. Once you grant permission, VoiceRead opens the link and records system media audio in real time for up to four hours. Play the video from the beginning and pause other media. Stop from the notification and return to VoiceRead, or finish in the app. Only recorded portions are analyzed. If playback capture is blocked, import an authorized local file.
4. [Preview and name each voice](docs/screenshots/video_voices.png), then save individual voices or choose **Save all** to save the rest. Each speaker gets a reference sample of up to about 12 seconds for Qwen3-TTS. Brief or overlapping speech and similar voices can cause missing or misidentified speakers.

Use only media and voices you have permission to use. Audio analysis and voice storage stay on the device.

- **3 Voice Capture Modes** (with swipeable cards + floating recorder ball):
  - **System Internal Audio Capture** via Android `AudioPlaybackCapture` (clean system playback capture, never falls back to noisy mic).
  - **Microphone Recording** with real-time level feedback.
  - **Audio / Video File Import** via native Android `MediaExtractor` (zero FFmpeg bloat).
- **On-Device Voice Purification**: Optional `GTCRN` denoising + `Silero VAD` golden-segment selection + zero-model F0 pitch gender estimation + optional `SenseVoice INT8` auto-transcription for ICL cloning.
- **Multi-Cast Audiobook Reader**:
  - Local **EPUB + TXT** parser and smart sentence splitter.
  - Zero-model `FastCastScanner` automatically extracts Top-X characters and dialogue turns; tap any sentence to play from there or reassign its speaker on the fly.
  - **Warm Paper Companion Mode** (`#F5ECE0` / `#FFFCF7` / `#0A6655`) ↔ **Dark Immersive Theater Mode** with live active-speaker halo and synchronized auto-scroll.

---

## Real-Device Benchmarks (Xiaomi 14 Pro · Snapdragon 8 Gen 3 · Pure CPU)

Measured on Android 16 (HyperOS 3.0) with real Chinese novel prose (~48–49 chars / ~9.8–11.6 s per sentence):

| Engine | Voice Clone Setup | Inference Latency | Real-Time Factor (RTF) | `:tts` Peak RSS |
|---|---|---|---|---|
| **Cached Chapter WAV** | — | **< 3 ms** | **0.000** | **0 MB** |
| **Custom True-BERT Multi-Speaker (44.1 kHz)** | Built-in (`0 ms` switch) | `1.37–3.22 s` (`bert 7–14 ms`) | **0.483–0.562** (~2× real-time) | **623 MB PSS** |
| **Fast Clone (historical)** (`Matcha + Vocos + OpenVoice V2 XNNPACK`) | `57 ms` (`openvoice_se.bin`) | `4.80 s` for `9.93 s` audio (`base 0.71 s` + `OV 4.08 s`) | **0.483** (2.07× real-time) | **729 MB** |
| **Qwen3-TTS 1.7B Flagship** (custom `i8mm + CPU_REPACK + LLAMAFILE`) | ~2.5 s (`speaker_emb_17b.bin`) | `11.07 s` for `11.60 s` audio (`first chunk 394 ms`) | **0.955** (1.05× real-time) | **1.94 GB** |

### Highlights of Native ARM64 Optimizations in `third_party/qwentts.cpp`
- Enabled **`-march=armv8.2-a+dotprod+fp16+i8mm`**, **`GGML_CPU_REPACK`** (repacking 242 linear quantized tensors including fused QKV into `q4_K_8x8` / `q8_0_4x8`), and **`GGML_LLAMAFILE`** (`tinyBLAS` FP16/F32 GEMM for DAC vocoder convolutions).
- Kept DAC `ConvTranspose1d` weights in **FP16** with direct FP16 1D `im2col` + **ARM64 NEON 4-wide fused Snake activation**, delivering a **4.04× `CodecDecode` speedup** (`11.99 s → 2.96 s`).
- Dynamic performance-core affinity (`cpuinfo_max_freq` + `sched_setaffinity`) pinning inference strictly to big/mid cores while avoiding little efficiency cores.
- Tuned Android `talker_kv` cache sizing + `madvise(MADV_DONTNEED)` after weight copy, cutting `:tts` RSS from **`4.51 GB → 1.94 GB`**.

---

## Project Structure

```text
voiceread-android/
├── app/                     # Jetpack Compose UI, Room DB, ModelDownloadManager,
│                            # ChapterAudioCacheManager, TtsPlaybackController, Recorder Services
├── core-book-engine/        # Local EPUB & TXT parser + SentenceSplitter
├── core-cast-analyzer/      # Character detection, optional llama.cpp director and saved scripts
├── core-audio-purify/       # Ephemeral :purify process (MediaExtractor, GTCRN, Silero VAD, SenseVoice)
├── core-tts-native/         # :tts daemon (Mili-TTS + MeloTTS + QwenTtsBridge JNI + CMake/NDK)
├── third-party-sherpa/      # Gradle wrapper module for sherpa-onnx Android AAR
└── third_party/qwentts.cpp/ # Customized qwentts.cpp + ggml with ARM64 Android optimizations (MIT)
```

---

## Build from Source

### Prerequisites
- **JDK 17**
- **Android SDK** (compileSdk `35`, minSdk `29`)
- **Android NDK `27.2.12479018`** & **CMake `3.22.1`**

The first build fetches and verifies 16.34 MiB of Mili weights. All four files ship inside the APK. See the [Mili build and runtime notes](core-tts-native/mili/README.md).

### Build Commands
```bash
git clone https://github.com/zhaoyibo2014/VoiceRead.git
cd VoiceRead

# Create local.properties pointing to your Android SDK if needed:
# echo "sdk.dir=/path/to/Android/sdk" > local.properties

# Build arm64-v8a Release APK
./gradlew :app:assembleRelease
```

The built APK will be output to:
`app/build/outputs/apk/release/app-release.apk`

> Pre-built APKs are also available on the [GitHub Releases](https://github.com/zhaoyibo2014/VoiceRead/releases) page.

---

## Third-Party Acknowledgments & Model Licenses

VoiceRead's own application code is released under the **MIT License** ([LICENSE](LICENSE)).

This project builds upon outstanding open-source work:
- **[Mili-TTS v0.2.0](https://huggingface.co/kevinzhow/mili-tts/tree/v0.2.0)** and **[chibi_tts_flutter](https://github.com/kevinzhow/chibi_tts_flutter)** — Apache-2.0
- **[llama.cpp](https://github.com/ggml-org/llama.cpp)** — MIT License
- **[qwentts.cpp](https://github.com/Serveurperso/qwentts.cpp)** & **[ggml](https://github.com/ggml-org/ggml)** — MIT License
- **[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)** — Apache-2.0 License
- **[ONNX Runtime](https://github.com/microsoft/onnxruntime)** — MIT License
- **[OpenVoice V2](https://github.com/myshell-ai/OpenVoice)** & **[voiceclonnx/openvoice-v2](https://huggingface.co/voiceclonnx/openvoice-v2)** — MIT License

> **Note on On-Demand Downloaded Models**: The Android APK bundles Mili. The other speech models can be downloaded on demand or imported locally. Each model remains subject to its respective upstream license (e.g., Qwen3-TTS: Apache-2.0; OpenVoice V2: MIT; DataBaker Chinese dataset used by `matcha-icefall-zh-baker`: non-commercial use). Please respect all model licenses and voice consent laws in your jurisdiction.
