package com.voiceread.tts

import com.voiceread.book.tr
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * 端侧广播级有声书纯 Kotlin 因果 DSP 润色链（与 voiceforge/dsp_preview.py 1:1 严格对齐）：
 *  1. High-Pass Filter (80 Hz, Q=0.707) — 切掉直流偏置与低频隆隆声；
 *  2. Warmth Peaking EQ (280 Hz, +1.0..+1.3 dB, Q=1.0) — 补回人声胸腔温润质感；
 *  3. Causal Dynamic De-esser (6.5 kHz 带通侧链, Q=1.8, 2ms 块 RMS 包络, 3ms/40ms 启释) — 仅在齿音爆发时动态压制；
 *  4. Air Roll-off High-Shelf (7.8/8.0 kHz, -2.5..-4.5 dB, Q=0.707) — 压低神经声码器高频颗粒感；
 *  5. ITU-R BS.1770-4 K-weighted 响度对齐 (-18.0 LUFS) + tanh 软膝防削波限幅 (ceiling=0.94)。
 *
 * 全链路采用 Double 精度 Direct Form II Transposed Biquad，支持 24kHz / 44.1kHz 等任意采样率零失真处理。
 */
enum class DspPreset(
    val id: String,
    val displayName: String,
    val shortDescription: String,
    val hpfHz: Double = 80.0,
    val hpfQ: Double = 0.707,
    val warmthHz: Double = 280.0,
    val warmthGainDb: Double = 1.3,
    val warmthQ: Double = 1.0,
    val deessHz: Double = 6500.0,
    val deessQ: Double = 1.8,
    val deessDynamicOffsetDb: Double = 5.5,
    val deessMaxReductionDb: Double = 3.5,
    val deessRatio: Double = 3.0,
    val deessAttackMs: Double = 3.0,
    val deessReleaseMs: Double = 40.0,
    val highShelfHz: Double = 7800.0,
    val highShelfGainDb: Double = -4.5,
    val highShelfQ: Double = 0.707,
    val targetLufs: Double = -18.0,
    val softKnee: Double = 0.88,
    val softCeiling: Double = 0.94,
    val bypassEqDeess: Boolean = false
) {
    WARM_GUARD(
        id = "warm_guard",
        displayName = tr("温润护耳", "Warm"),
        shortDescription = tr("默认推荐 · 柔化齿音与高频颗粒，长听不累耳", "Default · softens sibilance for long listening"),
        warmthGainDb = 1.3,
        deessMaxReductionDb = 3.5,
        highShelfHz = 7800.0,
        highShelfGainDb = -4.5
    ),
    CLEAR_BRIGHT(
        id = "clear_bright",
        displayName = tr("清晰明亮", "Bright"),
        shortDescription = tr("轻度去齿音 · 保留更多明亮度与咬字细节", "Light de-essing · keeps more detail"),
        warmthGainDb = 1.0,
        deessMaxReductionDb = 2.5,
        highShelfHz = 8000.0,
        highShelfGainDb = -2.5
    ),
    RAW_BYPASS(
        id = "raw",
        displayName = tr("原始直出", "Raw"),
        shortDescription = tr("关闭 EQ 与去齿音 · 仅做 -18 LUFS 响度对齐与防削波", "No EQ or de-essing · loudness levelling only"),
        bypassEqDeess = true
    );

    companion object {
        fun fromId(id: String?): DspPreset =
            entries.firstOrNull { it.id == id } ?: WARM_GUARD
    }
}

object AudioDspPostProcessor {
    private const val MIN_GAIN_LINEAR = 0.15
    private const val MAX_GAIN_LINEAR = 5.0 // <= +14 dB，避免静音底噪被误拉升

    internal data class BiquadCoeffs(
        val b0: Double,
        val b1: Double,
        val b2: Double,
        val a1: Double,
        val a2: Double
    )

