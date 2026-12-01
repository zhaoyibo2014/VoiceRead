package com.voiceread.tts

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * OpenVoice V2 端侧纯 Kotlin 高速信号处理工具：
 *  - 与上游 spectrogram_torch 严格对齐的 1024-pt STFT（22050Hz, hop=256, periodic Hann, reflect-pad 384, 线性幅度 sqrt(Re^2+Im^2+1e-6)）
 *  - 44.1kHz → 22.05kHz 抗混叠 2:1 降采样（零相位 FIR 低通）
 *  - 24kHz ↔ 22.05kHz Catmull-Rom 三次插值重采样
 *  - 参考音频静音裁切与分段能量归一（供 tone_ref_encoder 提取稳定 256 维音色向量）
 */
internal object OpenVoiceDsp {
    const val OPENVOICE_SR = 22050
    const val OUTPUT_SR = 24000
    const val N_FFT = 1024
    const val HOP_SIZE = 256
    const val PAD = (N_FFT - HOP_SIZE) / 2 // 384
    const val SPEC_BINS = N_FFT / 2 + 1    // 513

    private val HANN_WINDOW = FloatArray(N_FFT) { n ->
        (0.5 * (1.0 - cos(2.0 * PI * n / N_FFT))).toFloat()
    }

    private val BIT_REV = IntArray(N_FFT).also { table ->
        val bits = 10 // log2(1024)
        for (i in 0 until N_FFT) {
            var x = i
            var r = 0
            for (b in 0 until bits) {
                r = (r shl 1) or (x and 1)
                x = x ushr 1
            }
            table[i] = r
        }
    }

    private val COS_TAB = FloatArray(N_FFT / 2) { k -> cos(2.0 * PI * k / N_FFT).toFloat() }
    private val SIN_TAB = FloatArray(N_FFT / 2) { k -> (-sin(2.0 * PI * k / N_FFT)).toFloat() }

    // 9-tap 零相位低通抗混叠 FIR（截止 ~0.44 Nyquist），专用于 44.1kHz → 22.05kHz 2:1 降采样
    private val DECIM2_FIR = floatArrayOf(
        -0.0145f, 0.0f, 0.0955f, 0.2500f, 0.3380f, 0.2500f, 0.0955f, 0.0f, -0.0145f
    )

    data class SpecTensor(
        val numFrames: Int,
        val data: FloatArray
    )

    /**
     * 计算 (1, T, 513) 线性幅度谱，供 tone_ref_encoder.onnx 输入。
     */
    fun computeSpecBTF(audio22k: FloatArray): SpecTensor {
        val padded = reflectPadAudio(audio22k)
        val numFrames = 1 + (padded.size - N_FFT) / HOP_SIZE
        val out = FloatArray(numFrames * SPEC_BINS)
        val re = FloatArray(N_FFT)
        val im = FloatArray(N_FFT)

        for (t in 0 until numFrames) {
            val base = t * HOP_SIZE
            for (n in 0 until N_FFT) {
                re[n] = padded[base + n] * HANN_WINDOW[n]
                im[n] = 0f
            }
            fft1024InPlace(re, im)
            val rowOff = t * SPEC_BINS
            for (k in 0 until SPEC_BINS) {
                val r = re[k]
                val ii = im[k]
                out[rowOff + k] = sqrt(r * r + ii * ii + 1e-6f)
            }
        }
        return SpecTensor(numFrames, out)
    }

    /**
     * 计算 (1, 513, T) 线性幅度谱，供 tone_converter_q8.onnx 输入。
     */
    fun computeSpecBFT(audio22k: FloatArray): SpecTensor {
        val padded = reflectPadAudio(audio22k)
        val numFrames = 1 + (padded.size - N_FFT) / HOP_SIZE
        val out = FloatArray(SPEC_BINS * numFrames)
        val re = FloatArray(N_FFT)
        val im = FloatArray(N_FFT)

        for (t in 0 until numFrames) {
            val base = t * HOP_SIZE
            for (n in 0 until N_FFT) {
                re[n] = padded[base + n] * HANN_WINDOW[n]
                im[n] = 0f
            }
            fft1024InPlace(re, im)
            for (k in 0 until SPEC_BINS) {
                val r = re[k]
                val ii = im[k]
                out[k * numFrames + t] = sqrt(r * r + ii * ii + 1e-6f)
            }
        }
        return SpecTensor(numFrames, out)
    }

    private fun reflectPadAudio(src: FloatArray): FloatArray {
        val safeSrc = if (src.size < HOP_SIZE * 2) {
            FloatArray(HOP_SIZE * 2).also { dst -> src.copyInto(dst, 0, 0, src.size) }
        } else {
            src
        }
        val n = safeSrc.size
        val out = FloatArray(n + PAD * 2)
        for (i in 0 until PAD) {
            out[i] = safeSrc[reflectIdx(i - PAD, n)]
        }
        safeSrc.copyInto(out, PAD, 0, n)
        for (i in 0 until PAD) {
            out[PAD + n + i] = safeSrc[reflectIdx(n + i, n)]
        }
        return out
    }

    private fun reflectIdx(idx: Int, len: Int): Int {
        if (len <= 1) return 0
        var p = idx
        val maxIdx = len - 1
        while (p < 0 || p > maxIdx) {
            if (p < 0) p = -p
            if (p > maxIdx) p = 2 * maxIdx - p
        }
        return p
    }

