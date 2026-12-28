package com.voiceread.tts

import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.voiceread.book.tr
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 单阶段定制离线 VITS 引擎（MeloTTS FP32 / 通用 Sherpa-ONNX VITS 模型包）：
 *  - 完全绕过 OpenVoice V2 二次编码，端到端单次前向直出原生 44.1 kHz 单声道 Float32 PCM；
 *  - 绑定性能大核 + 4 线程 CPU 推理，免参考音频即可直接播报；
 *  - 语速控制直接作用于声学时长预测器（lengthScale / speed），零 WSOLA 音调畸变；
 *  - 支持同目录 `custom_lexicon_patch.txt` 多音字词典热修补与首尾 20ms 静音保留 + 10ms 余弦淡入淡出。
 */
internal class CustomVitsTtsEngine private constructor(
    private val modelDir: File,
    private val tts: OfflineTts,
    override val sampleRate: Int,
    override val numSpeakers: Int
) : CustomVitsBackend {
    override val isBertEngine: Boolean = false
    companion object {
        private const val TAG = "VoiceReadCustomVits"
        const val ENGINE_TYPE_MELO_VITS = "melo_vits"

        /**
         * 基准语速因子（1.05f 搭配 sdp_ratio=0.2 + noiseScaleW=0.45f，
         * 既保留自然轻重缓急与韵律起伏，又压住极端随机加快发飘；
         * Sherpa-ONNX 内部执行 effective_length_scale = lengthScale / speed）。
         */
        private const val BASE_LENGTH_SCALE = 1.05f
        private const val DEFAULT_NOISE_SCALE = 0.45f
        private const val DEFAULT_NOISE_SCALE_W = 0.45f
        private const val MIN_SPEED = 0.65f
        private const val MAX_SPEED = 1.80f

        private val CONTROL_CHARS = Regex("[\\p{Cntrl}&&[^\r\n\t]]")

        @Volatile
        var lastError: String = ""
            private set

        fun load(modelDirPath: String, engineType: String = ENGINE_TYPE_MELO_VITS): CustomVitsTtsEngine? {
            lastError = ""
            val t0 = System.currentTimeMillis()
            runCatching { QwenTtsBridge.nativePinPerfCores() }

            val root = File(modelDirPath)
            val modelFile = File(root, "model.onnx")
            val tokensFile = File(root, "tokens.txt")
            val baseLexiconFile = File(root, "lexicon.txt")
            val dictDir = File(root, "dict")

            val missing = listOf(modelFile, tokensFile).firstOrNull { !it.isFile }
            if (missing != null) {
                lastError = tr("定制 VITS 模型文件缺失：${missing.name}", "Custom VITS model file missing: ${missing.name}")
                Log.e(TAG, lastError)
                return null
            }

            val effectiveLexicon = resolveEffectiveLexicon(root, baseLexiconFile)
            val ruleFsts = listOf("date.fst", "number.fst", "phone.fst")
                .map { File(root, it) }
                .filter { it.isFile }
                .joinToString(",") { it.absolutePath }

            var loadedTts: OfflineTts? = null
            return try {
                val vitsCfg = OfflineTtsVitsModelConfig(
                    model = modelFile.absolutePath,
                    lexicon = effectiveLexicon?.absolutePath.orEmpty(),
                    tokens = tokensFile.absolutePath,
                    dataDir = "",
                    dictDir = if (dictDir.isDirectory) dictDir.absolutePath else "",
                    noiseScale = DEFAULT_NOISE_SCALE,
                    noiseScaleW = DEFAULT_NOISE_SCALE_W,
                    lengthScale = BASE_LENGTH_SCALE
                )
                val ttsCfg = OfflineTtsConfig(
                    model = OfflineTtsModelConfig(
                        vits = vitsCfg,
                        numThreads = 4,
                        debug = false,
                        provider = "cpu"
                    ),
                    ruleFsts = ruleFsts,
                    ruleFars = "",
                    maxNumSentences = 2,
                    silenceScale = 0.15f
                )
                loadedTts = OfflineTts(null, ttsCfg)
                val sr = loadedTts.sampleRate().takeIf { it > 0 } ?: 44100
                val nSpk = loadedTts.numSpeakers().takeIf { it > 0 } ?: 1
                Log.i(
                    TAG,
                    "Loaded CustomVits ($engineType) in ${System.currentTimeMillis() - t0} ms | " +
                        "sr=$sr speakers=$nSpk dir=${root.name}"
                )
                CustomVitsTtsEngine(root, loadedTts, sr, nSpk)
            } catch (t: Throwable) {
                lastError = t.message ?: tr("定制 VITS 引擎初始化失败", "Custom VITS engine failed to start")
                Log.e(TAG, "CustomVits load failed", t)
                runCatching { loadedTts?.release() }
                null
            }
        }

        /**
         * 若模型目录中存在 `custom_lexicon_patch.txt`，自动与 `lexicon.txt` 热合并为 `lexicon_merged.txt`
         * （补丁条目覆盖同名原词条，其余追加），供在线修补有声书专有名词与多音字。
         */
        private fun resolveEffectiveLexicon(root: File, baseLexicon: File): File? {
            if (!baseLexicon.isFile) return null
            val patchFile = File(root, "custom_lexicon_patch.txt")
            if (!patchFile.isFile || patchFile.length() == 0L) return baseLexicon

            val mergedFile = File(root, "lexicon_merged.txt")
            val newestInputTs = maxOf(baseLexicon.lastModified(), patchFile.lastModified())
            if (mergedFile.isFile && mergedFile.length() > 0L && mergedFile.lastModified() >= newestInputTs) {
                return mergedFile
            }
            return runCatching {
                val entries = LinkedHashMap<String, String>(131072)
                baseLexicon.forEachLine(Charsets.UTF_8) { raw ->
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    val sep = line.indexOfFirst { it == ' ' || it == '\t' }
                    if (sep > 0) {
                        entries[line.substring(0, sep)] = line.substring(sep + 1).trim()
                    }
                }
                var patchCount = 0
                patchFile.forEachLine(Charsets.UTF_8) { raw ->
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#")) return@forEachLine
                    val sep = line.indexOfFirst { it == ' ' || it == '\t' }
                    if (sep > 0) {
                        entries[line.substring(0, sep)] = line.substring(sep + 1).trim()
                        patchCount++
                    }
                }
                val tmp = File(root, "lexicon_merged.txt.tmp")
                tmp.bufferedWriter(Charsets.UTF_8).use { bw ->
                    for ((word, phones) in entries) {
                        bw.write(word)
                        bw.write(' '.code)
                        bw.write(phones)
                        bw.newLine()
                    }
                }
                if (mergedFile.exists()) mergedFile.delete()
                tmp.renameTo(mergedFile)
                Log.i(TAG, "Merged $patchCount custom lexicon patch entries into ${mergedFile.name}")
                mergedFile
            }.getOrElse {
                Log.w(TAG, "Failed to merge custom_lexicon_patch.txt, fallback to base lexicon: ${it.message}")
                baseLexicon
            }
        }
    }

    private val cancelFlag = AtomicBoolean(false)

    override fun cancel() {
        cancelFlag.set(true)
    }

    /**
     * 合成单句原生采样率 PCM，轻度静音裁切 + 余弦淡入淡出后按 0.5s 块回调交付。
     */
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
        val t0 = System.currentTimeMillis()
        return try {
            val generated = tts.generate(cleanText, sid = safeSid, speed = safeSpeed)
            if (cancelFlag.get()) return -5

            val raw = generated.samples
            if (raw.isEmpty()) {
                Log.w(TAG, "CustomVits produced empty audio for text='${cleanText.take(24)}'")
                return 0
            }

            val sr = generated.sampleRate.takeIf { it > 0 } ?: sampleRate
            val shaped = AudioDspPostProcessor.trimEdgesAndFade(
                pcm = raw,
                sampleRate = sr,
                threshold = 0.004f,
                keepEdgeMs = 20,
                fadeMs = 10
            )
            if (cancelFlag.get()) return -5

            val elapsedMs = System.currentTimeMillis() - t0
            val audioSec = shaped.size.toFloat() / sr.toFloat()
            val rtf = if (audioSec > 0.01f) (elapsedMs / 1000f) / audioSec else 0f
            Log.i(
                TAG,
                String.format(
                    "[CustomVitsPerf] chars=%d speed=%.2f sr=%d ms=%d audio=%.2fs RTF=%.3f",
                    cleanText.length, safeSpeed, sr, elapsedMs, audioSec, rtf
                )
            )

            val chunkLen = (sr / 2).coerceAtLeast(4096)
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
            lastError = t.message ?: tr("定制 VITS 合成异常", "Custom VITS synthesis error")
            Log.e(TAG, "CustomVits synthesize failed", t)
            -2
        }
    }

    override fun release() {
        cancelFlag.set(true)
        runCatching { tts.release() }
    }
}
