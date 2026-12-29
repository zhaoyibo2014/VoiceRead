-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class ai.onnxruntime.** { *; }
-keep class com.voiceread.tts.** { *; }
-keep interface com.voiceread.tts.** { *; }
-keepclassmembers class * implements com.voiceread.tts.NativeChunkCallback {
    public boolean onAudioChunk(float[]);
}
-keep class com.voiceread.purify.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
-dontwarn ai.onnxruntime.**

-keep class com.voiceread.cast.LocalDirector { *; }
