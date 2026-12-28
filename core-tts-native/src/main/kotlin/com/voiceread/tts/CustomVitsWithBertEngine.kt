package com.voiceread.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.voiceread.book.tr
import java.util.logging.Level
import java.util.logging.Logger
import com.voiceread.tts.g2p.MeloChineseG2P
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 定制 VITS 后端统一接口（支持新双段真 BERT 引擎与旧 Sherpa-ONNX 零 BERT 引擎无缝切换/回退）。
 */
internal interface CustomVitsBackend {
    val sampleRate: Int
    val isBertEngine: Boolean
    val numSpeakers: Int
    fun cancel()
    fun synthesizeStream(
        text: String,
        speed: Float = 1.0f,
        speakerId: Int = 0,
        onAudioChunk: (FloatArray) -> Boolean
    ): Int
    fun release()
}

/**
 * 真 BERT + 多角色 MeloTTS FP32 双 ONNX 串联引擎（C1）：
 *  - 前端：纯 Kotlin `MeloChineseG2P`（520/520 = 100.00% 逐字对齐训练脚本 `CleanChineseG2PWithBert`）；
 *  - 第一段：`bert_zh_int8.onnx`（10 层剪枝 per-channel QInt8 mBERT，4 线程 CPU + 大核绑定），输出 `[1, S, 768]`；
 *  - 中间对齐：按 `word2ph` 将 `[S, 768]` 广播并转置为 `ja_bert` `[1, 768, L]`；
 *  - 第二段：`melo_2female_bert_fp32.onnx`（FP32，无首尾补零，4 线程 CPU），透传 `sid` 实现 0 ms 切换角色，
 *    直出原生 44.1 kHz 单声道 Float32 PCM；
 *  - 后处理：首尾 20ms 静音保留 + 10ms 余弦淡入淡出，按 0.5s 块回调交付。
 */
