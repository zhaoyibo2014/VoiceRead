package com.voiceread.purify

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.voiceread.book.tr
import java.io.File
import java.nio.ByteOrder

/**
 * 零 FFmpeg 依赖的纯 Android 原生音视频音轨抽取器（支持 MP4/MOV/M4A/MP3/AAC/OGG/WAV）。
 * 直接把任意媒体文件前 maxDurationSec 秒解码为单声道 FloatArray PCM。
 */
object MediaAudioExtractor {
    fun extractMonoPcm(file: File, maxDurationSec: Double = 45.0): PcmAudio {
        if (file.extension.equals("wav", ignoreCase = true)) {
            val wav = WavCodec.readWav(file)
            val maxSamples = (wav.sampleRate * maxDurationSec).toInt()
            return if (wav.samples.size > maxSamples) {
                wav.copy(samples = wav.samples.copyOf(maxSamples))
            } else wav
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = f
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) {
                error(tr("媒体文件中未找到音轨: ${file.name}", "No audio track found in ${file.name}"))
            }
            extractor.selectTrack(audioTrackIndex)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            val maxFrames = (sampleRate * maxDurationSec).toInt()
            val outSamples = FloatArray(maxFrames.coerceAtLeast(16000))
            var outCount = 0
            var inputDone = false
            var outputDone = false

            while (!outputDone && outCount < maxFrames) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)!!
                        val readSize = extractor.readSampleData(inBuf, 0)
                        if (readSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = extractor.sampleTime
                            codec.queueInputBuffer(inIndex, 0, readSize, pts, 0)
                            extractor.advance()
                            if (pts > (maxDurationSec * 1_000_000L).toLong()) {
                                inputDone = true
                            }
                        }
                    }
                }

                val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = newFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (newFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channels = newFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortBuf = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val totalShorts = shortBuf.remaining()
                            var sIdx = 0
                            while (sIdx + channels <= totalShorts && outCount < outSamples.size) {
                                var sum = 0f
                                for (c in 0 until channels) {
                                    sum += shortBuf.get(sIdx + c) / 32768f
                                }
                                outSamples[outCount++] = sum / channels
                                sIdx += channels
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            return PcmAudio(outSamples.copyOf(outCount), sampleRate, 1)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
