package com.voiceread.tts;

interface ITtsStreamCallback {
    boolean onPcmChunk(in float[] pcm24k);
    void onComplete(int statusCode, String errorMessage);
}
