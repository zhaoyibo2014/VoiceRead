package com.voiceread.app.service

import android.content.Context
import com.voiceread.book.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

enum class ModelPackCategory { TTS_CORE, AUDIO_PURIFY, ASR_ICL, AI_DIRECTOR }

data class ModelFileSpec(
    val relativePath: String,
    val primaryUrl: String,
    val mirrorUrl: String,
    val approxSizeMb: Float,
    val minBytes: Long = 1024L,
    val sha256: String? = null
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
    val isLocalImportOnly: Boolean = false,
    val progress: Float = 0f,
    val error: String? = null,
    val files: List<ModelFileSpec>
)

/**
 * 模块化本地离线模型中心（支持 HTTP Range 断点续传、SHA-256 原子校验、多源镜像切换、本地 ZIP 导入与按需清理）。
 * 所有模型均保存至应用私有目录 files/models/，就绪后即可永久断网离线运行，覆盖安装完整保留。
 */
class ModelDownloadManager(context: Context) {
    companion object {
        const val PACK_TTS_CUSTOM_VITS = "tts_custom_vits"
        const val PACK_TTS_17B_HQ = "tts_qwen3_17b_hq"
        private const val PREFS_NAME = "voiceread_model_prefs"
        private const val KEY_ACTIVE_TTS = "active_tts_engine"

        private val ALL_TTS_PACK_IDS = setOf(
            PACK_TTS_CUSTOM_VITS,
            PACK_TTS_17B_HQ
        )

        fun displayNameForEngine(packId: String): String = when (packId) {
            PACK_TTS_CUSTOM_VITS -> tr("专属定制引擎 (44.1kHz)", "Custom engine (44.1 kHz)")
            PACK_TTS_17B_HQ -> tr("1.7B 旗舰剧场引擎", "1.7B flagship engine")
            else -> tr("离线语音引擎", "Offline speech engine")
        }

        fun shortLabelForEngine(packId: String): String = when (packId) {
            PACK_TTS_CUSTOM_VITS -> tr("专属定制", "Custom")
            PACK_TTS_17B_HQ -> tr("1.7B 旗舰", "1.7B flagship")
            else -> tr("本地引擎", "Local")
        }

        private fun hfFile(
            repo: String,
            path: String,
            relDst: String,
            sizeMb: Float,
            minBytes: Long = 1024L,
            sha256: String? = null
        ) = ModelFileSpec(
            relativePath = relDst,
            primaryUrl = "https://huggingface.co/$repo/resolve/main/$path",
            mirrorUrl = "https://hf-mirror.com/$repo/resolve/main/$path",
            approxSizeMb = sizeMb,
            minBytes = minBytes,
            sha256 = sha256
        )

        internal fun computeFileSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            BufferedInputStream(FileInputStream(file)).use { bis ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = bis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val modelsRoot = File(context.filesDir, "models").apply { mkdirs() }

    private val _packs = MutableStateFlow(buildInitialPacks())
    val packs: StateFlow<List<ModelPackUiState>> = _packs.asStateFlow()

    private val _activeTtsEngineId = MutableStateFlow(
        prefs.getString(KEY_ACTIVE_TTS, PACK_TTS_CUSTOM_VITS)
            ?.takeIf { it in ALL_TTS_PACK_IDS }
            ?: PACK_TTS_CUSTOM_VITS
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

    fun customVitsModelDir(): File = File(modelsRoot, "custom_vits")
    fun talker17bFile(): File = File(modelsRoot, "tts/qwen-talker-1.7b-base-Q4_K_M.gguf")
    fun codec17bFile(): File = File(modelsRoot, "tts/qwen-tokenizer-12hz-Q8_0.gguf")
    fun gtcrnFile(): File = File(modelsRoot, "purify/gtcrn_simple.onnx")
    fun sileroVadFile(): File = File(modelsRoot, "purify/silero_vad.onnx")
    fun senseVoiceModelFile(): File = File(modelsRoot, "asr/model.int8.onnx")
    fun senseVoiceTokensFile(): File = File(modelsRoot, "asr/tokens.txt")
    fun directorLlmFile(): File = File(modelsRoot, "director/Qwen3-0.6B-Q4_K_M.gguf")

    fun isBertCustomVitsReady(): Boolean {
        val dir = customVitsModelDir()
        val bert = File(dir, "bert_zh_int8.onnx")
        val vits = listOf("melo_2female_bert_fp32.onnx", "melo_3spk_bert_fp32.onnx", "vits_bert_fp32.onnx", "model.onnx")
            .map { File(dir, it) }
            .firstOrNull { it.isFile && it.length() >= 1024L * 1024L }
        val dict = File(dir, "g2p_assets/jieba_dict.txt")
        val vocab = File(dir, "bert_tokenizer/vocab.txt").takeIf { it.isFile }
            ?: File(dir, "vocab.txt").takeIf { it.isFile }
        return bert.isFile && bert.length() >= 1024L * 1024L &&
            vits != null && dict.isFile && vocab != null
    }

    fun isCustomVitsReady(): Boolean {
        if (isBertCustomVitsReady()) return true
        val dir = customVitsModelDir()
        val model = File(dir, "model.onnx")
        val tokens = File(dir, "tokens.txt")
        val lexicon = File(dir, "lexicon.txt")
        return model.isFile && model.length() >= 1024L * 1024L &&
            tokens.isFile && tokens.length() >= 100L &&
            lexicon.isFile && lexicon.length() >= 1024L
    }

    fun is17bReady(): Boolean = talker17bFile().isFile && codec17bFile().isFile

    fun resolveEffectiveTtsEngineId(): String {
        val pref = _activeTtsEngineId.value
        if (pref == PACK_TTS_CUSTOM_VITS && isCustomVitsReady()) return PACK_TTS_CUSTOM_VITS
        if (pref == PACK_TTS_17B_HQ && is17bReady()) return PACK_TTS_17B_HQ
        if (isCustomVitsReady()) return PACK_TTS_CUSTOM_VITS
        if (is17bReady()) return PACK_TTS_17B_HQ
        return PACK_TTS_CUSTOM_VITS
    }

    fun activeTtsTierTag(): String = when (resolveEffectiveTtsEngineId()) {
        PACK_TTS_CUSTOM_VITS -> "custom_vits"
        else -> "17b"
    }

    /**
     * 当前引擎权重版本指纹：升级定制 VITS 权重文件后自动变化，彻底避免旧音频缓存污染新音色。
     */
    fun activeModelVersionTag(): String = when (resolveEffectiveTtsEngineId()) {
        PACK_TTS_CUSTOM_VITS -> {
            val dir = customVitsModelDir()
            val bert = File(dir, "bert_zh_int8.onnx")
            val bertVits = listOf("melo_2female_bert_fp32.onnx", "melo_3spk_bert_fp32.onnx", "vits_bert_fp32.onnx", "model.onnx")
                .map { File(dir, it) }
                .firstOrNull { it.isFile && it.length() >= 1024L * 1024L }
            if (bert.isFile && bertVits != null && File(dir, "g2p_assets/jieba_dict.txt").isFile) {
                "cv_bert2f_${bertVits.length()}_${bert.length()}_${bertVits.lastModified() / 1000L}"
            } else {
                val f = File(dir, "model.onnx")
                if (f.isFile) "cv_${f.length()}_${f.lastModified() / 1000L}" else "cv_v1"
            }
        }
        else -> "qwen17b_v1"
    }

    fun activeTalkerGgufFile(): File = talker17bFile()

    fun activeCodecGgufFile(): File = codec17bFile()

    fun selectActiveTtsEngine(packId: String) {
        if (packId !in ALL_TTS_PACK_IDS) return
        _activeTtsEngineId.value = packId
        prefs.edit().putString(KEY_ACTIVE_TTS, packId).apply()
    }

    fun isTtsCoreReady(): Boolean = isCustomVitsReady() || is17bReady()
    fun isDirectorReady(): Boolean = directorLlmFile().isFile

    private fun isPackDownloaded(pack: ModelPackUiState): Boolean {
        if (pack.id == PACK_TTS_CUSTOM_VITS) return isCustomVitsReady()
        return pack.files.all { f ->
            val target = File(modelsRoot, f.relativePath)
            target.isFile && target.length() >= f.minBytes
        }
    }

    fun refreshStatus() {
        _packs.value = _packs.value.map { pack ->
            pack.copy(isDownloaded = isPackDownloaded(pack))
        }
        val effective = resolveEffectiveTtsEngineId()
        if (effective != _activeTtsEngineId.value) {
            _activeTtsEngineId.value = effective
        }
    }

    /**
     * 从本地 ZIP 归档原子导入专属定制 VITS 模型包至 `files/models/custom_vits/`
     * （自动兼容顶层带单个子目录或直接平铺文件两种打包方式，带 Zip Slip 路径越界防护）。
     */
    suspend fun importCustomVitsZip(zipStream: InputStream): Result<Unit> = withContext(Dispatchers.IO) {
        updatePack(PACK_TTS_CUSTOM_VITS) { it.copy(isDownloading = true, progress = 0.05f, error = null) }
        val stagingDir = File(modelsRoot, "custom_vits_staging_${System.currentTimeMillis()}")
        try {
            stagingDir.mkdirs()
            val stagingCanon = stagingDir.canonicalPath + File.separator
            var extractedCount = 0
            ZipInputStream(BufferedInputStream(zipStream)).use { zis ->
                val buf = ByteArray(65536)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val rawName = entry.name.replace('\\', '/').trimStart('/')
                    if (rawName.isBlank() || rawName.startsWith("__MACOSX/") || rawName.contains("/._")) {
                        zis.closeEntry()
                        continue
                    }
                    val outFile = File(stagingDir, rawName)
                    val outCanon = outFile.canonicalPath
                    if (!outCanon.startsWith(stagingCanon)) {
                        error(tr("检测到非法压缩包路径：$rawName", "Unsafe path in zip: $rawName"))
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val n = zis.read(buf)
                                if (n <= 0) break
                                fos.write(buf, 0, n)
                            }
                            fos.flush()
                        }
                        extractedCount++
                    }
                    zis.closeEntry()
                }
            }
            if (extractedCount == 0) error(tr("压缩包内未找到模型文件", "No model files found in the zip"))

            // 定位 VITS 权重所在目录（兼容真 BERT 双 ONNX 包与旧版 model.onnx 包）
            val bertOnnx = stagingDir.walkTopDown()
                .firstOrNull { it.isFile && it.name == "bert_zh_int8.onnx" }
            val sourceRoot = if (bertOnnx != null) {
                val rootCandidate = bertOnnx.parentFile ?: stagingDir
                val hasVits = listOf("melo_2female_bert_fp32.onnx", "melo_3spk_bert_fp32.onnx", "vits_bert_fp32.onnx", "model.onnx")
                    .any { File(rootCandidate, it).isFile }
                if (!hasVits) error(tr("真 BERT 模型包缺少 VITS ONNX 权重文件", "True-BERT model pack is missing the VITS ONNX weights"))
                if (!File(rootCandidate, "g2p_assets/jieba_dict.txt").isFile) {
                    error(tr("真 BERT 模型包缺少 g2p_assets/jieba_dict.txt", "True-BERT model pack is missing g2p_assets/jieba_dict.txt"))
                }
                rootCandidate
            } else {
                val modelOnnx = stagingDir.walkTopDown()
                    .firstOrNull { it.isFile && it.name == "model.onnx" }
                    ?: error(tr("压缩包缺少 model.onnx 或 bert_zh_int8.onnx", "Zip is missing model.onnx or bert_zh_int8.onnx"))
                val legacyRoot = modelOnnx.parentFile ?: stagingDir
                val tokensFile = File(legacyRoot, "tokens.txt")
                val lexiconFile = File(legacyRoot, "lexicon.txt")
                if (!tokensFile.isFile || !lexiconFile.isFile) {
                    error(tr("压缩包缺少 tokens.txt 或 lexicon.txt", "Zip is missing tokens.txt or lexicon.txt"))
                }
                legacyRoot
            }

            updatePack(PACK_TTS_CUSTOM_VITS) { it.copy(progress = 0.85f) }

            val targetDir = customVitsModelDir()
            val backupDir = File(modelsRoot, "custom_vits_old_${System.currentTimeMillis()}")
            if (targetDir.exists()) {
                targetDir.renameTo(backupDir)
            }
            val moved = if (sourceRoot == stagingDir) {
                stagingDir.renameTo(targetDir)
            } else {
                sourceRoot.renameTo(targetDir).also { stagingDir.deleteRecursively() }
            }
            if (!moved) {
                targetDir.mkdirs()
                sourceRoot.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            if (backupDir.exists()) backupDir.deleteRecursively()

            refreshStatus()
            if (!isCustomVitsReady()) error(tr("模型包校验未通过，请确认包含完整 model.onnx / tokens.txt / lexicon.txt", "Model pack failed verification. It needs model.onnx, tokens.txt and lexicon.txt."))
            selectActiveTtsEngine(PACK_TTS_CUSTOM_VITS)
            updatePack(PACK_TTS_CUSTOM_VITS) {
                it.copy(isDownloading = false, isDownloaded = true, progress = 1f, error = null)
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            runCatching { stagingDir.deleteRecursively() }
            updatePack(PACK_TTS_CUSTOM_VITS) {
                it.copy(isDownloading = false, progress = 0f, error = t.message ?: tr("导入模型包失败", "Model pack import failed"))
            }
            Result.failure(t)
        }
    }

    suspend fun downloadPack(packId: String) = withContext(Dispatchers.IO) {
        val pack = _packs.value.firstOrNull { it.id == packId } ?: return@withContext
        if (pack.isLocalImportOnly || pack.files.any { it.primaryUrl.isBlank() }) {
            refreshStatus()
            if (!isPackDownloaded(pack)) {
                updatePack(packId) {
                    it.copy(error = tr("请点击导入本地模型包 (.zip)，或推送至 files/models/custom_vits/", "Tap to import a local model pack (.zip), or push it to files/models/custom_vits/"))
                }
            }
            return@withContext
        }
        updatePack(packId) { it.copy(isDownloading = true, progress = 0f, error = null) }
        try {
            val totalWeight = pack.files.sumOf { it.approxSizeMb.toDouble() }.coerceAtLeast(1.0)
            var completedWeight = 0.0

            for (spec in pack.files) {
                val dst = File(modelsRoot, spec.relativePath)
                dst.parentFile?.mkdirs()
                val alreadyValid = dst.isFile && dst.length() >= spec.minBytes &&
                    (spec.sha256.isNullOrBlank() || computeFileSha256(dst).equals(spec.sha256, ignoreCase = true))
                if (!alreadyValid) {
                    val primary = if (useMirrorSource) spec.mirrorUrl else spec.primaryUrl
                    val fallback = if (useMirrorSource) spec.primaryUrl else spec.mirrorUrl
                    try {
                        downloadFileWithResume(
                            urlStr = primary,
                            dst = dst,
                            fallbackExpectedBytes = (spec.approxSizeMb * 1024f * 1024f).toLong(),
                            expectedSha256 = spec.sha256
                        ) { fileFrac ->
                            val overall = ((completedWeight + spec.approxSizeMb * fileFrac) / totalWeight)
                                .toFloat().coerceIn(0f, 0.99f)
                            updatePack(packId) { it.copy(progress = overall) }
                        }
                    } catch (primaryError: Exception) {
                        try {
                            downloadFileWithResume(
                                urlStr = fallback,
                                dst = dst,
                                fallbackExpectedBytes = (spec.approxSizeMb * 1024f * 1024f).toLong(),
                                expectedSha256 = spec.sha256
                            ) { fileFrac ->
                                val overall = ((completedWeight + spec.approxSizeMb * fileFrac) / totalWeight)
                                    .toFloat().coerceIn(0f, 0.99f)
                                updatePack(packId) { it.copy(progress = overall) }
                            }
                        } catch (fallbackError: Exception) {
                            // 两个下载源都失败时同时报告两者的原因。此前只显示备用源的错误，
                            // 例如海外网络会看到 "hf-mirror.com 无法解析"，掩盖了主源失败的真实原因。
                            // When both sources fail, report both reasons instead of only the fallback's.
                            val first = primaryError.message ?: primaryError.javaClass.simpleName
                            val second = fallbackError.message ?: fallbackError.javaClass.simpleName
                            throw IllegalStateException(
                                "$first | ${tr("备用源", "fallback source")}: $second",
                                primaryError
                            )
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
            updatePack(packId) { it.copy(isDownloading = false, error = t.message ?: tr("下载中断，点击可断点续传", "Download interrupted. Tap to resume.")) }
        }
    }

    fun deletePack(packId: String) {
        val pack = _packs.value.firstOrNull { it.id == packId } ?: return
        if (packId == PACK_TTS_CUSTOM_VITS) {
            runCatching { customVitsModelDir().deleteRecursively() }
        } else {
            pack.files.forEach { f ->
                File(modelsRoot, f.relativePath).delete()
                File(modelsRoot, f.relativePath + ".part").delete()
            }
        }
        refreshStatus()
    }

    private fun downloadFileWithResume(
        urlStr: String,
        dst: File,
        fallbackExpectedBytes: Long,
        expectedSha256: String? = null,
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
            verifyAndPromotePart(partFile, dst, expectedSha256)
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
        verifyAndPromotePart(partFile, dst, expectedSha256)
        onProgress(1f)
    }

    private fun verifyAndPromotePart(partFile: File, dst: File, expectedSha256: String?) {
        if (!expectedSha256.isNullOrBlank()) {
            val actual = computeFileSha256(partFile)
            if (!actual.equals(expectedSha256.trim(), ignoreCase = true)) {
                partFile.delete()
                error(tr("文件校验失败 (SHA-256 不匹配)，请重新下载", "File check failed (SHA-256 mismatch). Download again."))
            }
        }
        if (dst.exists()) dst.delete()
        if (!partFile.renameTo(dst)) {
            partFile.delete()
            error(tr("原子落盘失败：${dst.name}", "Couldn't save file: ${dst.name}"))
        }
    }

    private fun updatePack(id: String, block: (ModelPackUiState) -> ModelPackUiState) {
        _packs.value = _packs.value.map { if (it.id == id) block(it) else it }
    }

    private fun buildInitialPacks(): List<ModelPackUiState> {
        val list = listOf(
            ModelPackUiState(
                id = PACK_TTS_CUSTOM_VITS,
                title = tr("专属定制离线引擎 (MeloTTS FP32 · 44.1kHz)", "Custom offline engine (MeloTTS FP32 · 44.1 kHz)"),
                subtitle = tr("单阶段端到端原生 44.1kHz 直出 · 免参考音频、零重采样损毁，内置温润护耳 DSP 与声学无损变速", "Single-stage native 44.1 kHz output · no reference audio, no resampling, built-in warm DSP and lossless speed control (Chinese voices)"),
                category = ModelPackCategory.TTS_CORE,
                sizeLabel = "~183 MB",
                isRequired = true,
                isDownloaded = false,
                isLocalImportOnly = true,
                files = listOf(
                    ModelFileSpec("custom_vits/model.onnx", "", "", 163f, minBytes = 1024L * 1024L),
                    ModelFileSpec("custom_vits/tokens.txt", "", "", 0.02f, minBytes = 100L),
                    ModelFileSpec("custom_vits/lexicon.txt", "", "", 1.5f, minBytes = 1024L)
                )
            ),
            ModelPackUiState(
                id = PACK_TTS_17B_HQ,
                title = tr("旗舰剧场语音引擎 (1.7B · 高还原)", "Flagship voice engine (1.7B · high fidelity)"),
                subtitle = tr("Qwen3-TTS-1.7B-Base (Q4_K_M) + 12Hz Tokenizer (Q8_0) · 还原度与气息细节拉满，建议搭配「缓存本章」享用", "Qwen3-TTS-1.7B-Base (Q4_K_M) + 12Hz Tokenizer (Q8_0) · best timbre and breath detail, multilingual; pair it with “Cache chapter”"),
                category = ModelPackCategory.TTS_CORE,
                sizeLabel = "~1.51 GB",
                isRequired = false,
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
                id = "purify_lite",
                title = tr("端侧人声净化包 (去噪 + 自动选段)", "On-device voice cleanup pack (denoise + auto-trim)"),
                subtitle = tr("GTCRN 降噪去混响 + Silero VAD 优选黄金干声 · 用完即销进程 0 残留", "GTCRN denoise and dereverb + Silero VAD picks the cleanest speech · process is destroyed after use"),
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
                title = tr("高保真自动字幕识别 (可选)", "High-accuracy automatic transcription (optional)"),
                subtitle = tr("SenseVoice INT8 多语离线转写 · 进一步拉满 ICL 克隆语气神韵", "SenseVoice INT8 multilingual offline transcription · improves ICL cloning further"),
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
                title = tr("本地 AI 剧本导演 (可选 · 复杂群戏精修)", "Local AI director (optional · refines complex group scenes)"),
                subtitle = tr("Qwen3-0.6B-Instruct (Q4_K_M) · 保底已有零模型引擎，此包专为 3 人以上群戏消歧", "Qwen3-0.6B-Instruct (Q4_K_M) · the rule-based engine already covers the basics; this pack disambiguates scenes with three or more speakers"),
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
            pack.copy(isDownloaded = isPackDownloaded(pack))
        }
    }
}
