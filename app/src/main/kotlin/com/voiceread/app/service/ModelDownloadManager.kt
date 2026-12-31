package com.voiceread.app.service

import android.content.Context
import android.os.StatFs
import androidx.annotation.StringRes
import com.voiceread.app.R
import com.voiceread.tts.MiliVoice
import com.voiceread.cast.DirectorModel
import com.voiceread.purify.PurifyPaths
import com.voiceread.purify.SpeakerModels
import kotlinx.coroutines.flow.update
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
    @StringRes val titleRes: Int,
    @StringRes val subtitleRes: Int,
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
class ModelDownloadManager(private val context: Context) {
    companion object {
        const val PACK_SPEAKERS = "video_speakers"
        const val PACK_VOCALS = "video_vocals"
        const val PACK_TTS_MILI = "tts_mili"
        const val PACK_TTS_CUSTOM_VITS = "tts_custom_vits"
        const val PACK_TTS_17B_HQ = "tts_qwen3_17b_hq"
        private const val PREFS_NAME = "voiceread_model_prefs"
        private const val KEY_ACTIVE_TTS = "active_tts_engine"

        private val ALL_TTS_PACK_IDS = setOf(
            PACK_TTS_MILI,
            PACK_TTS_CUSTOM_VITS,
            PACK_TTS_17B_HQ
        )

        @StringRes
        fun engineNameRes(packId: String): Int = when (packId) {
            PACK_TTS_MILI -> R.string.engine_mili
            PACK_TTS_CUSTOM_VITS -> R.string.engine_custom
            PACK_TTS_17B_HQ -> R.string.engine_flagship
            else -> R.string.engine_offline
        }

        @StringRes
        fun engineShortNameRes(packId: String): Int = when (packId) {
            PACK_TTS_MILI -> R.string.engine_mili
            PACK_TTS_CUSTOM_VITS -> R.string.short_custom
            PACK_TTS_17B_HQ -> R.string.short_flagship
            else -> R.string.short_local
        }

        internal fun directorPacks() = DirectorModel.entries.map { model ->
            val (title, description) = when (model) {
                DirectorModel.STANDARD -> R.string.director_standard to R.string.director_standard_hint
                DirectorModel.DETAILED -> R.string.director_detailed to R.string.director_detailed_hint
                DirectorModel.LIGHT -> R.string.director_light to R.string.director_light_hint
            }
            ModelPackUiState(
                id = model.id, titleRes = title, subtitleRes = description,
                category = ModelPackCategory.AI_DIRECTOR,
                sizeLabel = model.displaySize, isRequired = false, isDownloaded = false,
                files = listOf(hfFile(
                    model.repo, model.fileName, "director/${model.fileName}",
                    model.size / (1024f * 1024f), minBytes = model.size, sha256 = model.sha256
                ))
            )
        }

        internal fun videoPacks(): List<ModelPackUiState> {
            fun github(path: String, relative: String, bytes: Long, sha: String): ModelFileSpec {
                val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/$path"
                return ModelFileSpec(relative, url, "https://ghfast.top/$url", bytes / 1048576f, bytes, sha)
            }
            return listOf(
                ModelPackUiState(PACK_SPEAKERS, R.string.video_pack, R.string.video_pack_hint,
                    ModelPackCategory.AUDIO_PURIFY, "45.6 MB", false, false, files = listOf(
                        hfFile("csukuangfj/sherpa-onnx-pyannote-segmentation-3-0", "model.onnx",
                            "speakers/segmentation.onnx", 5.72f, 5992913L,
                            "220ad67ca923bef2fa91f2390c786097bf305bceb5e261d4af67b38e938e1079"),
                        github("speaker-recongition-models/3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx",
                            "speakers/embedding.onnx", 39593762L,
                            "f1ee61be04000b50392a63442e5dd9feaea7e81dddd494d3647cf1c3d88a1498")
                    )),
                ModelPackUiState(PACK_VOCALS, R.string.video_vocals, R.string.video_vocals_hint,
                    ModelPackCategory.AUDIO_PURIFY, "29.7 MB", false, false, files = listOf(
                        github("source-separation-models/UVR_MDXNET_9482.onnx", "speakers/vocals.onnx",
                            29704738L, "9d78f8566fa8198065214ab628be1de966a500c57786695aa4b13e2b27a7727d")
                    ))
            )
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
        prefs.getString(KEY_ACTIVE_TTS, PACK_TTS_MILI)
            ?.takeIf { it in ALL_TTS_PACK_IDS }
            ?: PACK_TTS_MILI
    )
    val activeTtsEngineId: StateFlow<String> = _activeTtsEngineId.asStateFlow()

    @Volatile var useMirrorSource: Boolean = false
        private set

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
    fun directorLlmFile(model: DirectorModel): File = model.installedAt(modelsRoot)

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
        if (pref == PACK_TTS_MILI) return pref
        if (pref == PACK_TTS_CUSTOM_VITS && isCustomVitsReady()) return PACK_TTS_CUSTOM_VITS
        if (pref == PACK_TTS_17B_HQ && is17bReady()) return PACK_TTS_17B_HQ
        if (isCustomVitsReady()) return PACK_TTS_CUSTOM_VITS
        if (is17bReady()) return PACK_TTS_17B_HQ
        return PACK_TTS_MILI
    }

