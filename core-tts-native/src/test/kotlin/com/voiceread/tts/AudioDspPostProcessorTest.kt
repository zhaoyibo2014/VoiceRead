package com.voiceread.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class AudioDspPostProcessorTest {

    private fun sineWave(freqHz: Double, sr: Int, durationSec: Double, amp: Double = 0.25): FloatArray {
        val n = (sr * durationSec).toInt()
        return FloatArray(n) { i -> (amp * sin(2.0 * PI * freqHz * i / sr)).toFloat() }
    }

    private fun rms(x: FloatArray, start: Int = 0, end: Int = x.size): Double {
        var sum = 0.0
        for (i in start until end) {
            val v = x[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / (end - start).coerceAtLeast(1))
    }

    @Test
    fun warmGuardAttenuatesHighFreqAirAndPreservesMidbandAt44100Hz() {
        val sr = 44100
        val mid = sineWave(1000.0, sr, 1.0, 0.20)
        val high = sineWave(9500.0, sr, 1.0, 0.20)
        val mix = FloatArray(mid.size) { mid[it] + high[it] }

        // Direct High-Shelf filter response check: 9.5kHz attenuated by ~4.5 dB vs raw
        val rawMid = DoubleArray(mid.size) { mid[it].toDouble() }
        val rawHigh = DoubleArray(high.size) { high[it].toDouble() }
        val hs = AudioDspPostProcessor.designHighShelf(7800.0, -4.5, 0.707, sr)
        AudioDspPostProcessor.applyBiquadInPlace(rawMid, hs)
        AudioDspPostProcessor.applyBiquadInPlace(rawHigh, hs)
        val midAfter = sqrt(rawMid.drop(sr / 10).map { it * it }.average())
        val highAfter = sqrt(rawHigh.drop(sr / 10).map { it * it }.average())
        val ratioDb = 20.0 * kotlin.math.log10(highAfter / midAfter)
        assertTrue("Expected >= 2.5 dB attenuation at 9.5kHz, got $ratioDb dB", ratioDb <= -2.5)

        // Full chain loudness alignment + limiter safety
        val out = AudioDspPostProcessor.process(mix, sr, DspPreset.WARM_GUARD)
        assertEquals(mix.size, out.size)
        val maxAbs = out.maxOf { abs(it) }
        assertTrue("Peak must respect soft ceiling 0.94, got $maxAbs", maxAbs <= 0.9401f)
        val lufs = AudioDspPostProcessor.measureKWeightedLufs(DoubleArray(out.size) { out[it].toDouble() }, sr)
        assertTrue("Expected loudness near -18 LUFS, got $lufs", lufs in -20.0..-16.0)
    }

    @Test
    fun hpfRemovesDcAndSubBassRumble() {
        val sr = 24000
        val n = sr
        val rumble = DoubleArray(n) { i -> 0.4 + 0.3 * sin(2.0 * PI * 30.0 * i / sr) }
        AudioDspPostProcessor.applyBiquadInPlace(rumble, AudioDspPostProcessor.designHpf(80.0, 0.707, sr))
        val tailMean = rumble.drop(sr / 4).average()
        assertTrue("DC offset should be removed by 80Hz HPF, got $tailMean", abs(tailMean) < 0.01)
    }

    @Test
    fun softLimiterCapsLoudSignalUnderCeiling() {
        val sr = 44100
        val loud = sineWave(440.0, sr, 0.8, 0.95)
        // Add sharp spike
        loud[sr / 2] = 3.5f
        val out = AudioDspPostProcessor.process(loud, sr, DspPreset.RAW_BYPASS)
        val peak = out.maxOf { abs(it) }
        assertTrue("Peak exceeded 0.94 ceiling: $peak", peak <= 0.9401f)
        assertTrue("Output should stay non-zero", rms(out) > 0.05)
    }

    @Test
    fun trimEdgesAndFadeKeeps20msMarginAndZeroEnds() {
        val sr = 44100
        val n = sr // 1s
        val pcm = FloatArray(n)
        // Put tone in [0.3s, 0.6s]
        val start = (sr * 0.3).toInt()
        val end = (sr * 0.6).toInt()
        for (i in start until end) {
            pcm[i] = (0.3 * sin(2.0 * PI * 500.0 * i / sr)).toFloat()
        }
        val trimmed = AudioDspPostProcessor.trimEdgesAndFade(pcm, sr, threshold = 0.004f, keepEdgeMs = 20, fadeMs = 10)
        // Expected length ~= 0.30s + 0.04s = 0.34s (~15000 samples)
        assertTrue("Trimmed length unexpected: ${trimmed.size}", trimmed.size in 14000..16000)
        assertEquals(0f, trimmed.first(), 1e-4f)
        assertEquals(0f, trimmed.last(), 1e-4f)
    }
}