    private fun fft1024InPlace(re: FloatArray, im: FloatArray) {
        for (i in 0 until N_FFT) {
            val j = BIT_REV[i]
            if (j > i) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        var len = 2
        while (len <= N_FFT) {
            val half = len ushr 1
            val step = N_FFT / len
            var i = 0
            while (i < N_FFT) {
                var tw = 0
                for (j in 0 until half) {
                    val wr = COS_TAB[tw]
                    val wi = SIN_TAB[tw]
                    val uIdx = i + j
                    val vIdx = uIdx + half
                    val vr = re[vIdx]
                    val vi = im[vIdx]
                    val tr = wr * vr - wi * vi
                    val ti = wr * vi + wi * vr
                    re[vIdx] = re[uIdx] - tr
                    im[vIdx] = im[uIdx] - ti
                    re[uIdx] += tr
                    im[uIdx] += ti
                    tw += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    /** 44.1kHz → 22.05kHz 抗混叠降采样 */
    fun downsample2x(src: FloatArray): FloatArray {
        val outLen = src.size / 2
        if (outLen <= 0) return FloatArray(0)
        val out = FloatArray(outLen)
        val n = src.size
        val halfTap = DECIM2_FIR.size / 2
        for (i in 0 until outLen) {
            val center = i * 2
            var acc = 0f
            for (k in DECIM2_FIR.indices) {
                val idx = (center + k - halfTap).coerceIn(0, n - 1)
                acc += src[idx] * DECIM2_FIR[k]
            }
            out[i] = acc
        }
        return out
    }

    /** 高保真 4 点 Catmull-Rom 三次插值重采样 */
    fun resampleCubic(src: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (src.isEmpty() || srcRate == dstRate) return src
        if (srcRate == dstRate * 2) return downsample2x(src)
        val outLen = ((src.size.toLong() * dstRate) / srcRate).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val last = src.size - 1
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i1 = pos.toInt().coerceIn(0, last)
            val t = (pos - i1).toFloat()
            val y0 = src[(i1 - 1).coerceAtLeast(0)]
            val y1 = src[i1]
            val y2 = src[(i1 + 1).coerceAtMost(last)]
            val y3 = src[(i1 + 2).coerceAtMost(last)]
            val a0 = -0.5f * y0 + 1.5f * y1 - 1.5f * y2 + 0.5f * y3
            val a1 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3
            val a2 = -0.5f * y0 + 0.5f * y2
            val a3 = y1
            out[i] = ((a0 * t + a1) * t + a2) * t + a3
        }
        return out
    }

    /**
     * 从参考音频（22.05kHz）中剔除静音并切分为若干 2~5 秒有效人声片段，
     * 避免静音拉偏 tone_ref_encoder 音色特征，也避免超长音频引发大内存。
     */
    fun extractActiveRefSegments(audio22k: FloatArray, maxTotalSec: Float = 16f): List<FloatArray> {
        if (audio22k.isEmpty()) return emptyList()
        var peak = 0f
        for (v in audio22k) {
            val a = abs(v)
            if (a > peak) peak = a
        }
        if (peak < 1e-5f) return emptyList()

        val scale = 0.90f / peak
        val norm = FloatArray(audio22k.size) { (audio22k[it] * scale).coerceIn(-1f, 1f) }

        val frameLen = OPENVOICE_SR / 20 // 50ms
        val numFrames = norm.size / frameLen
        val thresh = 0.025f
        val active = ArrayList<FloatArray>()
        val collected = FloatArray(minOf(norm.size, (OPENVOICE_SR * maxTotalSec).toInt()))
        var writePos = 0

        for (f in 0 until numFrames) {
            val start = f * frameLen
            var energy = 0.0
            for (k in 0 until frameLen) {
                val s = norm[start + k]
                energy += s * s
            }
            val rms = sqrt(energy / frameLen).toFloat()
            if (rms >= thresh) {
                val copyLen = minOf(frameLen, collected.size - writePos)
                if (copyLen > 0) {
                    norm.copyInto(collected, writePos, start, start + copyLen)
                    writePos += copyLen
                }
                if (writePos >= collected.size) break
            }
        }

        val speech = if (writePos >= OPENVOICE_SR / 2) {
            collected.copyOf(writePos)
        } else {
            norm.copyOf(minOf(norm.size, (OPENVOICE_SR * maxTotalSec).toInt()))
        }

        val segMax = OPENVOICE_SR * 5 // 每段最多 5 秒
        var off = 0
        while (off < speech.size) {
            val end = minOf(off + segMax, speech.size)
            if (end - off >= OPENVOICE_SR / 2 || active.isEmpty()) {
                active.add(speech.copyOfRange(off, end))
            }
            off = end
        }
        return active
    }

    /** 有声书广播级响度归一 + 软膝限幅（防止过轻或削波失真），返回处理后 RMS */
    fun normalizeLoudnessInPlace(
        pcm: FloatArray,
        targetRms: Float = 0.16f,
        maxGain: Float = 5.5f,
        ceiling: Float = 0.95f
    ): Float {
        if (pcm.isEmpty()) return 0f
        var sumSq = 0.0
        for (v in pcm) sumSq += v * v
        val rawRms = sqrt(sumSq / pcm.size).toFloat()
        val gain = if (rawRms > 1e-4f) {
            (targetRms / rawRms).coerceIn(0.6f, maxGain)
        } else {
            1f
        }
        val knee = 0.84f
        val head = (ceiling - knee).coerceAtLeast(0.05f)
        var outSumSq = 0.0
        for (i in pcm.indices) {
            var s = pcm[i] * gain
            val a = abs(s)
            if (a > knee) {
                val excess = (a - knee) / head
                val limited = knee + head * (excess / (1f + excess))
                s = if (s >= 0f) limited else -limited
            }
            s = s.coerceIn(-ceiling, ceiling)
            pcm[i] = s
            outSumSq += s * s
        }
        return sqrt(outSumSq / pcm.size).toFloat()
    }
}