    fun activeTtsTierTag(): String = when (resolveEffectiveTtsEngineId()) {
        PACK_TTS_MILI -> "mili"
        PACK_TTS_CUSTOM_VITS -> "custom_vits"
        else -> "17b"
    }

    /**
     * 当前引擎权重版本指纹：升级定制 VITS 权重文件后自动变化，彻底避免旧音频缓存污染新音色。
     */
    fun activeModelVersionTag(): String = when (resolveEffectiveTtsEngineId()) {
        PACK_TTS_MILI -> MiliVoice.VERSION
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

    /** Run on the analysis worker, never on a Compose recomposition. */
    fun speakerModels(separate: Boolean): SpeakerModels {
        fun checked(spec: ModelFileSpec): File = File(modelsRoot, spec.relativePath).also {
            require(it.length() == spec.minBytes && computeFileSha256(it) == spec.sha256)
        }
        val packs = videoPacks()
        val files = packs.first().files
        fun File.pathIfReady() = takeIf { it.isFile }?.absolutePath
        return SpeakerModels(checked(files[0]), checked(files[1]),
            if (separate) checked(packs.last().files.single()) else null,
            PurifyPaths(gtcrnFile().pathIfReady(), sileroVadFile().pathIfReady(),
                senseVoiceModelFile().pathIfReady(), senseVoiceTokensFile().pathIfReady()))
    }

    fun isTtsCoreReady(): Boolean = _packs.value.any { it.id == resolveEffectiveTtsEngineId() && it.isDownloaded }
    fun isDirectorReady(model: DirectorModel): Boolean = directorLlmFile(model).let {
        it.isFile && it.length() == model.size
    }

    private fun isPackDownloaded(pack: ModelPackUiState): Boolean {
        if (pack.id == PACK_TTS_MILI) return true
        if (pack.id == PACK_TTS_CUSTOM_VITS) return isCustomVitsReady()
        if (pack.category == ModelPackCategory.AI_DIRECTOR) {
            return DirectorModel.entries.any { it.id == pack.id && isDirectorReady(it) }
        }
        return pack.files.all { f ->
            val target = File(modelsRoot, f.relativePath)
            target.isFile && if (f.sha256 != null) target.length() == f.minBytes else target.length() >= f.minBytes
        }
    }

    fun refreshStatus() {
        _packs.update { packs -> packs.map { it.copy(isDownloaded = isPackDownloaded(it)) } }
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
                        error(context.getString(R.string.zip_unsafe_path, rawName))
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
            if (extractedCount == 0) error(context.getString(R.string.zip_empty))

            // 定位 VITS 权重所在目录（兼容真 BERT 双 ONNX 包与旧版 model.onnx 包）
            val bertOnnx = stagingDir.walkTopDown()
                .firstOrNull { it.isFile && it.name == "bert_zh_int8.onnx" }
            val sourceRoot = if (bertOnnx != null) {
                val rootCandidate = bertOnnx.parentFile ?: stagingDir
                val hasVits = listOf("melo_2female_bert_fp32.onnx", "melo_3spk_bert_fp32.onnx", "vits_bert_fp32.onnx", "model.onnx")
                    .any { File(rootCandidate, it).isFile }
                if (!hasVits) error(context.getString(R.string.zip_missing_vits))
                if (!File(rootCandidate, "g2p_assets/jieba_dict.txt").isFile) {
                    error(context.getString(R.string.zip_missing_dictionary))
                }
                rootCandidate
            } else {
                val modelOnnx = stagingDir.walkTopDown()
                    .firstOrNull { it.isFile && it.name == "model.onnx" }
                    ?: error(context.getString(R.string.zip_missing_model))
                val legacyRoot = modelOnnx.parentFile ?: stagingDir
                val tokensFile = File(legacyRoot, "tokens.txt")
                val lexiconFile = File(legacyRoot, "lexicon.txt")
                if (!tokensFile.isFile || !lexiconFile.isFile) {
                    error(context.getString(R.string.zip_missing_lexicon))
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
            if (!isCustomVitsReady()) error(context.getString(R.string.zip_invalid))
            selectActiveTtsEngine(PACK_TTS_CUSTOM_VITS)
            updatePack(PACK_TTS_CUSTOM_VITS) {
                it.copy(isDownloading = false, isDownloaded = true, progress = 1f, error = null)
            }
            Result.success(Unit)
        } catch (t: Throwable) {
            runCatching { stagingDir.deleteRecursively() }
            updatePack(PACK_TTS_CUSTOM_VITS) {
                it.copy(isDownloading = false, progress = 0f, error = t.message ?: context.getString(R.string.zip_import_failed))
            }
            Result.failure(t)
        }
    }

    suspend fun downloadPack(packId: String) = withContext(Dispatchers.IO) {
        val pack = _packs.value.firstOrNull { it.id == packId } ?: return@withContext
        if (packId == PACK_TTS_MILI) return@withContext
        if (pack.isLocalImportOnly || pack.files.any { it.primaryUrl.isBlank() }) {
            refreshStatus()
            if (!isPackDownloaded(pack)) {
                updatePack(packId) {
                    it.copy(error = context.getString(R.string.zip_import_hint))
                }
            }
            return@withContext
        }
        synchronized(this@ModelDownloadManager) {
            if (_packs.value.any { it.id == packId && it.isDownloading }) return@withContext
            updatePack(packId) { it.copy(isDownloading = true, progress = 0f, error = null) }
        }
        try {
            val totalWeight = pack.files.sumOf { it.approxSizeMb.toDouble() }.coerceAtLeast(1.0)
            var completedWeight = 0.0

            for (spec in pack.files) {
                val dst = File(modelsRoot, spec.relativePath)
                dst.parentFile?.mkdirs()
                val alreadyValid = dst.isFile && dst.length() >= spec.minBytes &&
                    (spec.sha256.isNullOrBlank() || computeFileSha256(dst).equals(spec.sha256, ignoreCase = true))
                if (!alreadyValid) {
                    if (spec.sha256 != null) {
                        val remaining = spec.minBytes - File(dst.path + ".part").length().coerceIn(0L, spec.minBytes)
                        check(StatFs(modelsRoot.path).availableBytes >= remaining + 32L * 1024 * 1024) {
                            context.getString(R.string.director_no_space)
                        }
                    }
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
                                "$first | ${context.getString(R.string.fallback_source)}: $second",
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
            updatePack(packId) { it.copy(isDownloading = false, error = t.message ?: context.getString(R.string.download_interrupted)) }
        }
    }

    fun deletePack(packId: String) {
        val pack = _packs.value.firstOrNull { it.id == packId } ?: return
        if (pack.isDownloading || packId == PACK_TTS_MILI) return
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
                if (loc.isNullOrBlank()) error(context.getString(R.string.missing_location, code))
                currentUrl = URL(currentUrl, loc)
                continue
            }
            conn = c
            break
        }
        val activeConn = conn ?: error(context.getString(R.string.too_many_redirects))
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
                error(context.getString(R.string.checksum_failed))
            }
        }
        if (dst.exists()) dst.delete()
        if (!partFile.renameTo(dst)) {
            partFile.delete()
            error(context.getString(R.string.file_save_failed, dst.name))
        }
    }

