package com.voiceread.purify

import com.voiceread.book.tr
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.floor

data class PcmAudio(
    val samples: FloatArray,
    val sampleRate: Int,
    val channels: Int = 1
)

/**
 * 零依赖轻量 WAV PCM 读写、线性重采样与安全峰值归一化工具。
 */
object WavCodec {
    fun readWav(file: File): PcmAudio {
        val bytes = BufferedInputStream(FileInputStream(file)).use { it.readBytes() }
        if (bytes.size < 44) error(tr("WAV 文件过短: ${file.name}", "WAV file too short: ${file.name}"))
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12
        var channels = 1
        var sampleRate = 16000
        var bitsPerSample = 16
        var dataOffset = -1
        var dataSize = 0

        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = bb.getInt(pos + 4)
            val contentStart = pos + 8
            if (chunkId == "fmt " && contentStart + 16 <= bytes.size) {
                channels = bb.getShort(contentStart + 2).toInt()
                sampleRate = bb.getInt(contentStart + 4)
                bitsPerSample = bb.getShort(contentStart + 14).toInt()
            } else if (chunkId == "data") {
                dataOffset = contentStart
                dataSize = minOf(chunkSize, bytes.size - contentStart)
                break
            }
            pos = contentStart + chunkSize + (chunkSize and 1)
        }
        if (dataOffset < 0 || dataSize <= 0) error(tr("未找到 WAV data 块: ${file.name}", "No WAV data chunk in ${file.name}"))

        val bytesPerSample = (bitsPerSample / 8).coerceAtLeast(1)
        val totalFrames = dataSize / (bytesPerSample * channels)
        val mono = FloatArray(totalFrames)
        var ptr = dataOffset
        for (f in 0 until totalFrames) {
            var acc = 0f
            for (c in 0 until channels) {
                val sample = when (bitsPerSample) {
                    16 -> bb.getShort(ptr) / 32768f
                    32 -> bb.getFloat(ptr)
                    else -> ((bytes[ptr].toInt() and 0xFF) - 128) / 128f
                }
                acc += sample
                ptr += bytesPerSample
            }
            mono[f] = acc / channels
        }
        return PcmAudio(mono, sampleRate, 1)
    }

    fun writeMonoWav16(file: File, samples: FloatArray, sampleRate: Int) {
        file.parentFile?.mkdirs()
        val dataBytes = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes + 36)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }.array()

        val pcm = ByteArray(dataBytes)
        for (i in samples.indices) {
            val s = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt()
            pcm[i * 2] = (s and 0xFF).toByte()
            pcm[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        FileOutputStream(file).use { fos ->
            fos.write(header)
            fos.write(pcm)
        }
    }

    fun resampleMono(input: FloatArray, origSr: Int, targetSr: Int): FloatArray {
        if (origSr == targetSr || input.isEmpty()) return input
        val ratio = origSr.toDouble() / targetSr.toDouble()
        val outLen = ((input.size.toDouble() * targetSr) / origSr).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        val maxIdx = input.size - 1
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = floor(srcPos).toInt().coerceIn(0, maxIdx)
            val idx1 = (idx0 + 1).coerceAtMost(maxIdx)
            val frac = (srcPos - idx0).toFloat()
            out[i] = input[idx0] * (1f - frac) + input[idx1] * frac
        }
        return out
    }

    fun peakNormalize(samples: FloatArray, targetPeak: Float = 0.89f): FloatArray {
        var maxAbs = 0f
        for (s in samples) {
            val a = abs(s)
            if (a > maxAbs) maxAbs = a
        }
        if (maxAbs < 0.005f) return samples
        val gain = targetPeak / maxAbs
        return FloatArray(samples.size) { (samples[it] * gain).coerceIn(-1f, 1f) }
    }
}
