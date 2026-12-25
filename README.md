> **English fork.** This fork turns VoiceRead into an English-first app. It is unofficial and
> experimental; the original project is [zhaoyibo2014/VoiceRead](https://github.com/zhaoyibo2014/VoiceRead).
>
> What is different here:
> - The whole interface is in English.
> - Qwen3-TTS is the default engine. The Chinese-only MeloTTS engine and its built-in voices are hidden.
> - English text is split into whole sentences (the original limits were tuned for Chinese characters).
> - The character scanner understands English dialogue ("...," said Anna) instead of Chinese names.
> - English chapter headings in TXT books and HTML entities in EPUBs are handled.
> - Reading speed works with Qwen3-TTS, and model downloads no longer fall back to a China-only mirror.
> - The app ID is `com.voiceread.app.en`, so it installs alongside the original.
>
> The rest of this README is the original project's and describes the Chinese app.

<div align="center">
  <img src="docs/logo.png" alt="VoiceRead Logo" width="116" />
  <h1>VoiceRead (声阅)</h1>
  <p><strong>100% Offline On-Device AI Voice-Cloning Audiobook & Multi-Cast Drama Reader for Android</strong></p>
  <p>
    <a href="README.md"><strong>English</strong></a> &nbsp;|&nbsp;
    <a href="README_ZH.md">简体中文</a>
  </p>
  <p>
    <a href="https://github.com/zhaoyibo2014/VoiceRead/actions/workflows/build-android.yml"><img src="https://github.com/zhaoyibo2014/VoiceRead/actions/workflows/build-android.yml/badge.svg" alt="Android CI" /></a>
    <a href="https://github.com/zhaoyibo2014/VoiceRead/releases/latest"><img src="https://img.shields.io/github/v/release/zhaoyibo2014/VoiceRead?color=0A6655&style=flat-square" alt="Latest Release" /></a>
    <img src="https://img.shields.io/badge/Platform-Android%2010%2B%20(ARM64)-0A6655?style=flat-square" alt="Android 10+" />
    <img src="https://img.shields.io/badge/APK%20Size-~19%20MB-0A6655?style=flat-square" alt="APK Size" />
    <img src="https://img.shields.io/badge/Offline-100%25%20On--Device-10B981?style=flat-square" alt="100% Offline" />
    <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=flat-square" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/License-MIT-blue?style=flat-square" alt="MIT License" />
  </p>
</div>

**Windows x64** · [Download the desktop installer](https://github.com/zhaoyibo2014/VoiceRead/releases/tag/windows-v1.0.0) · [Usage and build instructions](windows/README.md)

---

**VoiceRead (声阅)** turns any local **EPUB / TXT** book into a multi-character voiced audiobook using **100% offline on-device AI voice cloning** — no cloud APIs, no subscriptions, no internet required after downloading models, and zero voice data ever leaves your phone.

Designed for real daily listening on modern ARM64 Android phones, VoiceRead combines a **slim ~19 MB APK**, **three switchable offline voice-cloning engine tiers**, **local chapter WAV caching & one-tap chapter pre-synthesis**, and a **multi-process zero-residue memory architecture**.

---

## Screenshots

<div align="center">
  <table>
    <tr>
      <td align="center"><img src="docs/screenshots/bookshelf.png" width="165" alt="Bookshelf" /><br /><sub><b>Bookshelf</b></sub></td>
      <td align="center"><img src="docs/screenshots/reader_paper.png" width="165" alt="Warm Paper Reader" /><br /><sub><b>Warm Paper Reader</b></sub></td>
      <td align="center"><img src="docs/screenshots/reader_theater.png" width="165" alt="Immersive Theater" /><br /><sub><b>Immersive Theater</b></sub></td>
      <td align="center"><img src="docs/screenshots/voice_studio.png" width="165" alt="Voice Studio" /><br /><sub><b>Voice Studio</b></sub></td>
      <td align="center"><img src="docs/screenshots/model_hub.png" width="165" alt="Model Hub & Memory Guard" /><br /><sub><b>Model Hub & Guard</b></sub></td>
    </tr>
  </table>
</div>

---

## Key Features

### 1. Three-Tier Offline Voice Cloning Engines
Download only the tier(s) you need inside the in-app **Model Hub** (with HTTP Range resume, mirror support, and full preservation across APK updates):

| Engine Tier | Stack | Pack Size | Typical Speed (Snapdragon 8 Gen 3) | Best For |
|---|---|---|---|---|
| **Custom Fine-Tuned True-BERT (44.1 kHz)** | `10-Layer Pruned mBERT (INT8)` + `Multi-Speaker MeloTTS VITS (FP32)` + pure-Kotlin C0 G2P | ~321 MB | **RTF ~0.48–0.56** (~2× real-time), `7–14 ms` BERT, **0 ms speaker switch**, `623 MB` PSS | Studio-clean zero-metallic 44.1 kHz daily audiobook listening with context-aware prosody & instant multi-speaker switching |
| **Fast Clone (Zero-Shot)** | `Matcha-TTS (3-step)` + `Vocos 22kHz` + `OpenVoice V2 (ONNX XNNPACK)` | ~263 MB | **RTF ~0.48–0.51** (~2× real-time), `57 ms` voice clone | Instant zero-shot cloning from any short voice clip |
| **0.6B Light Studio** | `Qwen3-TTS-0.6B-Base (Q4_K_M)` via custom `qwentts.cpp` + `ggml` | ~884 MB | Low-memory ARM64 `i8mm + CPU_REPACK` | Balanced multilingual expressiveness on 8 GB RAM devices |
| **1.7B Flagship Theater** | `Qwen3-TTS-1.7B-Base (Q4_K_M)` + `12Hz Tokenizer (Q8_0)` | ~1.51 GB | **RTF ~0.95**, `394 ms` first chunk | Studio-grade timbre, breathing details & 10-language cross-lingual cloning (pair with *Cache Chapter*) |

### 2. Local Chapter Audio Cache & One-Tap "Cache Chapter"
- Every played sentence is automatically cached atomically as 24 kHz mono PCM WAV under app-private storage (600 MB LRU cap, isolated by book, chapter, engine tier, assigned voice, and language).
- **Cache HIT**: Plays in **< 3 ms** with **0% TTS CPU** and zero inference RAM — instant seeking and zero battery drain.
- **One-Tap "Cache Chapter"**: Background pre-synthesis pill directly on the Reader bar lets you pre-render an entire chapter (with live progress and pause/resume preservation) for completely effortless offline listening — even with the 1.7B Flagship model.

### 3. Multi-Process Zero-Residue Memory Architecture
Heavy inference never bloats the main reading process:

```mermaid
flowchart TD
    UI[":main Process (~85 MB)<br/>Jetpack Compose Bookshelf · Studio · Reader<br/>Room DB · AudioTrack · ChapterAudioCache"]
    PURIFY[":purify Process (Ephemeral)<br/>MediaExtractor · GTCRN Denoise · Silero VAD<br/>Optional SenseVoice ASR → killProcess() = 0 MB"]
    DIRECTOR[":director Process (Ephemeral)<br/>Optional Qwen3-0.6B AI Cast Director<br/>Disambiguates complex multi-party dialogue → 0 MB"]
    TTS[":tts Process (mediaPlayback FGS)<br/>Mutually Exclusive Fast Clone OR Qwen3-TTS<br/>Perf-core pinned · Auto-kills after 60s idle → 0 MB"]

    UI -- "Voice capture / import" --> PURIFY
    UI -- "Optional cast refine" --> DIRECTOR
    UI -- "AIDL streaming PCM (24 kHz)" --> TTS
    UI -- "Cache HIT (< 3 ms, 0% TTS CPU)" --> CACHE[(files/audio_cache/<br/>600 MB LRU WAV)]
```

- **3-Section Voice Library & Instant Switching**:
  - **Voice Studio** clearly separates **Built-in Fine-Tuned Offline Voices (SID 0 / SID 1, 0 ms switch)**, **Locally Recorded Voices (Internal / Mic)**, and **Locally Imported Voices**.
  - **Reader Quick Voice Switcher**: Switch live between *Per-Character Cast Mode*, *Built-in Voice 0*, and *Built-in Voice 1* directly inside the Reader tune sheet.
  - **Auto-Cast Integration**: Book import & one-tap auto-assign automatically include built-in offline voices alongside user voices while avoiding narrator/lead-role collisions.
  - See [End-to-End True-BERT Multi-Speaker VoiceForge Guide](docs/VOICEFORGE_BERT_VITS_GUIDE.md) for the complete distillation, training, C0 520-sentence 100% G2P alignment, and Android deployment pipeline.

### 4. Voice Studio & Multi-Cast Drama Reader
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
| **Fast Clone** (`Matcha + Vocos + OpenVoice V2 XNNPACK`) | `57 ms` (`openvoice_se.bin`) | `4.80 s` for `9.93 s` audio (`base 0.71 s` + `OV 4.08 s`) | **0.483** (2.07× real-time) | **729 MB** |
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
├── core-cast-analyzer/      # Zero-model FastCastScanner + optional local Qwen3-0.6B Director
├── core-audio-purify/       # Ephemeral :purify process (MediaExtractor, GTCRN, Silero VAD, SenseVoice)
├── core-tts-native/         # :tts daemon (FastCloneTtsEngine + QwenTtsBridge JNI + CMake/NDK)
├── third-party-sherpa/      # Gradle wrapper module for sherpa-onnx Android AAR
└── third_party/qwentts.cpp/ # Customized qwentts.cpp + ggml with ARM64 Android optimizations (MIT)
```

---

## Build from Source

### Prerequisites
- **JDK 17**
- **Android SDK** (compileSdk `35`, minSdk `29`)
- **Android NDK `27.2.12479018`** & **CMake `3.22.1`**

### Build Commands
```bash
git clone https://github.com/zhaoyibo2014/VoiceRead.git
cd VoiceRead

# Create local.properties pointing to your Android SDK if needed:
# echo "sdk.dir=/path/to/Android/sdk" > local.properties

# Build arm64-v8a Release APK (~19 MB)
./gradlew :app:assembleRelease
```

The built APK will be output to:
`app/build/outputs/apk/release/app-release.apk`

> Pre-built APKs are also available on the [GitHub Releases](https://github.com/zhaoyibo2014/VoiceRead/releases) page.

---

## Third-Party Acknowledgments & Model Licenses

VoiceRead's own application code is released under the **MIT License** ([LICENSE](LICENSE)).

This project builds upon outstanding open-source work:
- **[qwentts.cpp](https://github.com/Serveurperso/qwentts.cpp)** & **[ggml](https://github.com/ggml-org/ggml)** — MIT License
- **[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)** — Apache-2.0 License
- **[ONNX Runtime](https://github.com/microsoft/onnxruntime)** — MIT License
- **[OpenVoice V2](https://github.com/myshell-ai/OpenVoice)** & **[voiceclonnx/openvoice-v2](https://huggingface.co/voiceclonnx/openvoice-v2)** — MIT License

> **Note on On-Demand Downloaded Models**: Voice models are **not bundled** in this repository and are downloaded directly by users from upstream repositories inside the app. Each model remains subject to its respective upstream license (e.g., Qwen3-TTS: Apache-2.0; OpenVoice V2: MIT; DataBaker Chinese dataset used by `matcha-icefall-zh-baker`: non-commercial use). Please respect all model licenses and voice consent laws in your jurisdiction.
