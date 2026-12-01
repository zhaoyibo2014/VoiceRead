package com.voiceread.purify

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class PitchGenderEstimatorTest {
    @Test
    fun testRealFemaleAndMaleAudioGenderDetection() {
        val femaleWav = File("/Users/zz/Documents/Read/output/douyin_foku_clone/04_selected_ref_24k.wav")
        val maleWav = File("/Users/zz/Documents/Read/models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/test_wavs/zh.wav")
        if (femaleWav.isFile) {
            val pcm = WavCodec.readWav(femaleWav)
            val res = PitchGenderEstimator.estimate(pcm.samples, pcm.sampleRate)
            println("Female sample (@塑料叉FOKU): gender=${res.gender}, F0=${res.medianF0Hz}Hz, voiced=${res.voicedFrameRatio}")
            assertEquals(DetectedVoiceGender.FEMALE, res.gender)
        }
        if (maleWav.isFile) {
            val pcm = WavCodec.readWav(maleWav)
            val res = PitchGenderEstimator.estimate(pcm.samples, pcm.sampleRate)
            println("Male sample (zh.wav): gender=${res.gender}, F0=${res.medianF0Hz}Hz, voiced=${res.voicedFrameRatio}")
            assertEquals(DetectedVoiceGender.MALE, res.gender)
        }
    }
}
