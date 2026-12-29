package com.voiceread.purify

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.voiceread.book.CoreText
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The short-clip importer and the full-video importer share one decoder. */
object MediaAudioExtractor {
    fun extractMonoPcm(file: File, maxDurationSec: Double = 45.0): PcmAudio {
        if (file.extension.equals("wav", true)) {
            val wav = WavCodec.readWav(file)
            return wav.copy(samples = wav.samples.copyOf(minOf(wav.samples.size, (wav.sampleRate * maxDurationSec).toInt())))
        }
        var result: FloatArray? = null
        var rate = 0
        var size = 0
        decode({ setDataSource(file.absolutePath) }, file.name) { samples, sr, _ ->
            if (result == null) {
                rate = sr
                result = FloatArray((rate * maxDurationSec).toInt())
            }
            val pcm = WavCodec.resampleMono(samples, sr, rate)
            val out = checkNotNull(result)
            val n = minOf(pcm.size, out.size - size)
            pcm.copyInto(out, size, 0, n)
            size += n
            size < out.size
        }
        check(size > 0)
        return PcmAudio(checkNotNull(result).copyOf(size), rate)
    }

    /** Stream directly from a granted content URI, without copying the video. */
    fun stream(context: Context, uri: Uri, consume: (FloatArray, Int, Long) -> Unit) {
        require(uri.scheme == "content")
        decode({ setDataSource(context, uri, null) }, "video") { samples, rate, durationUs ->
            consume(samples, rate, durationUs)
            true
        }
    }

    private fun decode(
        open: MediaExtractor.() -> Unit, name: String,
        consume: (FloatArray, Int, Long) -> Boolean
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.open()
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error(CoreText.MEDIA_NO_AUDIO.text(name))
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
            var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var encoding = AudioFormat.ENCODING_PCM_16BIT
            fun update(fmt: MediaFormat) {
                if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) encoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                require(rate in 8000..384000 && channels in 1..32)
            }
            update(format)
            fun emit(pcm: ByteBuffer): Boolean {
                pcm.order(ByteOrder.LITTLE_ENDIAN)
                val bytes = when (encoding) {
                    AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                    AudioFormat.ENCODING_PCM_8BIT -> 1
                    AudioFormat.ENCODING_DEFAULT, AudioFormat.ENCODING_PCM_16BIT -> 2
                    else -> error("Unsupported PCM format")
                }
                val mono = FloatArray(pcm.remaining() / (channels * bytes))
                for (i in mono.indices) {
                    var sum = 0f
                    repeat(channels) {
                        sum += when (encoding) {
                            AudioFormat.ENCODING_PCM_FLOAT -> pcm.float
                            AudioFormat.ENCODING_PCM_32BIT -> pcm.int / 2147483648f
                            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                                val lo = pcm.short.toInt() and 65535
                                (lo + (pcm.get().toInt() shl 16)) / 8388608f
                            }
                            AudioFormat.ENCODING_PCM_8BIT -> ((pcm.get().toInt() and 255) - 128) / 128f
                            else -> pcm.short / 32768f
                        }
                    }
                    mono[i] = if (sum.isFinite()) (sum / channels).coerceIn(-1f, 1f) else 0f
                }
                return mono.isEmpty() || consume(mono, rate, duration)
            }

            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val buffer = ByteBuffer.allocateDirect(1024 * 1024)
                while (true) {
                    buffer.clear()
                    val n = extractor.readSampleData(buffer, 0)
                    if (n < 0) break
                    buffer.position(0)
                    buffer.limit(n)
                    if (!emit(buffer) || !extractor.advance()) break
                }
                return
            }
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var stalls = 0
            while (true) {
                if (!inputDone) {
                    val slot = decoder.dequeueInputBuffer(10_000)
                    if (slot >= 0) {
                        stalls = 0
                        val n = extractor.readSampleData(checkNotNull(decoder.getInputBuffer(slot)), 0)
                        inputDone = n < 0
                        if (inputDone) decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else {
                            decoder.queueInputBuffer(slot, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val slot = decoder.dequeueOutputBuffer(info, 10_000)
                when {
                    slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> update(decoder.outputFormat)
                    slot >= 0 -> {
                        stalls = 0
                        try {
                            if (info.size > 0) {
                                val buffer = checkNotNull(decoder.getOutputBuffer(slot))
                                buffer.position(info.offset)
                                buffer.limit(info.offset + info.size)
                                if (!emit(buffer)) break
                            }
                        } finally {
                            decoder.releaseOutputBuffer(slot, false)
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                    else -> check(++stalls < 1000) { "Audio decoder stalled" }
                }
            }
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            extractor.release()
        }
    }
}