internal class CustomVitsWithBertEngine private constructor(
    private val modelDir: File,
    private val g2p: MeloChineseG2P,
    private val ortEnv: OrtEnvironment,
    private val bertSession: OrtSession,
    private val vitsSession: OrtSession,
    override val sampleRate: Int,
    override val numSpeakers: Int
) : CustomVitsBackend {
    override val isBertEngine: Boolean = true

    companion object {
        private val log = Logger.getLogger("VoiceReadBertVits")
        private const val BERT_DIM = 768
        private const val BASE_LENGTH_SCALE = 1.05f
        private const val DEFAULT_NOISE_SCALE = 0.45f
        private const val DEFAULT_NOISE_SCALE_W = 0.45f
        private const val MIN_SPEED = 0.65f
        private const val MAX_SPEED = 1.80f

        private val CONTROL_CHARS = Regex("[\\p{Cntrl}&&[^\r\n\t]]")

        @Volatile
        var lastError: String = ""
            private set

        fun resolveVitsModelFile(root: File): File? {
            val candidates = listOf(
                "melo_2female_bert_fp32.onnx",
                "melo_3spk_bert_fp32.onnx",
                "vits_bert_fp32.onnx",
                "model.onnx"
            )
            return candidates.map { File(root, it) }.firstOrNull { it.isFile && it.length() >= 1024L * 1024L }
        }

        fun resolveBertModelFile(root: File): File? {
            val f = File(root, "bert_zh_int8.onnx")
            return if (f.isFile && f.length() >= 1024L * 1024L) f else null
        }

        fun isSupportedDir(root: File): Boolean {
            if (!root.isDirectory) return false
            val bert = resolveBertModelFile(root) ?: return false
            val vits = resolveVitsModelFile(root) ?: return false
            val g2pDir = File(root, "g2p_assets")
            val dict = File(g2pDir, "jieba_dict.txt")
            val vocab = File(root, "bert_tokenizer/vocab.txt").takeIf { it.isFile }
                ?: File(root, "vocab.txt").takeIf { it.isFile }
            return bert.isFile && vits.isFile && dict.isFile && vocab != null
        }

        fun load(modelDirPath: String): CustomVitsWithBertEngine? {
            lastError = ""
            val t0 = System.currentTimeMillis()

            val root = File(modelDirPath)
            val bertFile = resolveBertModelFile(root)
            val vitsFile = resolveVitsModelFile(root)
            if (bertFile == null || vitsFile == null) {
                lastError = tr("真 BERT 引擎缺少 bert_zh_int8.onnx 或 VITS ONNX 权重", "True-BERT engine is missing bert_zh_int8.onnx or the VITS ONNX weights")
                log.severe(lastError)
                return null
            }

            var bertSess: OrtSession? = null
            var vitsSess: OrtSession? = null
            return try {
                val tG2p0 = System.currentTimeMillis()
                val g2p = MeloChineseG2P.load(root)
                val g2pMs = System.currentTimeMillis() - tG2p0

                val env = OrtEnvironment.getEnvironment()
                val bertOpts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setCPUArenaAllocator(false)
                    setMemoryPatternOptimization(false)
                }
                bertOpts.use { so ->
                    bertSess = env.createSession(bertFile.absolutePath, so)
                }
                val vitsOpts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(4)
                    setInterOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setCPUArenaAllocator(false)
                }
                vitsOpts.use { so ->
                    vitsSess = env.createSession(vitsFile.absolutePath, so)
                }

                val meta = runCatching { vitsSess!!.metadata.customMetadata }.getOrDefault(emptyMap())
                val sr = meta["sample_rate"]?.toIntOrNull()?.takeIf { it in 8000..96000 } ?: 44100
                val nSpk = if (vitsFile.name.contains("2female")) {
                    2
                } else {
                    meta["n_speakers"]?.toIntOrNull()?.takeIf { it in 1..64 } ?: 2
                }

                log.info(
                    "Loaded CustomVitsWithBert in ${System.currentTimeMillis() - t0} ms " +
                        "(g2p=${g2pMs}ms) | sr=$sr speakers=$nSpk vits=${vitsFile.name} bert=${bertFile.name}"
                )
                CustomVitsWithBertEngine(root, g2p, env, bertSess!!, vitsSess!!, sr, nSpk)
            } catch (t: Throwable) {
                lastError = t.message ?: tr("真 BERT VITS 引擎初始化失败", "True-BERT VITS engine failed to start")
                log.log(Level.SEVERE, "CustomVitsWithBert load failed", t)
                runCatching { bertSess?.close() }
                runCatching { vitsSess?.close() }
                null
            }
        }
    }

    private val cancelFlag = AtomicBoolean(false)

    override fun cancel() {
        cancelFlag.set(true)
    }

    override fun synthesizeStream(
        text: String,
        speed: Float,
        speakerId: Int,
        onAudioChunk: (FloatArray) -> Boolean
    ): Int {
        cancelFlag.set(false)
        val cleanText = CONTROL_CHARS.replace(text, "").trim()
        if (cleanText.isEmpty()) return 0

        val safeSpeed = speed.coerceIn(MIN_SPEED, MAX_SPEED)
        val safeSid = speakerId.coerceIn(0, (numSpeakers - 1).coerceAtLeast(0))
        val effectiveLengthScale = BASE_LENGTH_SCALE / safeSpeed
        val t0 = System.currentTimeMillis()

        return try {
            val g2pRes = g2p.convert(cleanText)
            if (cancelFlag.get()) return -5

            val seqLen = g2pRes.phoneIds.size
            val bertLen = g2pRes.bertInputIds.size
            if (seqLen <= 2 || bertLen <= 2) {
                log.warning("Empty G2P output for text='${cleanText.take(24)}'")
                return 0
            }

            // 1. Run pruned 10-layer INT8 mBERT -> [1, S, 768]
            val tBert0 = System.currentTimeMillis()
            val attnMask = LongArray(bertLen) { 1L }
            val tokType = LongArray(bertLen) { 0L }
            val bertFlat = FloatArray(bertLen * BERT_DIM)

            OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(g2pRes.bertInputIds), longArrayOf(1L, bertLen.toLong())).use { tIds ->
                OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(attnMask), longArrayOf(1L, bertLen.toLong())).use { tMask ->
                    OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(tokType), longArrayOf(1L, bertLen.toLong())).use { tType ->
                        val inputs = mapOf(
                            "input_ids" to tIds,
                            "attention_mask" to tMask,
                            "token_type_ids" to tType
                        )
                        bertSession.run(inputs).use { out ->
                            val outTensor = out[0] as OnnxTensor
                            val fb = outTensor.floatBuffer
                            val count = minOf(fb.remaining(), bertFlat.size)
                            fb.get(bertFlat, 0, count)
                        }
                    }
                }
            }
            val bertMs = System.currentTimeMillis() - tBert0
            if (cancelFlag.get()) return -5

            // 2. Broadcast [S, 768] by word2ph -> transpose to channel-first ja_bert [1, 768, L]
            val jaBert = FloatArray(BERT_DIM * seqLen)
            var pos = 0
            for (i in 0 until bertLen) {
                val repeat = g2pRes.word2ph[i]
                val srcBase = i * BERT_DIM
                for (r in 0 until repeat) {
                    if (pos >= seqLen) break
                    for (d in 0 until BERT_DIM) {
                        jaBert[d * seqLen + pos] = bertFlat[srcBase + d]
                    }
                    pos++
                }
            }
            if (pos != seqLen) {
                log.warning("word2ph sum ($pos) != phoneLen ($seqLen) for '${cleanText.take(24)}'")
            }

            // 3. Run MeloTTS FP32 VITS -> [1, 1, T]
            val tVits0 = System.currentTimeMillis()
            val rawAudio: FloatArray =
                OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(g2pRes.phoneIds), longArrayOf(1L, seqLen.toLong())).use { tX ->
                    OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(longArrayOf(seqLen.toLong())), longArrayOf(1L)).use { tLen ->
                        OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(g2pRes.toneIds), longArrayOf(1L, seqLen.toLong())).use { tTones ->
                            OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(longArrayOf(safeSid.toLong())), longArrayOf(1L)).use { tSid ->
                                OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(jaBert), longArrayOf(1L, BERT_DIM.toLong(), seqLen.toLong())).use { tJb ->
                                    OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(floatArrayOf(DEFAULT_NOISE_SCALE)), longArrayOf(1L)).use { tNs ->
                                        OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(floatArrayOf(effectiveLengthScale)), longArrayOf(1L)).use { tLs ->
                                            OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(floatArrayOf(DEFAULT_NOISE_SCALE_W)), longArrayOf(1L)).use { tNsw ->
                                                val vInputs = mapOf(
                                                    "x" to tX,
                                                    "x_lengths" to tLen,
                                                    "tones" to tTones,
                                                    "sid" to tSid,
                                                    "ja_bert" to tJb,
                                                    "noise_scale" to tNs,
                                                    "length_scale" to tLs,
                                                    "noise_scale_w" to tNsw
                                                )
                                                vitsSession.run(vInputs).use { vOut ->
                                                    val yTensor = vOut[0] as OnnxTensor
                                                    val yBuf = yTensor.floatBuffer
                                                    val arr = FloatArray(yBuf.remaining())
                                                    yBuf.get(arr)
                                                    arr
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            val vitsMs = System.currentTimeMillis() - tVits0
            if (cancelFlag.get()) return -5

            if (rawAudio.isEmpty()) {
                log.warning("CustomVitsWithBert produced empty audio for '${cleanText.take(24)}'")
                return 0
            }

            val shaped = AudioDspPostProcessor.trimEdgesAndFade(
                pcm = rawAudio,
                sampleRate = sampleRate,
                threshold = 0.004f,
                keepEdgeMs = 20,
                fadeMs = 10
            )
            if (cancelFlag.get()) return -5

            val elapsedMs = System.currentTimeMillis() - t0
            val audioSec = shaped.size.toFloat() / sampleRate.toFloat()
            val rtf = if (audioSec > 0.01f) (elapsedMs / 1000f) / audioSec else 0f
            log.info(
                String.format(
                    "[BertVitsPerf] sid=%d chars=%d unk=%d speed=%.2f sr=%d total=%dms (bert=%dms vits=%dms) audio=%.2fs RTF=%.3f",
                    safeSid, cleanText.length, g2pRes.bertUnkCount, safeSpeed, sampleRate, elapsedMs, bertMs, vitsMs, audioSec, rtf
                )
            )

            val chunkLen = (sampleRate / 2).coerceAtLeast(4096)
            var off = 0
            while (off < shaped.size) {
                if (cancelFlag.get()) return -5
                val end = minOf(off + chunkLen, shaped.size)
                val chunk = shaped.copyOfRange(off, end)
                if (!onAudioChunk(chunk)) return -5
                off = end
            }
            0
        } catch (t: Throwable) {
            if (cancelFlag.get()) return -5
            lastError = t.message ?: tr("真 BERT VITS 合成异常", "True-BERT VITS synthesis error")
            log.log(Level.SEVERE, "CustomVitsWithBert synthesize failed", t)
            -2
        }
    }

    override fun release() {
        cancelFlag.set(true)
        runCatching { bertSession.close() }
        runCatching { vitsSession.close() }
    }
}
