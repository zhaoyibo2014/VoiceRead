package com.voiceread.purify

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** UVR MDX-Net 9482. Process only the selected short voice references.
 * The mobile speech pipeline is mono, so both input channels carry the same audio. */
internal class VocalFilter(model: File) : Closeable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use {
        it.setIntraOpNumThreads(2)
        env.createSession(model.absolutePath, it)
    }
    private val n = 4096
    private val hop = 1024
    private val frames = 256
    private val plane = n / 2 * frames
    private val window = FloatArray(n) { (.5 - .5 * cos(2 * PI * it / n)).toFloat() }
    private val re = FloatArray(n)
    private val im = FloatArray(n)
    private val cosines = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sines = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val input = FloatArray(4 * plane)

    fun vocals(reference: FloatArray): FloatArray {
        val mono = WavCodec.resampleMono(reference, SPEECH_HZ, 44100)
        val out = FloatArray(mono.size)
        val norm = FloatArray(mono.size)
        val border = hop * 8
        val step = (frames - 1) * hop - 2 * border
        for (start in mono.indices step step) {
            for (frame in 0 until frames) {
                val base = start - border + frame * hop - n / 2
                im.fill(0f)
                for (k in 0 until n) re[k] = if (base + k in mono.indices) mono[base + k] * window[k] else 0f
                transform(false)
                for (bin in 0 until n / 2) {
                    val pos = bin * frames + frame
                    input[pos] = re[bin]
                    input[plane + pos] = im[bin]
                }
            }
            input.copyInto(input, 2 * plane, 0, 2 * plane)
            val output = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 4, 2048, 256)).use { tensor ->
                session.run(mapOf(session.inputNames.single() to tensor)).use { result ->
                    (result[0] as OnnxTensor).floatBuffer
                }
            }
            for (frame in 0 until frames) {
                val base = start - border + frame * hop - n / 2
                if (base + n <= start || base >= minOf(mono.size, start + step)) continue
                re[n / 2] = 0f
                im[n / 2] = 0f
                for (bin in 0 until n / 2) {
                    val pos = bin * frames + frame
                    re[bin] = (output[pos] + output[2 * plane + pos]) * .5f
                    im[bin] = (output[plane + pos] + output[3 * plane + pos]) * .5f
                    if (bin != 0) {
                        re[n - bin] = re[bin]
                        im[n - bin] = -im[bin]
                    }
                }
                transform(true)
                for (k in 0 until n) {
                    val index = base + k
                    if (index < start || index >= start + step || index >= mono.size) continue
                    out[index] += re[k] * window[k] / n
                    norm[index] += window[k] * window[k]
                }
            }
        }
        for (i in out.indices) out[i] /= norm[i].coerceAtLeast(.001f)
        return WavCodec.resampleMono(out, 44100, SPEECH_HZ)
    }

    // In-place radix-2 FFT. The inverse scale is applied in overlap-add above.
    private fun transform(inverse: Boolean) {
        for (i in 0 until n) {
            val j = Integer.reverse(i) ushr 20
            if (j > i) {
                val r = re[i]
                val m = im[i]
                re[i] = re[j]
                im[i] = im[j]
                re[j] = r
                im[j] = m
            }
        }
        var half = 1
        while (half < n) {
            val step = n / (2 * half)
            for (base in 0 until n step 2 * half) {
                for (i in 0 until half) {
                    val a = base + i
                    val b = a + half
                    val c = cosines[i * step]
                    val s = sines[i * step] * if (inverse) 1f else -1f
                    val r = re[b] * c - im[b] * s
                    val m = re[b] * s + im[b] * c
                    re[b] = re[a] - r
                    im[b] = im[a] - m
                    re[a] += r
                    im[a] += m
                }
            }
            half *= 2
        }
    }

    override fun close() = session.close()
}