    private fun updatePack(id: String, block: (ModelPackUiState) -> ModelPackUiState) {
        _packs.update { packs -> packs.map { if (it.id == id) block(it) else it } }
    }

    private fun buildInitialPacks(): List<ModelPackUiState> {
        val list = listOf(
            ModelPackUiState(
                id = PACK_TTS_MILI, titleRes = R.string.pack_mili, subtitleRes = R.string.mili_hint,
                category = ModelPackCategory.TTS_CORE, sizeLabel = "16.34 MiB",
                isRequired = true, isDownloaded = true, files = emptyList()
            ),
            ModelPackUiState(
                id = PACK_TTS_CUSTOM_VITS,
                titleRes = R.string.pack_custom,
                subtitleRes = R.string.pack_custom_details,
                category = ModelPackCategory.TTS_CORE,
                sizeLabel = "~183 MB",
                isRequired = false,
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
                titleRes = R.string.pack_flagship,
                subtitleRes = R.string.pack_flagship_details,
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
                titleRes = R.string.pack_cleanup,
                subtitleRes = R.string.pack_cleanup_details,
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
                titleRes = R.string.pack_transcription,
                subtitleRes = R.string.pack_transcription_details,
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
        ) + videoPacks() + directorPacks()
        return list.map { pack ->
            pack.copy(isDownloaded = isPackDownloaded(pack))
        }
    }
}
