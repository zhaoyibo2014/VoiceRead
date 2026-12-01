package com.voiceread.app.service

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

enum class ModelPackCategory { TTS_CORE, AUDIO_PURIFY, ASR_ICL, AI_DIRECTOR }

data class ModelFileSpec(
    val relativePath: String,
    val primaryUrl: String,
    val mirrorUrl: String,
    val approxSizeMb: Float,
    val minBytes: Long = 1024L
)

data class ModelPackUiState(
    val id: String,
    val title: String,
    val subtitle: String,
    val category: ModelPackCategory,
    val sizeLabel: String,
    val isRequired: Boolean,
    val isDownloaded: Boolean,
    val isDownloading: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null,
    val files: List<ModelFileSpec>
)

/**
 * 模块化本地离线模型中心（支持 HTTP Range 断点续传、多源镜像切换、按需清理释放空间）。
 * 所有模型均下载至应用私有目录 files/models/，下载完即可永久断网离线使用，覆盖安装完整保留。
 */
class ModelDownloadManager(context: Context) {
    companion object {
        const val PACK_TTS_FAST_CLONE = "tts_fast_clone_v2"
        const val PACK_TTS_17B_HQ = "tts_qwen3_17b_hq"
        const val PACK_TTS_06B_Q4 = "tts_qwen3_q4"
        private const val PREFS_NAME = "voiceread_model_prefs"
        private const val KEY_ACTIVE_TTS = "active_tts_engine"

        private val ALL_TTS_PACK_IDS = setOf(PACK_TTS_FAST_CLONE, PACK_TTS_17B_HQ, PACK_TTS_06B_Q4)

        fun displayNameForEngine(packId: String): String = when (packId) {
            PACK_TTS_FAST_CLONE -> "极速克隆引擎"
            PACK_TTS_17B_HQ -> "1.7B 旗舰剧场引擎"
            PACK_TTS_06B_Q4 -> "0.6B 轻量原声引擎"
            else -> "离线语音引擎"
        }

        fun shortLabelForEngine(packId: String): String = when (packId) {
            PACK_TTS_FAST_CLONE -> "极速克隆"
            PACK_TTS_17B_HQ -> "1.7B 旗舰"
            PACK_TTS_06B_Q4 -> "0.6B 轻量"
            else -> "本地引擎"
        }

        private fun hfFile(repo: String, path: String, relDst: String, sizeMb: Float, minBytes: Long = 1024L) =
            ModelFileSpec(
                relativePath = relDst,
                primaryUrl = "https://huggingface.co/$repo/resolve/main/$path",
                mirrorUrl = "https://hf-mirror.com/$repo/resolve/main/$path",
                approxSizeMb = sizeMb,
                minBytes = minBytes
            )
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val modelsRoot = File(context.filesDir, "models").apply { mkdirs() }

    private val _packs = MutableStateFlow(buildInitialPacks())
    val packs: StateFlow<List<ModelPackUiState>> = _packs.asStateFlow()

    private val _activeTtsEngineId = MutableStateFlow(
        prefs.getString(KEY_ACTIVE_TTS, PACK_TTS_FAST_CLONE) ?: PACK_TTS_FAST_CLONE
    )
    val activeTtsEngineId: StateFlow<String> = _activeTtsEngineId.asStateFlow()

    @Volatile private var useMirrorSource: Boolean = false

    init {
        val effective = resolveEffectiveTtsEngineId()
        if (effective != _activeTtsEngineId.value) {
            _activeTtsEngineId.value = effective
        }
    }

    fun setUseMirror(useMirror: Boolean) {
        useMirrorSource = useMirror
    }

    fun fastModelDir(): File = File(modelsRoot, "fast_tts")
    fun talker06bFile(): File = File(modelsRoot, "tts/qwen-talker-0.6b-base-Q4_K_M.gguf")
    fun codec06bFile(): File = File(modelsRoot, "tts/qwen-tokenizer-12hz-Q4_K_M.gguf")
    fun talker17bFile(): File = File(modelsRoot, "tts/qwen-talker-1.7b-base-Q4_K_M.gguf")
    fun codec17bFile(): File = File(modelsRoot, "tts/qwen-tokenizer-12hz-Q8_0.gguf")
    fun gtcrnFile(): File = File(modelsRoot, "purify/gtcrn_simple.onnx")
    fun sileroVadFile(): File = File(modelsRoot, "purify/silero_vad.onnx")
    fun senseVoiceModelFile(): File = File(modelsRoot, "asr/model.int8.onnx")
    fun senseVoiceTokensFile(): File = File(modelsRoot, "asr/tokens.txt")
    fun directorLlmFile(): File = File(modelsRoot, "director/Qwen3-0.6B-Q4_K_M.gguf")

    fun isFastCloneReady(): Boolean {
        val pack = _packs.value.firstOrNull { it.id == PACK_TTS_FAST_CLONE } ?: return false
        return pack.files.all { f ->
            val target = File(modelsRoot, f.relativePath)
            target.isFile && target.length() >= f.minBytes
        }
    }

    fun is17bReady(): Boolean = talker17bFile().isFile && codec17bFile().isFile
    fun is06bReady(): Boolean = talker06bFile().isFile && codec06bFile().isFile

    fun resolveEffectiveTtsEngineId(): String {
        val pref = _activeTtsEngineId.value
        if (pref == PACK_TTS_FAST_CLONE && isFastCloneReady()) return PACK_TTS_FAST_CLONE
        if (pref == PACK_TTS_17B_HQ && is17bReady()) return PACK_TTS_17B_HQ
        if (pref == PACK_TTS_06B_Q4 && is06bReady()) return PACK_TTS_06B_Q4
        if (isFastCloneReady()) return PACK_TTS_FAST_CLONE
        if (is17bReady()) return PACK_TTS_17B_HQ
        if (is06bReady()) return PACK_TTS_06B_Q4
        return pref
    }

    fun activeTtsTierTag(): String = when (resolveEffectiveTtsEngineId()) {
        PACK_TTS_FAST_CLONE -> "fast"
        PACK_TTS_17B_HQ -> "17b"
        else -> "06b"
    }

    fun activeTalkerGgufFile(): File =
        if (resolveEffectiveTtsEngineId() == PACK_TTS_17B_HQ) talker17bFile() else talker06bFile()

    fun activeCodecGgufFile(): File =
        if (resolveEffectiveTtsEngineId() == PACK_TTS_17B_HQ) codec17bFile() else codec06bFile()

    fun selectActiveTtsEngine(packId: String) {
        if (packId !in ALL_TTS_PACK_IDS) return
        _activeTtsEngineId.value = packId
        prefs.edit().putString(KEY_ACTIVE_TTS, packId).apply()
    }

    fun isTtsCoreReady(): Boolean = isFastCloneReady() || is17bReady() || is06bReady()
    fun isDirectorReady(): Boolean = directorLlmFile().isFile

    fun refreshStatus() {
        _packs.value = _packs.value.map { pack ->
            pack.copy(
                isDownloaded = pack.files.all { f ->
                    val target = File(modelsRoot, f.relativePath)
                    target.isFile && target.length() >= f.minBytes
                }
            )
        }
        val effective = resolveEffectiveTtsEngineId()
        if (effective != _activeTtsEngineId.value) {
            _activeTtsEngineId.value = effective
        }
    }

    suspend fun downloadPack(packId: String) = withContext(Dispatchers.IO) {
        val pack = _packs.value.firstOrNull { it.id == packId } ?: return@withContext
        updatePack(packId) { it.copy(isDownloading = true, progress = 0f, error = null) }
        try {
            val totalWeight = pack.files.sumOf { it.approxSizeMb.toDouble() }.coerceAtLeast(1.0)
            var completedWeight = 0.0

            for (spec in pack.files) {
                val dst = File(modelsRoot, spec.relativePath)
                dst.parentFile?.mkdirs()
                if (!dst.isFile || dst.length() < spec.minBytes) {
                    val primary = if (useMirrorSource) spec.mirrorUrl else spec.primaryUrl
                    val fallback = if (useMirrorSource) spec.primaryUrl else spec.mirrorUrl
                    try {
                        downloadFileWithResume(primary, dst, (spec.approxSizeMb * 1024f * 1024f).toLong()) { fileFrac ->
                            val overall = ((completedWeight + spec.approxSizeMb * fileFrac) / totalWeight)
                                .toFloat().coerceIn(0f, 0.99f)
                            updatePack(packId) { it.copy(progress = overall) }
                        }
                    } catch (_: Exception) {
                        downloadFileWithResume(fallback, dst, (spec.approxSizeMb * 1024f * 1024f).toLong()) { fileFrac ->
                            val overall = ((completedWeight + spec.approxSizeMb * fileFrac) / totalWeight)
                                .toFloat().coerceIn(0f, 0.99f)
                            updatePack(packId) { it.copy(progress = overall) }
                        }
                    }
                }
                completedWeight += spec.approxSizeMb
            }
            updatePack(packId) { it.copy(isDownloading = false, isDownloaded = true, progress = 1f, error = null) }
            if (packId in ALL_TTS_PACK_IDS) {
                selectActiveTtsEngine(packId)
            }
        } catch (t: Throwable) {
            updatePack(packId) { it.copy(isDownloading = false, error = t.message ?: "下载中断，点击可断点续传") }
        }
    }

    fun deletePack(packId: String) {
        val pack = _packs.value.firstOrNull { it.id == packId } ?: return
        pack.files.forEach { f ->
            File(modelsRoot, f.relativePath).delete()
            File(modelsRoot, f.relativePath + ".part").delete()
        }
        if (packId == PACK_TTS_FAST_CLONE) {
            File(fastModelDir(), "openvoice/matcha_base_se.bin").delete()
            File(fastModelDir(), "openvoice/melo_base_se.bin").delete()
        }
        refreshStatus()
    }

    private fun downloadFileWithResume(
        urlStr: String,
        dst: File,
        fallbackExpectedBytes: Long,
        onProgress: (Float) -> Unit
    ) {
        val partFile = File(dst.parentFile, dst.name + ".part")
        var existingBytes = if (partFile.isFile) partFile.length() else 0L

        var currentUrl = URL(urlStr)
        var conn: HttpURLConnection? = null
        var code = -1
        for (hop in 0 until 8) {
            val c = (currentUrl.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "VoiceRead/1.0")
                if (existingBytes > 0L) {
                    setRequestProperty("Range", "bytes=$existingBytes-")
                }
            }
            code = c.responseCode
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) error("HTTP $code missing Location")
                currentUrl = URL(currentUrl, loc)
                continue
            }
            conn = c
            break
        }
        val activeConn = conn ?: error("Too many redirects")
        if (code == 416) {
            activeConn.disconnect()
            partFile.renameTo(dst)
            onProgress(1f)
            return
        }
        if (code !in 200..299) {
            activeConn.disconnect()
            error("HTTP $code")
        }
        val append = (code == 206)
        if (!append) existingBytes = 0L

        val contentLen = activeConn.contentLengthLong
        val totalSize = if (contentLen > 0) existingBytes + contentLen else fallbackExpectedBytes.coerceAtLeast(1L)

        activeConn.inputStream.use { input ->
            FileOutputStream(partFile, append).use { fos ->
                val buf = ByteArray(65536)
                var downloaded = existingBytes
                var lastEmit = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    downloaded += n
                    val now = System.currentTimeMillis()
                    if (now - lastEmit >= 180L) {
                        lastEmit = now
                        onProgress((downloaded.toDouble() / totalSize).toFloat().coerceIn(0f, 0.99f))
                    }
                }
                fos.flush()
            }
        }
        activeConn.disconnect()
        if (dst.exists()) dst.delete()
        partFile.renameTo(dst)
        onProgress(1f)
    }

    private fun updatePack(id: String, block: (ModelPackUiState) -> ModelPackUiState) {
        _packs.value = _packs.value.map { if (it.id == id) block(it) else it }
    }

    private fun buildInitialPacks(): List<ModelPackUiState> {
        val matchaRepo = "csukuangfj/matcha-icefall-zh-baker"
        val ovRepo = "voiceclonnx/openvoice-v2"

        val list = listOf(
            ModelPackUiState(
                id = PACK_TTS_FAST_CLONE,
                title = "极速克隆语音引擎 (日常推荐)",
                subtitle = "Matcha-TTS + Vocos + OpenVoice V2 · 约 263 MB，实时 3~5 倍速离线克隆，长篇听书丝滑低发热",
                category = ModelPackCategory.TTS_CORE,
                sizeLabel = "~263 MB",
                isRequired = true,
                isDownloaded = false,
                files = listOf(
                    hfFile(matchaRepo, "model-steps-3.onnx", "fast_tts/matcha/model-steps-3.onnx", 72.12f),
                    ModelFileSpec(
                        relativePath = "fast_tts/matcha/vocos-22khz-univ.onnx",
                        primaryUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/vocos-22khz-univ.onnx",
                        mirrorUrl = "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/vocoder-models/vocos-22khz-univ.onnx",
                        approxSizeMb = 51.39f
                    ),
                    hfFile(matchaRepo, "lexicon.txt", "fast_tts/matcha/lexicon.txt", 1.30f),
                    hfFile(matchaRepo, "tokens.txt", "fast_tts/matcha/tokens.txt", 0.02f, minBytes = 100L),
                    hfFile(matchaRepo, "date.fst", "fast_tts/matcha/date.fst", 0.06f),
                    hfFile(matchaRepo, "number.fst", "fast_tts/matcha/number.fst", 0.06f),
                    hfFile(matchaRepo, "phone.fst", "fast_tts/matcha/phone.fst", 0.08f),
                    hfFile(matchaRepo, "dict/hmm_model.utf8", "fast_tts/matcha/dict/hmm_model.utf8", 0.50f),
                    hfFile(matchaRepo, "dict/idf.utf8", "fast_tts/matcha/dict/idf.utf8", 5.72f),
                    hfFile(matchaRepo, "dict/jieba.dict.utf8", "fast_tts/matcha/dict/jieba.dict.utf8", 4.84f),
                    hfFile(matchaRepo, "dict/stop_words.utf8", "fast_tts/matcha/dict/stop_words.utf8", 0.01f),
                    hfFile(matchaRepo, "dict/user.dict.utf8", "fast_tts/matcha/dict/user.dict.utf8", 0.79f),
                    hfFile(matchaRepo, "dict/pos_dict/char_state_tab.utf8", "fast_tts/matcha/dict/pos_dict/char_state_tab.utf8", 0.31f),
                    hfFile(matchaRepo, "dict/pos_dict/prob_emit.utf8", "fast_tts/matcha/dict/pos_dict/prob_emit.utf8", 1.61f),
                    hfFile(matchaRepo, "dict/pos_dict/prob_start.utf8", "fast_tts/matcha/dict/pos_dict/prob_start.utf8", 0.01f),
                    hfFile(matchaRepo, "dict/pos_dict/prob_trans.utf8", "fast_tts/matcha/dict/pos_dict/prob_trans.utf8", 0.12f),
                    hfFile(ovRepo, "tone_ref_encoder.onnx", "fast_tts/openvoice/tone_ref_encoder.onnx", 3.11f),
                    hfFile(ovRepo, "tone_converter.onnx", "fast_tts/openvoice/tone_converter.onnx", 122.12f)
                )
            ),
            ModelPackUiState(
                id = PACK_TTS_17B_HQ,
                title = "旗舰剧场语音引擎 (1.7B · 高还原)",
                subtitle = "Qwen3-TTS-1.7B-Base (Q4_K_M) + 12Hz Tokenizer (Q8_0) · 还原度与气息细节拉满，建议搭配「缓存本章」享用",
                category = ModelPackCategory.TTS_CORE,
                sizeLabel = "~1.51 GB",
                isRequired = true,
                isDownloaded = false,
                files = listOf(
                    ModelFileSpec(
                        relativePath = "tts/qwen-talker-1.7b-base-Q4_K_M.gguf",
                        primaryUrl = "https://huggingface.co/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-talker-1.7b-base-Q4_K_M.gguf",
                        mirrorUrl = "https://hf-mirror.com/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-talker-1.7b-base-Q4_K_M.gguf",
                        approxSizeMb = 1219f
                    ),
                    ModelFileSpec(
                        relativePath = "tts/qwen-tokenizer-12hz-Q8_0.gguf",
                        primaryUrl = "https://huggingface.co/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-tokenizer-12hz-Q8_0.gguf",
                        mirrorUrl = "https://hf-mirror.com/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-tokenizer-12hz-Q8_0.gguf",
                        approxSizeMb = 291f
                    )
                )
            ),
            ModelPackUiState(
                id = PACK_TTS_06B_Q4,
                title = "轻量原声语音引擎 (0.6B)",
                subtitle = "Qwen3-TTS-0.6B-Base (Q4_K_M) · 多语种拟真语气与低内存平衡档位",
                category = ModelPackCategory.TTS_CORE,
                sizeLabel = "~884 MB",
                isRequired = true,
                isDownloaded = false,
                files = listOf(
                    ModelFileSpec(
                        relativePath = "tts/qwen-talker-0.6b-base-Q4_K_M.gguf",
                        primaryUrl = "https://huggingface.co/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-talker-0.6b-base-Q4_K_M.gguf",
                        mirrorUrl = "https://hf-mirror.com/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-talker-0.6b-base-Q4_K_M.gguf",
                        approxSizeMb = 629f
                    ),
                    ModelFileSpec(
                        relativePath = "tts/qwen-tokenizer-12hz-Q4_K_M.gguf",
                        primaryUrl = "https://huggingface.co/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-tokenizer-12hz-Q4_K_M.gguf",
                        mirrorUrl = "https://hf-mirror.com/Serveurperso/Qwen3-TTS-GGUF/resolve/main/qwen-tokenizer-12hz-Q4_K_M.gguf",
                        approxSizeMb = 255f
                    )
                )
            ),
            ModelPackUiState(
                id = "purify_lite",
                title = "端侧人声净化包 (去噪 + 自动选段)",
                subtitle = "GTCRN 降噪去混响 + Silero VAD 优选黄金干声 · 用完即销进程 0 残留",
                category = ModelPackCategory.AUDIO_PURIFY,
                sizeLabel = "~1.2 MB",
                isRequired = false,
                isDownloaded = false,
                files = listOf(
                    ModelFileSpec(
                        relativePath = "purify/gtcrn_simple.onnx",
                        primaryUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx",
                        mirrorUrl = "https://ghfast.top/https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx",
                        approxSizeMb = 0.55f
                    ),
                    ModelFileSpec(
                        relativePath = "purify/silero_vad.onnx",
                        primaryUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                        mirrorUrl = "https://ghfast.top/https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx",
                        approxSizeMb = 0.65f
                    )
                )
            ),
            ModelPackUiState(
                id = "asr_sensevoice",
                title = "高保真自动字幕识别 (可选)",
                subtitle = "SenseVoice INT8 多语离线转写 · 进一步拉满 ICL 克隆语气神韵",
                category = ModelPackCategory.ASR_ICL,
                sizeLabel = "~228 MB",
                isRequired = false,
                isDownloaded = false,
                files = listOf(
                    ModelFileSpec(
                        relativePath = "asr/model.int8.onnx",
                        primaryUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                        mirrorUrl = "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
                        approxSizeMb = 228f
                    ),
                    ModelFileSpec(
                        relativePath = "asr/tokens.txt",
                        primaryUrl = "https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                        mirrorUrl = "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
                        approxSizeMb = 0.3f
                    )
                )
            ),
            ModelPackUiState(
                id = "director_qwen3_06b",
                title = "本地 AI 剧本导演 (可选 · 复杂群戏精修)",
                subtitle = "Qwen3-0.6B-Instruct (Q4_K_M) · 保底已有零模型引擎，此包专为 3 人以上群戏消歧",
                category = ModelPackCategory.AI_DIRECTOR,
                sizeLabel = "~400 MB",
                isRequired = false,
                isDownloaded = false,
                files = listOf(
                    ModelFileSpec(
                        relativePath = "director/Qwen3-0.6B-Q4_K_M.gguf",
                        primaryUrl = "https://huggingface.co/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
                        mirrorUrl = "https://hf-mirror.com/unsloth/Qwen3-0.6B-GGUF/resolve/main/Qwen3-0.6B-Q4_K_M.gguf",
                        approxSizeMb = 400f
                    )
                )
            )
        )
        return list.map { pack ->
            pack.copy(
                isDownloaded = pack.files.all { f ->
                    val target = File(modelsRoot, f.relativePath)
                    target.isFile && target.length() >= f.minBytes
                }
            )
        }
    }
}
