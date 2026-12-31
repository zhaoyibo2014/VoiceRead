# Mili-TTS on Android

VoiceRead includes three Mandarin Q8 voices and one shared Q4_1 yomi model. Fresh installs use Linxi for narration, Suqing for female roles and Luchuan for male roles. An existing explicit engine choice is preserved. In the reader, choose a single voice or return to per-character casting. The Mili setting is independent of the MeloTTS two-voice setting.

## Build the APK

Run `./gradlew :app:assembleRelease` from the project root. The `:core-tts-native:prepareMili` task fetches the [v0.2.0 files](https://huggingface.co/kevinzhow/mili-tts/tree/v0.2.0) into `core-tts-native/build/generated/miliAssets/mili/` and verifies [models.sha256](models.sha256). Offline builds require all four matching files there and the other Android dependencies in the build cache. Cleaning the module deletes that directory.

The APK ships the weights, ARM64 JNI library and [third-party notices](../src/main/assets/licenses/mili/). At first use the TTS process extracts and verifies the models in private storage (16.34 MiB). Its three voice handles share the Mandarin frontend and yomi model. Playback uses 24 kHz mono audio. Increment `MiliVoice.VERSION` whenever a model, frontend or synthesis change should invalidate cached audio.

## Rebuild the JNI library

The normal Gradle build uses `src/main/jniLibs/arm64-v8a/libvoiceread_mili.so`. To rebuild it on macOS or Linux with the NDK installed, set `ANDROID_HOME` or `ANDROID_NDK_HOME`, then run from the repository root with rustup installed.

```sh
rustup toolchain install 1.101.0 --profile minimal --target aarch64-linux-android
bash core-tts-native/mili/build-runtime.sh
./gradlew :app:assembleRelease
```

The script checks the source archives for [mili-tts](https://github.com/kevinzhow/mili-tts/tree/v0.2.0) and [chibi_tts_flutter](https://github.com/kevinzhow/chibi_tts_flutter/tree/025bf301ebbef8c6393328d8d6e7eb2060763461), applies [the frontend sharing patch](share-frontend.patch) and builds the Rust C API with locked dependencies. The JNI bridge accepts UTF-8 bytes and converts the runtime's PCM16 WAV output for the reader.
