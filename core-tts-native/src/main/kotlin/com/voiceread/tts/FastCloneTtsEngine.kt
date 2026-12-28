package com.voiceread.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.voiceread.book.tr
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 极速离线声线克隆引擎（Matcha-TTS Baker 3-step + Vocos 22kHz + OpenVoice V2 ONNX）：
 *  - 运行在独立 :tts 进程内并绑定大中性能核，闲置 60s 自动随进程销毁归零内存；
 *  - 第一段：Sherpa-ONNX OfflineTts (matcha-icefall-zh-baker + vocos-22khz-univ) 原生 22.05kHz 极速合成（RTF ~0.05）；
 *  - 第二段：OpenVoice V2 (tone_converter.onnx, XNNPACK 加速) 实时音色迁移，零重采样对接底座；
 *  - 广播级响度归一并统一输出 24kHz 单声道 Float32 PCM，与 Qwen3-TTS 与章节 WAV 缓存完全一致。
 */
internal class FastCloneTtsEngine private constructor(
    private val rootDir: File,
    private val baseTts: OfflineTts,
    private val ortEnv: OrtEnvironment,
    private val refEncoderSession: OrtSession,
    private val converterSession: OrtSession,
    private val baseSpeakerEmb: FloatArray
) {
    companion object {
        private const val TAG = "VoiceReadFastTTS"
        private const val SE_DIM = 256
        private const val CHUNK_OUT_SAMPLES = 12000 // 0.5s @ 24kHz
        private const val MAX_SINGLE_PASS_22K = OpenVoiceDsp.OPENVOICE_SR * 14 // 14s
        private const val OVERLAP_22K = OpenVoiceDsp.OPENVOICE_SR / 4 // 0.25s crossfade
        private const val BASE_CALIBRATION_TEXT =
            "今天天气真不错，阳光洒在窗前的书桌上，微风轻轻拂过纸页，我们一起安静地听一段精彩的故事吧。"

        private val CONTROL_CHARS = Regex("[\\p{Cntrl}&&[^\r\n\t]]")

        @Volatile
        var lastError: String = ""
            private set

        fun load(fastModelDirPath: String): FastCloneTtsEngine? {
            lastError = ""
            val t0 = System.currentTimeMillis()
            // 绑定当前进程与后续 ORT / Sherpa 线程池至骁龙大中性能核，避开小核短板
            runCatching { QwenTtsBridge.nativePinPerfCores() }

            val root = File(fastModelDirPath)
            val matchaDir = File(root, "matcha")
            val ovDir = File(root, "openvoice")

            val acousticFile = File(matchaDir, "model-steps-3.onnx")
            val vocoderFile = File(matchaDir, "vocos-22khz-univ.onnx")
            val lexicon = File(matchaDir, "lexicon.txt")
            val tokens = File(matchaDir, "tokens.txt")
            val dictDir = File(matchaDir, "dict")
            val refEncFile = File(ovDir, "tone_ref_encoder.onnx")
            val convFile = File(ovDir, "tone_converter.onnx")

            // 清理旧版本残余的 q8 / melo 临时文件释放空间
            runCatching { File(ovDir, "tone_converter_q8.onnx").takeIf { it.isFile }?.delete() }
            runCatching { File(root, "melo").takeIf { it.isDirectory }?.deleteRecursively() }

            val missing = listOf(acousticFile, vocoderFile, lexicon, tokens, dictDir, refEncFile, convFile)
                .firstOrNull { !it.exists() }
            if (missing != null) {
                lastError = tr("极速引擎模型文件缺失：${missing.name}", "Fast engine model file missing: ${missing.name}")
                Log.e(TAG, lastError)
                return null
            }

            var baseTts: OfflineTts? = null
            var refSession: OrtSession? = null
            var convSession: OrtSession? = null
            return try {
                val ruleFsts = listOf("date.fst", "number.fst", "phone.fst")
                    .map { File(matchaDir, it) }
                    .filter { it.isFile }
                    .joinToString(",") { it.absolutePath }

                val ttsCfg = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        matcha = OfflineTtsMatchaModelConfig(
                            acousticModel = acousticFile.absolutePath,
                            vocoder = vocoderFile.absolutePath,
                            lexicon = lexicon.absolutePath,
                            tokens = tokens.absolutePath,
                            dataDir = "",
                            dictDir = dictDir.absolutePath,
                            noiseScale = 0.667f,
                            lengthScale = 1.0f
                        ),
                        numThreads = 4,
                        debug = false,
                        provider = "cpu"
                    ),
                    ruleFsts = ruleFsts,
                    ruleFars = "",
                    maxNumSentences = 1,
                    silenceScale = 0.2f
                )
                baseTts = OfflineTts(null, ttsCfg)

                val env = OrtEnvironment.getEnvironment()
                val refOpts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                refOpts.use {
                    refSession = env.createSession(refEncFile.absolutePath, it)
                }

                // 为 OpenVoice V2 音色转换优先启用 XNNPACK 加速，失败则无缝回退标准 CPU MLAS
                var convEp = "CPU"
                convSession = try {
                    val xnnOpts = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(4)
                        setInterOpNumThreads(1)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                        addXnnpack(mapOf("intra_op_num_threads" to "4"))
                    }
                    xnnOpts.use {
                        convEp = "XNNPACK"
                        env.createSession(convFile.absolutePath, it)
                    }
                } catch (e: Throwable) {
                    Log.w(TAG, "XNNPACK fallback to CPU: ${e.message}")
                    convEp = "CPU"
                    val cpuOpts = OrtSession.SessionOptions().apply {
                        setIntraOpNumThreads(4)
                        setInterOpNumThreads(1)
                        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    }
                    cpuOpts.use { env.createSession(convFile.absolutePath, it) }
                }

                Log.i(
                    TAG,
                    "Loaded FastClone engine in ${System.currentTimeMillis() - t0} ms | " +
                        "base_sr=${baseTts.sampleRate()} convEp=$convEp convModel=${convFile.name}"
                )

                val baseSeFile = File(ovDir, "matcha_base_se.bin")
                val baseSe = loadEmbeddingBin(baseSeFile) ?: run {
                    val calStart = System.currentTimeMillis()
                    val calAudio = baseTts.generate(BASE_CALIBRATION_TEXT, sid = 0, speed = 1.0f)
                    val calSr = calAudio.sampleRate.takeIf { it > 0 } ?: OpenVoiceDsp.OPENVOICE_SR
                    val cal22k = OpenVoiceDsp.resampleCubic(calAudio.samples, calSr, OpenVoiceDsp.OPENVOICE_SR)
                    val emb = computeToneEmbedding(env, refSession!!, cal22k)
                        ?: error(tr("无法提取底座音色特征", "Couldn't extract base voice features"))
                    saveEmbeddingBin(baseSeFile, emb)
                    Log.i(TAG, "Calibrated base matcha_base_se.bin in ${System.currentTimeMillis() - calStart} ms")
                    emb
                }

                FastCloneTtsEngine(
                    rootDir = root,
                    baseTts = baseTts,
                    ortEnv = env,
                    refEncoderSession = refSession!!,
                    converterSession = convSession!!,
                    baseSpeakerEmb = baseSe
                )
            } catch (t: Throwable) {
                lastError = t.message ?: tr("极速引擎初始化异常", "Fast engine failed to start")
                Log.e(TAG, "FastClone load failed", t)
                runCatching { convSession?.close() }
                runCatching { refSession?.close() }
                runCatching { baseTts?.release() }
                null
            }
        }

        private fun computeToneEmbedding(
            env: OrtEnvironment,
            refSession: OrtSession,
            audio22k: FloatArray
        ): FloatArray? {
            val segments = OpenVoiceDsp.extractActiveRefSegments(audio22k)
            if (segments.isEmpty()) return null
            val sumEmb = FloatArray(SE_DIM)
            var count = 0
            val inputName = refSession.inputNames.firstOrNull() ?: "spec"
            for (seg in segments) {
                val spec = OpenVoiceDsp.computeSpecBTF(seg)
                if (spec.numFrames <= 0) continue
                val shape = longArrayOf(1L, spec.numFrames.toLong(), OpenVoiceDsp.SPEC_BINS.toLong())
                OnnxTensor.createTensor(env, FloatBuffer.wrap(spec.data), shape).use { specTensor ->
                    refSession.run(mapOf(inputName to specTensor)).use { result ->
                        val outTensor = result[0] as OnnxTensor
                        val fb = outTensor.floatBuffer
                        val n = minOf(SE_DIM, fb.remaining())
                        for (i in 0 until n) {
                            sumEmb[i] += fb.get()
                        }
                        count++
                    }
                }
            }
            if (count == 0) return null
            val inv = 1f / count
            for (i in 0 until SE_DIM) sumEmb[i] *= inv
            return sumEmb
        }

        private fun saveEmbeddingBin(file: File, emb: FloatArray) {
            file.parentFile?.mkdirs()
            val bb = ByteBuffer.allocate(emb.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (v in emb) bb.putFloat(v)
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { it.write(bb.array()) }
            if (file.exists()) file.delete()
            tmp.renameTo(file)
        }

        private fun loadEmbeddingBin(file: File): FloatArray? {
            if (!file.isFile || file.length() != (SE_DIM * 4).toLong()) return null
            return runCatching {
                val bytes = file.readBytes()
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(SE_DIM) { bb.getFloat() }
            }.getOrNull()
        }
    }

    private val cancelFlag = AtomicBoolean(false)
    private val targetSeCache = HashMap<String, FloatArray>()

    fun cancel() {
        cancelFlag.set(true)
    }

    fun extractToneEmbeddingFromPcm24k(pcm24k: FloatArray, outSePath: String): Boolean {
        return try {
            val t0 = System.currentTimeMillis()
            val audio22k = OpenVoiceDsp.resampleCubic(pcm24k, OpenVoiceDsp.OUTPUT_SR, OpenVoiceDsp.OPENVOICE_SR)
            val emb = computeToneEmbedding(ortEnv, refEncoderSession, audio22k) ?: run {
                lastError = tr("参考音频过短或无有效人声", "Reference audio is too short or has no speech")
                return false
            }
            val dst = File(outSePath)
            saveEmbeddingBin(dst, emb)
            synchronized(targetSeCache) { targetSeCache[dst.absolutePath] = emb }
            Log.i(TAG, "Extracted OpenVoice SE (${dst.name}) in ${System.currentTimeMillis() - t0} ms")
            true
        } catch (t: Throwable) {
            lastError = t.message ?: tr("提取极速声纹失败", "Voiceprint extraction failed")
            Log.e(TAG, "extractToneEmbedding failed", t)
            false
        }
    }

    fun synthesizeStream(
        text: String,
        targetSePath: String?,
        fallbackPcm24k: FloatArray?,
        onAudioChunk: (FloatArray) -> Boolean
    ): Int {
        cancelFlag.set(false)
        val cleanText = CONTROL_CHARS.replace(text, "").trim()
        if (cleanText.isEmpty()) return 0

        val tStart = System.currentTimeMillis()
        try {
            // 1. 解析目标声线 256 维音色向量
            val targetEmb = resolveTargetEmbedding(targetSePath, fallbackPcm24k)
                ?: baseSpeakerEmb

            if (cancelFlag.get()) return -5

            // 2. Matcha-TTS + Vocos 原生 22.05kHz 极速合成自然中文底座
            val tBase0 = System.currentTimeMillis()
            val generated = baseTts.generate(cleanText, sid = 0, speed = 1.0f)
            val baseMs = System.currentTimeMillis() - tBase0

            if (cancelFlag.get()) return -5
            val rawSamples = generated.samples
            if (rawSamples.isEmpty()) {
                Log.w(TAG, "Matcha-TTS produced empty audio for text='${cleanText.take(24)}'")
                return 0
            }

            // 3. 原生 22.05kHz 零重采样直连 OpenVoice V2
            val baseSr = generated.sampleRate.takeIf { it > 0 } ?: OpenVoiceDsp.OPENVOICE_SR
            val src22k = if (baseSr == OpenVoiceDsp.OPENVOICE_SR) {
                rawSamples
            } else {
                OpenVoiceDsp.resampleCubic(rawSamples, baseSr, OpenVoiceDsp.OPENVOICE_SR)
            }

            // 4. OpenVoice V2 实时音色迁移（内置 HiFi-GAN 直接输出 22.05kHz 波形）
            val tOv0 = System.currentTimeMillis()
            val converted22k = if (targetEmb === baseSpeakerEmb) {
                src22k
            } else {
                convertLongAudio(src22k, targetEmb)
            }
            val ovMs = System.currentTimeMillis() - tOv0
            if (cancelFlag.get()) return -5

            // 5. 重采样至统一 24kHz 输出 + 广播级响度归一与软限幅
            val out24k = OpenVoiceDsp.resampleCubic(converted22k, OpenVoiceDsp.OPENVOICE_SR, OpenVoiceDsp.OUTPUT_SR)
            val rms = OpenVoiceDsp.normalizeLoudnessInPlace(out24k)

            val totalMs = System.currentTimeMillis() - tStart
            val audioSec = out24k.size.toFloat() / OpenVoiceDsp.OUTPUT_SR
            val rtf = if (audioSec > 0.01f) (totalMs / 1000f) / audioSec else 0f
            Log.i(
                TAG,
                String.format(
                    "[FastPerf] chars=%d base_ms=%d ov_ms=%d total_ms=%d audio=%.2fs RTF=%.3f rms=%.3f",
                    cleanText.length, baseMs, ovMs, totalMs, audioSec, rtf, rms
                )
            )

            // 6. 分块投递到播放队列，随时响应取消
            var off = 0
            while (off < out24k.size) {
                if (cancelFlag.get()) return -5
                val end = minOf(off + CHUNK_OUT_SAMPLES, out24k.size)
                val chunk = out24k.copyOfRange(off, end)
                if (!onAudioChunk(chunk)) return -5
                off = end
            }
            return 0
        } catch (t: Throwable) {
            if (cancelFlag.get()) return -5
            lastError = t.message ?: tr("极速引擎合成异常", "Fast engine synthesis error")
            Log.e(TAG, "FastClone synthesize failed", t)
            return -2
        }
    }

    private fun resolveTargetEmbedding(targetSePath: String?, fallbackPcm24k: FloatArray?): FloatArray? {
        if (!targetSePath.isNullOrBlank()) {
            synchronized(targetSeCache) {
                targetSeCache[targetSePath]?.let { return it }
            }
            val loaded = loadEmbeddingBin(File(targetSePath))
            if (loaded != null) {
                synchronized(targetSeCache) { targetSeCache[targetSePath] = loaded }
                return loaded
            }
        }
        if (fallbackPcm24k != null && fallbackPcm24k.isNotEmpty()) {
            val audio22k = OpenVoiceDsp.resampleCubic(fallbackPcm24k, OpenVoiceDsp.OUTPUT_SR, OpenVoiceDsp.OPENVOICE_SR)
            val emb = computeToneEmbedding(ortEnv, refEncoderSession, audio22k)
            if (emb != null && !targetSePath.isNullOrBlank()) {
                runCatching { saveEmbeddingBin(File(targetSePath), emb) }
                synchronized(targetSeCache) { targetSeCache[targetSePath] = emb }
            }
            return emb
        }
        return null
    }

    private fun convertLongAudio(src22k: FloatArray, targetEmb: FloatArray): FloatArray {
        if (src22k.size <= MAX_SINGLE_PASS_22K) {
            return runConverterPass(src22k, targetEmb)
        }
        val step = MAX_SINGLE_PASS_22K - OVERLAP_22K
        val chunks = ArrayList<FloatArray>()
        var off = 0
        while (off < src22k.size) {
            if (cancelFlag.get()) return FloatArray(0)
            val end = minOf(off + MAX_SINGLE_PASS_22K, src22k.size)
            val seg = src22k.copyOfRange(off, end)
            chunks.add(runConverterPass(seg, targetEmb))
            if (end >= src22k.size) break
            off += step
        }
        if (chunks.isEmpty()) return FloatArray(0)
        if (chunks.size == 1) return chunks[0]

        var totalLen = chunks[0].size
        for (i in 1 until chunks.size) {
            totalLen += (chunks[i].size - OVERLAP_22K).coerceAtLeast(0)
        }
        val merged = FloatArray(totalLen)
        chunks[0].copyInto(merged, 0)
        var cursor = chunks[0].size
        for (i in 1 until chunks.size) {
            val cur = chunks[i]
            val ov = minOf(OVERLAP_22K, minOf(cursor, cur.size))
            val startOverlap = cursor - ov
            for (k in 0 until ov) {
                val alpha = k.toFloat() / ov.toFloat()
                merged[startOverlap + k] = merged[startOverlap + k] * (1f - alpha) + cur[k] * alpha
            }
            val remain = cur.size - ov
            if (remain > 0) {
                cur.copyInto(merged, cursor, ov, cur.size)
                cursor += remain
            }
        }
        return merged.copyOf(cursor)
    }

    private fun runConverterPass(audio22k: FloatArray, targetEmb: FloatArray): FloatArray {
        val spec = OpenVoiceDsp.computeSpecBFT(audio22k)
        val tFrames = spec.numFrames
        val specShape = longArrayOf(1L, OpenVoiceDsp.SPEC_BINS.toLong(), tFrames.toLong())
        val lenShape = longArrayOf(1L)
        val embShape = longArrayOf(1L, SE_DIM.toLong(), 1L)

        OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(spec.data), specShape).use { specTensor ->
            OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(longArrayOf(tFrames.toLong())), lenShape).use { lenTensor ->
                OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(baseSpeakerEmb), embShape).use { srcGTensor ->
                    OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(targetEmb), embShape).use { tgtGTensor ->
                        val inputs = mapOf(
                            "spec" to specTensor,
                            "spec_lengths" to lenTensor,
                            "src_g" to srcGTensor,
                            "tgt_g" to tgtGTensor
                        )
                        converterSession.run(inputs).use { result ->
                            val outTensor = result[0] as OnnxTensor
                            val fb = outTensor.floatBuffer
                            val out = FloatArray(fb.remaining())
                            fb.get(out)
                            return out
                        }
                    }
                }
            }
        }
    }

    fun release() {
        cancelFlag.set(true)
        synchronized(targetSeCache) { targetSeCache.clear() }
        runCatching { converterSession.close() }
        runCatching { refEncoderSession.close() }
        runCatching { baseTts.release() }
    }
}