    /**
     * 对整句单声道 PCM 执行完整因果 DSP 润色链，返回新数组（不修改入参，避免污染原始缓存）。
     */
    fun process(
        pcm: FloatArray,
        sampleRate: Int,
        preset: DspPreset = DspPreset.WARM_GUARD
    ): FloatArray {
        if (pcm.isEmpty() || sampleRate <= 0) return pcm.copyOf()

        val x = DoubleArray(pcm.size) { pcm[it].toDouble() }
        if (!preset.bypassEqDeess) {
            // 1. HPF 80 Hz
            if (preset.hpfHz < sampleRate * 0.45) {
                applyBiquadInPlace(x, designHpf(preset.hpfHz, preset.hpfQ, sampleRate))
            }
            // 2. Warmth Peaking EQ 280 Hz
            if (preset.warmthHz < sampleRate * 0.45 && abs(preset.warmthGainDb) > 1e-4) {
                applyBiquadInPlace(
                    x,
                    designPeaking(preset.warmthHz, preset.warmthGainDb, preset.warmthQ, sampleRate)
                )
            }
            // 3. Causal Dynamic De-esser (6.5 kHz)
            applyCausalDeesserInPlace(x, sampleRate, preset)
            // 4. Air Roll-off High-Shelf (7.8 / 8.0 kHz)
            val hsFc = minOf(preset.highShelfHz, sampleRate * 0.44)
            if (hsFc > 100.0 && abs(preset.highShelfGainDb) > 1e-4) {
                applyBiquadInPlace(
                    x,
                    designHighShelf(hsFc, preset.highShelfGainDb, preset.highShelfQ, sampleRate)
                )
            }
        }

        // 5. K-weighted Loudness Alignment (-18.0 LUFS) + tanh Soft Limiter
        val measuredLufs = measureKWeightedLufs(x, sampleRate)
        val gain = if (measuredLufs.isFinite() && measuredLufs > -65.0) {
            10.0.pow((preset.targetLufs - measuredLufs) / 20.0).coerceIn(MIN_GAIN_LINEAR, MAX_GAIN_LINEAR)
        } else {
            1.0
        }

        val knee = preset.softKnee
        val ceiling = preset.softCeiling
        val headroom = (ceiling - knee).coerceAtLeast(1e-3)
        val out = FloatArray(x.size)
        for (i in x.indices) {
            var s = x[i] * gain
            val a = abs(s)
            if (a > knee) {
                val limited = knee + headroom * tanh((a - knee) / headroom)
                s = if (s >= 0.0) limited else -limited
            }
            out[i] = s.coerceIn(-ceiling, ceiling).toFloat()
        }
        return out
    }

    /**
     * 轻度静音边沿裁切（保留前后 [keepEdgeMs] 自然余韵）+ 首尾 [fadeMs] 余弦淡入淡出，消除句间爆音。
     */
    fun trimEdgesAndFade(
        pcm: FloatArray,
        sampleRate: Int,
        threshold: Float = 0.004f,
        keepEdgeMs: Int = 20,
        fadeMs: Int = 10
    ): FloatArray {
        if (pcm.isEmpty() || sampleRate <= 0) return pcm
        val n = pcm.size
        var first = 0
        while (first < n && abs(pcm[first]) < threshold) first++
        if (first >= n) {
            // 全静音兜底：只做淡入淡出直接返回
            val copy = pcm.copyOf()
            applyCosineFadeInPlace(copy, sampleRate, fadeMs)
            return copy
        }
        var last = n - 1
        while (last > first && abs(pcm[last]) < threshold) last--

        val keepSamples = (sampleRate.toLong() * keepEdgeMs / 1000L).toInt()
        val start = (first - keepSamples).coerceAtLeast(0)
        val end = (last + 1 + keepSamples).coerceAtMost(n)
        val trimmed = pcm.copyOfRange(start, end)
        applyCosineFadeInPlace(trimmed, sampleRate, fadeMs)
        return trimmed
    }

    fun applyCosineFadeInPlace(pcm: FloatArray, sampleRate: Int, fadeMs: Int = 10) {
        if (pcm.size < 4 || sampleRate <= 0 || fadeMs <= 0) return
        val fadeSamples = minOf((sampleRate.toLong() * fadeMs / 1000L).toInt(), pcm.size / 2)
        if (fadeSamples <= 1) return
        val lastIdx = pcm.size - 1
        for (i in 0 until fadeSamples) {
            val w = (0.5 * (1.0 - cos(PI * i / fadeSamples))).toFloat()
            pcm[i] *= w
            pcm[lastIdx - i] *= w
        }
    }

