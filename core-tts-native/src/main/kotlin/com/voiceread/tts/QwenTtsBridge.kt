package com.voiceread.tts

interface NativeChunkCallback {
    fun onAudioChunk(samples: FloatArray): Boolean
}

object QwenTtsBridge {
    init {
        System.loadLibrary("qwentts_jni")
    }

    external fun nativeInit(talkerPath: String, codecPath: String, codecChunkSec: Float): Long

    external fun nativeExtractVoiceRefToFiles(
        handle: Long,
        refAudio24k: FloatArray,
        outSpkPath: String,
        outCodesPath: String
    ): Boolean

    external fun nativeSynthesizeStream(
        handle: Long,
        text: String,
        lang: String,
        spkEmbPath: String?,
        refCodesPath: String?,
        refText: String?,
        fallbackAudio24k: FloatArray?,
        maxTokens: Int,
        repPenalty: Float,
        callback: NativeChunkCallback
    ): Int

    external fun nativeCancel(handle: Long)
    external fun nativeFree(handle: Long)
    external fun nativeLastError(): String
    external fun nativePinPerfCores()
}
