package com.voiceread.purify

import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserGtcrnModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

data class PurifyPaths(
    val gtcrnModelPath: String?,
    val sileroVadModelPath: String?,
    val senseVoiceModelPath: String?,
    val senseVoiceTokensPath: String?
)

data class PurifyResult(
    val cleanRefWav24kPath: String,
    val rawPreviewWav24kPath: String,
    val refText: String,
    val detectedGender: DetectedVoiceGender,
    val f0MedianHz: Float,
    val durationSec: Float,
    val elapsedMs: Long
)

/**
 * 严格串行加载与即刻释放的端侧人声净化流水线（在独立 :purify 子进程执行，完成后进程销毁归零内存）：
 *  1. 原生 MediaExtractor 抽取音轨（0 FFmpeg）
 *  2. GTCRN 降噪/去背景音与去混响 → 立即 release()
 *  3. Silero VAD 优选最干净的 6~10s 连续人声独白 → 立即 release()
 *  4. F0 基频自动识别男/女声（0 模型 < 5ms）
 *  5. 若存在 SenseVoice INT8 模型则自动离线转写参考字幕 → 立即 release()
 */
object PurifyPipeline {
    private val SPECIAL_TAG_REGEX = Regex("""<\|[^|]+\|>""")

    fun process(
        inputMediaFile: File,
        outputVoiceDir: File,
        modelPaths: PurifyPaths,
        maxScanSec: Double = 45.0
    ): PurifyResult {
        val t0 = System.currentTimeMillis()
        outputVoiceDir.mkdirs()

        // 1. 抽取单声道 PCM
        val extracted = MediaAudioExtractor.extractMonoPcm(inputMediaFile, maxScanSec)
        val raw16k = WavCodec.resampleMono(extracted.samples, extracted.sampleRate, 16000)

        // 2. GTCRN 语音增强与去噪（若模型已下载）
        var cleaned16k = raw16k
        val gtcrnFile = modelPaths.gtcrnModelPath?.let(::File)
        if (gtcrnFile != null && gtcrnFile.isFile) {
            val denoiserCfg = OfflineSpeechDenoiserConfig(
                model = OfflineSpeechDenoiserModelConfig(
                    gtcrn = OfflineSpeechDenoiserGtcrnModelConfig(model = gtcrnFile.absolutePath),
                    numThreads = 4,
                    debug = false,
                    provider = "cpu"
                )
            )
            val denoiser = OfflineSpeechDenoiser(null, denoiserCfg)
            try {
                val denoised = denoiser.run(raw16k, 16000)
                cleaned16k = if (denoised.sampleRate == 16000) {
                    denoised.samples
                } else {
                    WavCodec.resampleMono(denoised.samples, denoised.sampleRate, 16000)
                }
            } finally {
                denoiser.release()
            }
        }

        // 3. Silero VAD 自动优选 6~10s 黄金干声窗口
        val (bestStartSec, bestEndSec) = selectBestSpeechWindow(cleaned16k, modelPaths.sileroVadModelPath)
        val s16 = (bestStartSec * 16000).toInt().coerceIn(0, cleaned16k.size)
        val e16 = (bestEndSec * 16000).toInt().coerceIn(s16, cleaned16k.size)
        val rawSlice16k = cleaned16k.copyOfRange(s16, e16)
        val clipClean16k = if (rawSlice16k.isNotEmpty()) rawSlice16k else cleaned16k.copyOf(minOf(cleaned16k.size, 16000 * 12))

        val sRaw = (bestStartSec * extracted.sampleRate).toInt().coerceIn(0, extracted.samples.size)
        val eRaw = (bestEndSec * extracted.sampleRate).toInt().coerceIn(sRaw, extracted.samples.size)
        val rawSliceOrig = extracted.samples.copyOfRange(sRaw, eRaw)
        val clipRawOrig = if (rawSliceOrig.isNotEmpty()) rawSliceOrig else extracted.samples.copyOf(minOf(extracted.samples.size, extracted.sampleRate * 12))

        // 生成 24kHz 净化参考干声 + 净化前原始对比音频（用于 AB 试听）
        val clean24k = WavCodec.peakNormalize(WavCodec.resampleMono(clipClean16k, 16000, 24000))
        val raw24k = WavCodec.peakNormalize(WavCodec.resampleMono(clipRawOrig, extracted.sampleRate, 24000))

        val cleanWavFile = File(outputVoiceDir, "ref_clean_24k.wav")
        val rawWavFile = File(outputVoiceDir, "preview_raw_24k.wav")
        WavCodec.writeMonoWav16(cleanWavFile, clean24k, 24000)
        WavCodec.writeMonoWav16(rawWavFile, raw24k, 24000)

        // 4. F0 基频自动识别男/女声
        val pitchRes = PitchGenderEstimator.estimate(clean24k, 24000)

        // 5. 若存在 SenseVoice INT8 模型，离线自动转写参考文本
        var refText = ""
        val svModel = modelPaths.senseVoiceModelPath?.let(::File)
        val svTokens = modelPaths.senseVoiceTokensPath?.let(::File)
        if (svModel != null && svTokens != null && svModel.isFile && svTokens.isFile) {
            val recCfg = OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    senseVoice = OfflineSenseVoiceModelConfig(
                        model = svModel.absolutePath,
                        language = "auto",
                        useInverseTextNormalization = true
                    ),
                    tokens = svTokens.absolutePath,
                    numThreads = 4,
                    debug = false,
                    provider = "cpu"
                )
            )
            val recognizer = OfflineRecognizer(null, recCfg)
            try {
                val stream = recognizer.createStream()
                try {
                    stream.acceptWaveform(clipClean16k, 16000)
                    recognizer.decode(stream)
                    val rawTxt = recognizer.getResult(stream).text
                    refText = SPECIAL_TAG_REGEX.replace(rawTxt, "").trim()
                } finally {
                    stream.release()
                }
            } finally {
                recognizer.release()
            }
        }

        return PurifyResult(
            cleanRefWav24kPath = cleanWavFile.absolutePath,
            rawPreviewWav24kPath = rawWavFile.absolutePath,
            refText = refText,
            detectedGender = pitchRes.gender,
            f0MedianHz = pitchRes.medianF0Hz,
            durationSec = clean24k.size / 24000f,
            elapsedMs = System.currentTimeMillis() - t0
        )
    }

    private fun selectBestSpeechWindow(audio16k: FloatArray, vadModelPath: String?): Pair<Double, Double> {
        val totalSec = audio16k.size / 16000.0
        val vadFile = vadModelPath?.let(::File)
        if (vadFile == null || !vadFile.isFile || totalSec <= 14.5) {
            return 0.0 to minOf(14.5, totalSec)
        }

        val vadCfg = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadFile.absolutePath,
                threshold = 0.5f,
                minSilenceDuration = 0.35f,
                minSpeechDuration = 0.4f,
                windowSize = 512,
                maxSpeechDuration = 14.0f
            ),
            sampleRate = 16000,
            numThreads = 2,
            provider = "cpu"
        )
        val vad = Vad(null, vadCfg)
        val segments = ArrayList<Pair<Double, Double>>()
        try {
            val win = 512
            var offset = 0
            while (offset + win <= audio16k.size) {
                vad.acceptWaveform(audio16k.copyOfRange(offset, offset + win))
                while (!vad.empty()) {
                    val seg = vad.front()
                    val startS = seg.start / 16000.0
                    val durS = seg.samples.size / 16000.0
                    vad.pop()
                    if (durS > 0.3) segments.add(startS to (startS + durS))
                }
                offset += win
            }
            vad.flush()
            while (!vad.empty()) {
                val seg = vad.front()
                val startS = seg.start / 16000.0
                val durS = seg.samples.size / 16000.0
                vad.pop()
                if (durS > 0.3) segments.add(startS to (startS + durS))
            }
        } finally {
            vad.release()
        }

        if (segments.isEmpty()) return 0.0 to minOf(12.0, totalSec)

        var bestScore = -1.0
        var bestStart = segments[0].first
        var bestEnd = minOf(segments[0].second, bestStart + 14.0)

        for (i in segments.indices) {
            val s0 = segments[i].first
            var curEnd = segments[i].second
            for (j in i until segments.size) {
                if (j > i && segments[j].first - curEnd > 0.8) break
                if (segments[j].second - s0 > 14.8) break
                curEnd = segments[j].second
                val dur = curEnd - s0
                val a = (s0 * 16000).toInt().coerceIn(0, audio16k.size)
                val b = (curEnd * 16000).toInt().coerceIn(a, audio16k.size)
                if (b <= a) continue
                var sumSq = 0.0
                var peak = 0f
                for (k in a until b) {
                    val v = audio16k[k]
                    sumSq += v * v
                    val av = abs(v)
                    if (av > peak) peak = av
                }
                val rms = sqrt(sumSq / (b - a))
                val durScore = (1.0 - abs(dur - 11.0) / 10.0).coerceAtLeast(0.1) * if (dur < 5.0) 0.65 else 1.0
                val clipPenalty = if (peak > 0.98f) 0.7 else 1.0
                val score = durScore * minOf(rms * 10.0, 1.2) * clipPenalty
                if (score > bestScore) {
                    bestScore = score
                    bestStart = s0
                    bestEnd = minOf(curEnd, s0 + 14.2)
                }
            }
        }
        return bestStart to bestEnd
    }
}