    /**
     * ITU-R BS.1770-4 K-weighted 近似综合响度测量（支持任意采样率，短句亦自动回退活跃帧统计）。
     */
    fun measureKWeightedLufs(samples: DoubleArray, sampleRate: Int): Double {
        if (samples.isEmpty() || sampleRate <= 0) return Double.NEGATIVE_INFINITY
        // Stage 1: Head-effect high-shelf (~1681.97 Hz, +4.0 dB, Q=0.707175)
        // Stage 2: RLB high-pass (~38.135 Hz, Q=0.500327)
        val kw = samples.copyOf()
        val preShelfFc = minOf(1681.974450955533, sampleRate * 0.44)
        applyBiquadInPlace(kw, designHighShelf(preShelfFc, 3.999843853973347, 0.7071752369554196, sampleRate))
        applyBiquadInPlace(kw, designHpf(38.13547087602444, 0.5003270373238773, sampleRate))

        val blockLen = maxOf(1, (sampleRate * 0.4).toInt()) // 400ms BS.1770 block
        val hopLen = maxOf(1, (sampleRate * 0.1).toInt())   // 100ms hop (75% overlap)

        if (kw.size < blockLen) {
            // 短句 (< 400ms)：按 20ms 活跃帧计算 K-weighted 响度
            val win = maxOf(1, sampleRate / 50)
            val energies = ArrayList<Double>()
            var pos = 0
            while (pos < kw.size) {
                val end = minOf(pos + win, kw.size)
                var sum = 0.0
                for (i in pos until end) sum += kw[i] * kw[i]
                val ms = sum / (end - pos)
                val lufs = -0.691 + 10.0 * log10(ms + 1e-12)
                if (lufs > -70.0) energies.add(ms)
                pos = end
            }
            if (energies.isEmpty()) return Double.NEGATIVE_INFINITY
            val meanMs = energies.average()
            return -0.691 + 10.0 * log10(meanMs + 1e-12)
        }

        val blockEnergies = ArrayList<Double>()
        var off = 0
        while (off + blockLen <= kw.size) {
            var sum = 0.0
            for (i in off until off + blockLen) {
                val v = kw[i]
                sum += v * v
            }
            val ms = sum / blockLen
            val blockLufs = -0.691 + 10.0 * log10(ms + 1e-12)
            if (blockLufs > -70.0) {
                blockEnergies.add(ms)
            }
            off += hopLen
        }
        if (blockEnergies.isEmpty()) return Double.NEGATIVE_INFINITY

        val absMean = blockEnergies.average()
        val relThreshLufs = -0.691 + 10.0 * log10(absMean + 1e-12) - 10.0
        val gated = blockEnergies.filter { (-0.691 + 10.0 * log10(it + 1e-12)) >= relThreshLufs }
        val finalMean = if (gated.isNotEmpty()) gated.average() else absMean
        return -0.691 + 10.0 * log10(finalMean + 1e-12)
    }

    private fun applyCausalDeesserInPlace(x: DoubleArray, sampleRate: Int, preset: DspPreset) {
        if (preset.deessHz >= sampleRate * 0.45 || preset.deessMaxReductionDb <= 0.0) return
        val n = x.size
        val sib = x.copyOf()
        applyBiquadInPlace(sib, designBandpassCsg(preset.deessHz, preset.deessQ, sampleRate))

        val hop = maxOf(1, (sampleRate * 0.002).toInt()) // 2 ms chunked RMS
        val nFrames = maxOf(1, (n + hop - 1) / hop)
        val frameRms = DoubleArray(nFrames)
        val fullDb = DoubleArray(nFrames)
        var maxFullDb = Double.NEGATIVE_INFINITY

        for (f in 0 until nFrames) {
            val start = f * hop
            val end = minOf(start + hop, n)
            var sibSq = 0.0
            var fullSq = 0.0
            for (i in start until end) {
                sibSq += sib[i] * sib[i]
                fullSq += x[i] * x[i]
            }
            // 与 Python np.pad 对齐：分母使用 hop
            frameRms[f] = sqrt(sibSq / hop + 1e-12)
            val fdb = 20.0 * log10(sqrt(fullSq / hop + 1e-12))
            fullDb[f] = fdb
            if (fdb > maxFullDb) maxFullDb = fdb
        }

        val fps = sampleRate.toDouble() / hop.toDouble()
        val aAtt = exp(-1.0 / maxOf(1e-6, (preset.deessAttackMs / 1000.0) * fps))
        val aRel = exp(-1.0 / maxOf(1e-6, (preset.deessReleaseMs / 1000.0) * fps))
        val envDb = DoubleArray(nFrames)
        var cur = frameRms[0]
        for (i in 0 until nFrames) {
            val v = frameRms[i]
            cur = if (v > cur) {
                aAtt * cur + (1.0 - aAtt) * v
            } else {
                aRel * cur + (1.0 - aRel) * v
            }
            envDb[i] = 20.0 * log10(cur + 1e-12)
        }

        val activeEnvDb = ArrayList<Double>(nFrames)
        val activeCutoff = maxFullDb - 30.0
        for (i in 0 until nFrames) {
            if (fullDb[i] > activeCutoff) activeEnvDb.add(envDb[i])
        }
        if (activeEnvDb.isEmpty()) return

        activeEnvDb.sort()
        val mid = activeEnvDb.size / 2
        val medianDb = if (activeEnvDb.size % 2 == 1) {
            activeEnvDb[mid]
        } else {
            0.5 * (activeEnvDb[mid - 1] + activeEnvDb[mid])
        }
        val threshDb = medianDb + preset.deessDynamicOffsetDb
        val slope = 1.0 - 1.0 / preset.deessRatio
        val gainFrames = DoubleArray(nFrames) { f ->
            val over = (envDb[f] - threshDb).coerceAtLeast(0.0)
            val grDb = (over * slope).coerceIn(0.0, preset.deessMaxReductionDb)
            10.0.pow(-grDb / 20.0)
        }

        for (i in 0 until n) {
            val pos = i.toDouble() / hop.toDouble()
            val idx0 = pos.toInt().coerceIn(0, nFrames - 1)
            val idx1 = (idx0 + 1).coerceAtMost(nFrames - 1)
            val frac = pos - idx0
            val g = gainFrames[idx0] + (gainFrames[idx1] - gainFrames[idx0]) * frac
            x[i] -= (1.0 - g) * sib[i]
        }
    }

