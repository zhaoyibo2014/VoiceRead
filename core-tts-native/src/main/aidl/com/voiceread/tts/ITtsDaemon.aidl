package com.voiceread.tts;

import com.voiceread.tts.ITtsStreamCallback;

interface ITtsDaemon {
    boolean ensureModelLoaded(String talkerGgufPath, String codecGgufPath);
    boolean ensureFastModelLoaded(String fastModelDir);
    boolean extractVoiceLatents(String refWav24kPath, String outSpkEmbPath, String outRefCodesPath);
    void synthesizeStream(
        String text,
        String langCode,
        String spkEmbPath,
        String refCodesPath,
        String refText,
        String fallbackWav24kPath,
        int maxTokens,
        float repPenalty,
        ITtsStreamCallback callback
    );
    void cancelCurrent();
    void releaseAndKill();
    String getLastError();
}