    internal fun applyBiquadInPlace(x: DoubleArray, c: BiquadCoeffs) {
        var z1 = 0.0
        var z2 = 0.0
        val b0 = c.b0
        val b1 = c.b1
        val b2 = c.b2
        val a1 = c.a1
        val a2 = c.a2
        for (i in x.indices) {
            val inp = x[i]
            val out = b0 * inp + z1
            z1 = b1 * inp - a1 * out + z2
            z2 = b2 * inp - a2 * out
            x[i] = out
        }
    }

    internal fun designHpf(fc: Double, q: Double, sr: Int): BiquadCoeffs {
        val w0 = 2.0 * PI * fc / sr
        val c = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val b0 = (1.0 + c) * 0.5
        val b1 = -(1.0 + c)
        val b2 = (1.0 + c) * 0.5
        val a0 = 1.0 + alpha
        val a1 = -2.0 * c
        val a2 = 1.0 - alpha
        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    internal fun designPeaking(fc: Double, gainDb: Double, q: Double, sr: Int): BiquadCoeffs {
        val aAmp = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * fc / sr
        val c = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val b0 = 1.0 + alpha * aAmp
        val b1 = -2.0 * c
        val b2 = 1.0 - alpha * aAmp
        val a0 = 1.0 + alpha / aAmp
        val a1 = -2.0 * c
        val a2 = 1.0 - alpha / aAmp
        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }

    internal fun designBandpassCsg(fc: Double, q: Double, sr: Int): BiquadCoeffs {
        val w0 = 2.0 * PI * fc / sr
        val c = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val a0 = 1.0 + alpha
        val a1 = -2.0 * c
        val a2 = 1.0 - alpha
        return BiquadCoeffs(alpha / a0, 0.0, -alpha / a0, a1 / a0, a2 / a0)
    }

    internal fun designHighShelf(fc: Double, gainDb: Double, q: Double, sr: Int): BiquadCoeffs {
        val aAmp = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * fc / sr
        val c = cos(w0)
        val alpha = sin(w0) / (2.0 * q)
        val sq = sqrt(aAmp)
        val b0 = aAmp * ((aAmp + 1.0) + (aAmp - 1.0) * c + 2.0 * sq * alpha)
        val b1 = -2.0 * aAmp * ((aAmp - 1.0) + (aAmp + 1.0) * c)
        val b2 = aAmp * ((aAmp + 1.0) + (aAmp - 1.0) * c - 2.0 * sq * alpha)
        val a0 = (aAmp + 1.0) - (aAmp - 1.0) * c + 2.0 * sq * alpha
        val a1 = 2.0 * ((aAmp - 1.0) - (aAmp + 1.0) * c)
        val a2 = (aAmp + 1.0) - (aAmp - 1.0) * c - 2.0 * sq * alpha
        return BiquadCoeffs(b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0)
    }
}
