package com.voiceread.app.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.DeadObjectException
import android.os.IBinder
import android.util.Log
import androidx.core.content.ContextCompat
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.book.SentenceSplitter
import com.voiceread.cast.ScriptLine
import com.voiceread.tts.ITtsDaemon
import com.voiceread.tts.ITtsStreamCallback
import com.voiceread.tts.TtsDaemonService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

data class PlaybackUiState(
    val isPlaying: Boolean = false,
    val isSynthesizing: Boolean = false,
    val bookId: String? = null,
    val bookTitle: String = "",
    val chapterIndex: Int = 0,
    val chapterTitle: String = "",
    val currentLineOrder: Int = -1,
    val currentLineText: String = "",
    val currentCharacterId: String = "",
    val currentCharacterName: String = "",
    val currentVoiceName: String = "",
    val currentCharacterColor: Long = 0xFF0A6655,
    val currentLineFromCache: Boolean = false,
    val languageOverride: String = "auto",
    val statusHint: String = "",
    val ttsProcessAlive: Boolean = false,
    val isPrecaching: Boolean = false,
    val precacheBookId: String? = null,
    val precacheChapterIndex: Int = -1,
    val precacheDone: Int = 0,
    val precacheTotal: Int = 0
)

private sealed interface PlaybackPacket {
    data class LineStarted(
        val lineOrder: Int,
        val text: String,
        val characterId: String,
        val characterName: String,
        val voiceName: String,
        val colorHex: Long,
        val fromCache: Boolean,
        val prebufferSamples: Int
    ) : PlaybackPacket

    data class AudioChunk(val pcm24k: FloatArray) : PlaybackPacket
    data object LineEnded : PlaybackPacket
    data object ChapterDone : PlaybackPacket
}

/**
 * 多人有声剧高性能三档引擎 + 本地章节缓存播放总控：
 *  - 优先命中本地章节 WAV 缓存（< 2ms 零 CPU 秒播，不启动推理子进程）；
 *  - 缓存未命中时按所选档位调度「极速克隆引擎」或「Qwen3-TTS 0.6B/1.7B」，边播边自动原子落盘缓存；
 *  - 支持一键后台「缓存本章」，整章离线预合成后随时 0 耗电畅听；
 *  - 生产者与 AudioTrack 消费者完全解耦，配合自适应首句预缓冲（极速 0.6s / Qwen 3.5s）消除卡顿。
 */
class TtsPlaybackController(
    private val context: Context,
    private val modelManager: ModelDownloadManager,
    val audioCache: ChapterAudioCacheManager,
    private val onLatentsExtracted: suspend (voiceId: String, spkPath: String, codesPath: String) -> Unit,
    private val onProgressUpdated: suspend (bookId: String, chapterIdx: Int, lineOrder: Int) -> Unit
) {
    companion object {
        private const val TAG = "VoiceReadPlayback"
        private const val SAMPLE_RATE = 24000
        private const val CACHE_PLAY_CHUNK_SAMPLES = 12000 // 0.5s
        private const val PREBUFFER_FAST_SAMPLES = SAMPLE_RATE * 6 / 10   // 0.6s
        private const val PREBUFFER_QWEN_SAMPLES = SAMPLE_RATE * 35 / 10  // 3.5s
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    @Volatile private var daemon: ITtsDaemon? = null
    @Volatile private var fgsActive: Boolean = false
    private var bindDeferred: CompletableDeferred<ITtsDaemon?>? = null
    private var playbackJob: Job? = null
    private var precacheJob: Job? = null
    private var prewarmJob: Job? = null
    private var audioTrack: AudioTrack? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val d = ITtsDaemon.Stub.asInterface(service)
            daemon = d
            _state.value = _state.value.copy(ttsProcessAlive = true)
            bindDeferred?.complete(d)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            daemon = null
            _state.value = _state.value.copy(
                ttsProcessAlive = false,
                isPlaying = false,
                isSynthesizing = false,
                isPrecaching = false
            )
        }
    }

    private suspend fun ensureDaemonBound(): ITtsDaemon? {
        daemon?.let { return it }
        val deferred = CompletableDeferred<ITtsDaemon?>()
        bindDeferred = deferred
        val intent = Intent(context, TtsDaemonService::class.java)
        val flags = Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT or Context.BIND_ABOVE_CLIENT
        context.bindService(intent, connection, flags)
        return withTimeoutOrNull(10_000L) { deferred.await() }
    }

    private suspend fun loadActiveEngineOnDaemon(d: ITtsDaemon): Pair<Boolean, String> {
        val engineId = modelManager.resolveEffectiveTtsEngineId()
        var loadErrorDetail = ""
        val loaded = try {
            if (engineId == ModelDownloadManager.PACK_TTS_FAST_CLONE) {
                d.ensureFastModelLoaded(modelManager.fastModelDir().absolutePath)
            } else {
                d.ensureModelLoaded(
                    modelManager.activeTalkerGgufFile().absolutePath,
                    modelManager.activeCodecGgufFile().absolutePath
                )
            }
        } catch (_: DeadObjectException) {
            daemon = null
            loadErrorDetail = "本地语音引擎意外中断，请重试"
            false
        } catch (t: Throwable) {
            loadErrorDetail = t.message?.take(80).orEmpty()
            false
        }
        if (loaded) return true to ""

        val nativeErr = if (loadErrorDetail.isBlank()) {
            runCatching { d.lastError }.getOrDefault("")
        } else ""
        val reason = loadErrorDetail.ifBlank { nativeErr.take(80) }
        val hint = when {
            engineId == ModelDownloadManager.PACK_TTS_FAST_CLONE && !modelManager.isFastCloneReady() ->
                "极速克隆模型文件缺失，请前往「模型」页重新下载"
            engineId != ModelDownloadManager.PACK_TTS_FAST_CLONE &&
                (!modelManager.activeTalkerGgufFile().isFile || !modelManager.activeCodecGgufFile().isFile) ->
                "本地模型文件缺失，请前往「模型」页重新下载"
            reason.isNotBlank() -> "本地引擎加载失败：$reason"
            else -> "本地引擎加载失败，请稍后重试或切换模型"
        }
        return false to hint
    }

    /**
     * 进入阅读器时在后台静默预热本地引擎（闲置 60 秒后仍会自动销毁归零内存）。
     */
    fun prewarmEngine() {
        if (!modelManager.isTtsCoreReady()) return
        if (prewarmJob?.isActive == true || _state.value.isPlaying || _state.value.isPrecaching) return
        prewarmJob = scope.launch {
            val d = ensureDaemonBound() ?: return@launch
            runCatching { loadActiveEngineOnDaemon(d) }
        }
    }

    fun setLanguageOverride(lang: String) {
        _state.value = _state.value.copy(languageOverride = lang)
    }

    /** 计算指定章节在当前引擎档位与配音方案下已缓存的句数 */
    fun buildChapterCacheKeys(
        bookId: String,
        chapterIndex: Int,
        scriptLines: List<ScriptLine>,
        characters: List<BookCharacterEntity>,
        voices: List<VoiceProfileEntity>
    ): List<LineAudioKey> {
        val voiceMap = voices.associateBy { it.id }
        val charMap = characters.associateBy { it.characterId }
        val fallbackVoice = voices.firstOrNull { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
            ?: return emptyList()
        val tierTag = modelManager.activeTtsTierTag()
        val langOverride = _state.value.languageOverride
        return scriptLines.map { line ->
            val charEntity = charMap[line.characterId]
            val assigned = charEntity?.assignedVoiceId?.let { voiceMap[it] }
                ?.takeIf { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
                ?: fallbackVoice
            val lang = langOverride.takeIf { it != "auto" } ?: line.detectedLang
            LineAudioKey(
                bookId = bookId,
                chapterIndex = chapterIndex,
                tierTag = tierTag,
                voiceId = assigned.id,
                lineOrder = line.lineOrder,
                text = line.text,
                lang = lang
            )
        }
    }

    fun startChapterPlayback(
        bookId: String,
        bookTitle: String,
        chapterIndex: Int,
        chapterTitle: String,
        scriptLines: List<ScriptLine>,
        startFromOrder: Int,
        characters: List<BookCharacterEntity>,
        voices: List<VoiceProfileEntity>,
        onChapterFinished: () -> Unit = {}
    ) {
        cancelPrecacheInternal(stopFgs = false)
        stopPlaybackInternal(stopFgs = false)

        val voiceMap = voices.associateBy { it.id }
        val charMap = characters.associateBy { it.characterId }
        val fallbackVoice = voices.firstOrNull { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
        if (fallbackVoice == null) {
            stopPlaybackFgs()
            _state.value = _state.value.copy(
                isPlaying = false,
                statusHint = "请先在「声线」页采集或导入一条声线，即可开听多人有声剧"
            )
            return
        }

        val startIdx = scriptLines.indexOfFirst { it.lineOrder >= startFromOrder }.coerceAtLeast(0)
        val tierTag = modelManager.activeTtsTierTag()
        val engineReady = modelManager.isTtsCoreReady()

        // 检查起始句是否已有离线缓存：若无模型且起始句也未缓存，直接给出下载引导
        val firstLine = scriptLines.getOrNull(startIdx)
        val firstCached = if (firstLine != null) {
            val assigned = charMap[firstLine.characterId]?.assignedVoiceId?.let { voiceMap[it] }
                ?.takeIf { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
                ?: fallbackVoice
            val lang = _state.value.languageOverride.takeIf { it != "auto" } ?: firstLine.detectedLang
            audioCache.isCached(LineAudioKey(bookId, chapterIndex, tierTag, assigned.id, firstLine.lineOrder, firstLine.text, lang))
        } else false

        if (!engineReady && !firstCached) {
            stopPlaybackFgs()
            _state.value = _state.value.copy(
                isPlaying = false,
                statusHint = "请先在「模型」页下载极速克隆或 Qwen3-TTS 离线语音引擎"
            )
            return
        }

        // 升格 :tts 为 mediaPlayback 前台服务，保障锁屏听书与大核满血调度
        startPlaybackFgs(bookTitle)

        playbackJob = scope.launch {
            _state.value = _state.value.copy(
                isPlaying = true,
                isSynthesizing = !firstCached,
                bookId = bookId,
                bookTitle = bookTitle,
                chapterIndex = chapterIndex,
                chapterTitle = chapterTitle,
                statusHint = if (firstCached) "正在从本地缓存秒播…" else "正在启动本地语音引擎…"
            )

            var activeDaemon: ITtsDaemon? = null
            var engineLoaded = false

            suspend fun ensureEngineReadyForSynthesis(): ITtsDaemon? {
                if (engineLoaded && activeDaemon != null) return activeDaemon
                if (!modelManager.isTtsCoreReady()) {
                    _state.value = _state.value.copy(statusHint = "后续句子未缓存，请前往「模型」页下载语音引擎")
                    return null
                }
                val d = ensureDaemonBound()
                if (d == null) {
                    _state.value = _state.value.copy(statusHint = "无法连接本地语音引擎")
                    return null
                }
                val (ok, errHint) = loadActiveEngineOnDaemon(d)
                if (!ok) {
                    _state.value = _state.value.copy(statusHint = errHint)
                    return null
                }
                activeDaemon = d
                engineLoaded = true
                return d
            }

            // 约 40~60 秒有界异步预加载队列：生产者持续超前算下一句，消费者零卡顿连续出声
            val packetQueue = Channel<PlaybackPacket>(capacity = 96)

            val consumerJob = launch(Dispatchers.IO) {
                ensureAudioTrackStarted()
                val pendingPrebuf = ArrayList<FloatArray>(16)
                var prebufSamples = 0
                var prebufTarget = 0
                var isPrebuffering = false
                var activeLineMeta: PlaybackPacket.LineStarted? = null

                fun applyLineMeta(meta: PlaybackPacket.LineStarted) {
                    val cacheBadge = if (meta.fromCache) " · 离线缓存" else ""
                    _state.value = _state.value.copy(
                        currentLineOrder = meta.lineOrder,
                        currentLineText = meta.text,
                        currentCharacterId = meta.characterId,
                        currentCharacterName = meta.characterName,
                        currentVoiceName = meta.voiceName,
                        currentCharacterColor = meta.colorHex,
                        currentLineFromCache = meta.fromCache,
                        statusHint = "正在朗读 · ${meta.characterName}（${meta.voiceName}$cacheBadge）"
                    )
                    launch { onProgressUpdated(bookId, chapterIndex, meta.lineOrder) }
                }

                fun flushPrebuffer() {
                    if (pendingPrebuf.isEmpty()) {
                        isPrebuffering = false
                        return
                    }
                    activeLineMeta?.let { applyLineMeta(it) }
                    val track = audioTrack ?: return
                    for (buf in pendingPrebuf) {
                        if (!isActive) return
                        track.write(buf, 0, buf.size, AudioTrack.WRITE_BLOCKING)
                    }
                    pendingPrebuf.clear()
                    prebufSamples = 0
                    isPrebuffering = false
                }

                var isFirstLine = true
                for (pkt in packetQueue) {
                    if (!isActive) break
                    when (pkt) {
                        is PlaybackPacket.LineStarted -> {
                            val needPrebuf = isFirstLine && !pkt.fromCache && pkt.prebufferSamples > 0
                            isFirstLine = false
                            if (needPrebuf) {
                                activeLineMeta = pkt
                                isPrebuffering = true
                                prebufTarget = pkt.prebufferSamples
                                _state.value = _state.value.copy(
                                    currentLineOrder = pkt.lineOrder,
                                    currentLineText = pkt.text,
                                    currentCharacterId = pkt.characterId,
                                    currentCharacterName = pkt.characterName,
                                    currentVoiceName = pkt.voiceName,
                                    currentCharacterColor = pkt.colorHex,
                                    currentLineFromCache = false,
                                    statusHint = "正在缓冲首句 · ${pkt.characterName}（${pkt.voiceName}）…"
                                )
                            } else if (isPrebuffering) {
                                flushPrebuffer()
                                activeLineMeta = pkt
                                applyLineMeta(pkt)
                            } else {
                                activeLineMeta = pkt
                                applyLineMeta(pkt)
                            }
                        }

                        is PlaybackPacket.AudioChunk -> {
                            if (isPrebuffering) {
                                pendingPrebuf.add(pkt.pcm24k)
                                prebufSamples += pkt.pcm24k.size
                                if (prebufSamples >= prebufTarget) {
                                    flushPrebuffer()
                                }
                            } else {
                                val track = audioTrack ?: break
                                track.write(pkt.pcm24k, 0, pkt.pcm24k.size, AudioTrack.WRITE_BLOCKING)
                            }
                        }

                        PlaybackPacket.LineEnded -> {
                            if (isPrebuffering && pendingPrebuf.isNotEmpty()) {
                                flushPrebuffer()
                            }
                        }

                        PlaybackPacket.ChapterDone -> {
                            flushPrebuffer()
                            break
                        }
                    }
                }
            }

            // 生产者协程：优先读本地 WAV 缓存，未命中则全速合成并自动原子落盘
            var finishedNormally = true
            val prebufTargetSamples = if (tierTag == "fast") PREBUFFER_FAST_SAMPLES else PREBUFFER_QWEN_SAMPLES
            try {
                for (i in startIdx until scriptLines.size) {
                    if (!isActive) break
                    val line = scriptLines[i]
                    val charEntity = charMap[line.characterId]
                    val assigned = charEntity?.assignedVoiceId?.let { voiceMap[it] }
                        ?.takeIf { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
                        ?: fallbackVoice
                    val lang = _state.value.languageOverride.takeIf { it != "auto" } ?: line.detectedLang
                    val cacheKey = LineAudioKey(
                        bookId = bookId,
                        chapterIndex = chapterIndex,
                        tierTag = tierTag,
                        voiceId = assigned.id,
                        lineOrder = line.lineOrder,
                        text = line.text,
                        lang = lang
                    )

                    val cachedPcm = audioCache.readLinePcm(cacheKey)
                    if (cachedPcm != null && cachedPcm.isNotEmpty()) {
                        Log.i(TAG, "[AudioCache] HIT ch=$chapterIndex line=${line.lineOrder} tier=$tierTag samples=${cachedPcm.size}")
                        packetQueue.send(
                            PlaybackPacket.LineStarted(
                                lineOrder = line.lineOrder,
                                text = line.text,
                                characterId = line.characterId,
                                characterName = line.characterName,
                                voiceName = assigned.customName,
                                colorHex = charEntity?.colorHex ?: 0xFF0A6655,
                                fromCache = true,
                                prebufferSamples = 0
                            )
                        )
                        var off = 0
                        while (off < cachedPcm.size && isActive) {
                            val end = minOf(off + CACHE_PLAY_CHUNK_SAMPLES, cachedPcm.size)
                            packetQueue.send(PlaybackPacket.AudioChunk(cachedPcm.copyOfRange(off, end)))
                            off = end
                        }
                        packetQueue.send(PlaybackPacket.LineEnded)
                        continue
                    }

                    // 缓存未命中 -> 按需加载 :tts 引擎并合成
                    val d = ensureEngineReadyForSynthesis()
                    if (d == null) {
                        finishedNormally = false
                        break
                    }
                    _state.value = _state.value.copy(isSynthesizing = true)

                    val (spkPath, codesPath) = ensureVoiceEmbeddingReady(
                        d = d,
                        assigned = assigned,
                        tierTag = tierTag,
                        showHint = (i == startIdx)
                    )

                    packetQueue.send(
                        PlaybackPacket.LineStarted(
                            lineOrder = line.lineOrder,
                            text = line.text,
                            characterId = line.characterId,
                            characterName = line.characterName,
                            voiceName = assigned.customName,
                            colorHex = charEntity?.colorHex ?: 0xFF0A6655,
                            fromCache = false,
                            prebufferSamples = prebufTargetSamples
                        )
                    )

                    val maxTokens = SentenceSplitter.estimateMaxTokens(line.text)
                    val repPenalty = if (assigned.refText.isNotBlank() && codesPath.isNotBlank()) 1.5f else 1.25f

                    val lineAccum = ArrayList<FloatArray>(16)
                    val lineDone = CompletableDeferred<Pair<Int, String>>()
                    try {
                        d.synthesizeStream(
                            line.text,
                            lang,
                            spkPath,
                            codesPath,
                            assigned.refText,
                            assigned.cleanWavPath,
                            maxTokens,
                            repPenalty,
                            object : ITtsStreamCallback.Stub() {
                                override fun onPcmChunk(pcm24k: FloatArray): Boolean {
                                    if (!isActive) return false
                                    val copy = pcm24k.copyOf()
                                    lineAccum.add(copy)
                                    val res = packetQueue.trySend(PlaybackPacket.AudioChunk(copy))
                                    if (res.isSuccess) return isActive
                                    val sent = runCatching {
                                        kotlinx.coroutines.runBlocking {
                                            packetQueue.send(PlaybackPacket.AudioChunk(copy))
                                        }
                                        true
                                    }.getOrDefault(false)
                                    return sent && isActive
                                }

                                override fun onComplete(statusCode: Int, errorMessage: String?) {
                                    lineDone.complete(statusCode to errorMessage.orEmpty())
                                }
                            }
                        )
                    } catch (_: DeadObjectException) {
                        daemon = null
                        activeDaemon = null
                        engineLoaded = false
                        lineDone.complete(-4 to "本地语音引擎意外中断，请重试")
                    } catch (t: Throwable) {
                        lineDone.complete(-3 to (t.message ?: "合成异常"))
                    }
                    val (status, errMsg) = lineDone.await()
                    if (!isActive || status == -5) {
                        finishedNormally = false
                        break
                    }
                    if (status == 0 && lineAccum.isNotEmpty()) {
                        audioCache.writeLinePcm(cacheKey, concatFloatArrays(lineAccum))
                    } else if (status != 0) {
                        if (errMsg.isNotBlank()) {
                            _state.value = _state.value.copy(statusHint = "朗读中断：$errMsg")
                        }
                        if (status == -4) {
                            finishedNormally = false
                            break
                        }
                    }
                    packetQueue.send(PlaybackPacket.LineEnded)
                }

                if (isActive && finishedNormally) {
                    packetQueue.send(PlaybackPacket.ChapterDone)
                }
            } finally {
                packetQueue.close()
            }

            consumerJob.join()

            if (isActive) {
                stopPlaybackFgs()
                if (finishedNormally) {
                    _state.value = _state.value.copy(
                        isPlaying = false,
                        isSynthesizing = false,
                        statusHint = "本章朗读完毕"
                    )
                    onChapterFinished()
                } else {
                    _state.value = _state.value.copy(isPlaying = false, isSynthesizing = false)
                }
            }
        }
    }

    /**
     * 后台一键「缓存本章」：逐句预合成整章音频到本地 WAV 缓存，完成后 0 CPU / 0 耗电秒播。
     */
    fun startChapterPrecache(
        bookId: String,
        bookTitle: String,
        chapterIndex: Int,
        scriptLines: List<ScriptLine>,
        characters: List<BookCharacterEntity>,
        voices: List<VoiceProfileEntity>
    ) {
        if (scriptLines.isEmpty()) return
        if (!modelManager.isTtsCoreReady()) {
            _state.value = _state.value.copy(statusHint = "请先在「模型」页下载离线语音引擎")
            return
        }
        val voiceMap = voices.associateBy { it.id }
        val charMap = characters.associateBy { it.characterId }
        val fallbackVoice = voices.firstOrNull { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
        if (fallbackVoice == null) {
            _state.value = _state.value.copy(statusHint = "请先在「声线」页采集或导入一条声线")
            return
        }

        stopPlaybackInternal(stopFgs = false)
        cancelPrecacheInternal(stopFgs = false)

        val tierTag = modelManager.activeTtsTierTag()
        val langOverride = _state.value.languageOverride
        val total = scriptLines.size

        startPlaybackFgs("缓存 · $bookTitle")

        precacheJob = scope.launch {
            val keys = scriptLines.map { line ->
                val assigned = charMap[line.characterId]?.assignedVoiceId?.let { voiceMap[it] }
                    ?.takeIf { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
                    ?: fallbackVoice
                val lang = langOverride.takeIf { it != "auto" } ?: line.detectedLang
                LineAudioKey(bookId, chapterIndex, tierTag, assigned.id, line.lineOrder, line.text, lang) to assigned
            }

            var done = keys.count { (k, _) -> audioCache.isCached(k) }
            if (done >= total) {
                stopPlaybackFgs()
                _state.value = _state.value.copy(
                    isPrecaching = false,
                    precacheBookId = bookId,
                    precacheChapterIndex = chapterIndex,
                    precacheDone = total,
                    precacheTotal = total,
                    statusHint = "本章已全部离线缓存（$total/$total 句），随时零耗电秒播"
                )
                return@launch
            }

            _state.value = _state.value.copy(
                isPrecaching = true,
                precacheBookId = bookId,
                precacheChapterIndex = chapterIndex,
                precacheDone = done,
                precacheTotal = total,
                statusHint = "正在缓存本章（$done/$total）…"
            )

            val d = ensureDaemonBound()
            if (d == null) {
                stopPlaybackFgs()
                _state.value = _state.value.copy(isPrecaching = false, statusHint = "无法连接本地语音引擎")
                return@launch
            }
            val (ok, errHint) = loadActiveEngineOnDaemon(d)
            if (!ok) {
                stopPlaybackFgs()
                _state.value = _state.value.copy(isPrecaching = false, statusHint = errHint)
                return@launch
            }

            var aborted = false
            for (idx in scriptLines.indices) {
                if (!isActive) {
                    aborted = true
                    break
                }
                val line = scriptLines[idx]
                val (key, assigned) = keys[idx]
                if (audioCache.isCached(key)) continue

                val (spkPath, codesPath) = ensureVoiceEmbeddingReady(
                    d = d,
                    assigned = assigned,
                    tierTag = tierTag,
                    showHint = false
                )
                val maxTokens = SentenceSplitter.estimateMaxTokens(line.text)
                val repPenalty = if (assigned.refText.isNotBlank() && codesPath.isNotBlank()) 1.5f else 1.25f
                val chunks = ArrayList<FloatArray>(16)
                val lineDone = CompletableDeferred<Pair<Int, String>>()

                try {
                    d.synthesizeStream(
                        line.text,
                        key.lang,
                        spkPath,
                        codesPath,
                        assigned.refText,
                        assigned.cleanWavPath,
                        maxTokens,
                        repPenalty,
                        object : ITtsStreamCallback.Stub() {
                            override fun onPcmChunk(pcm24k: FloatArray): Boolean {
                                if (!isActive) return false
                                chunks.add(pcm24k.copyOf())
                                return isActive
                            }

                            override fun onComplete(statusCode: Int, errorMessage: String?) {
                                lineDone.complete(statusCode to errorMessage.orEmpty())
                            }
                        }
                    )
                } catch (_: DeadObjectException) {
                    daemon = null
                    lineDone.complete(-4 to "本地语音引擎意外中断")
                } catch (t: Throwable) {
                    lineDone.complete(-3 to (t.message ?: "缓存合成异常"))
                }

                val (status, errMsg) = lineDone.await()
                if (!isActive || status == -5) {
                    aborted = true
                    break
                }
                if (status == 0 && chunks.isNotEmpty()) {
                    audioCache.writeLinePcm(key, concatFloatArrays(chunks))
                    done++
                    _state.value = _state.value.copy(
                        precacheDone = done,
                        statusHint = "正在缓存本章（$done/$total）…"
                    )
                } else if (status == -4) {
                    aborted = true
                    _state.value = _state.value.copy(statusHint = "缓存中断：$errMsg")
                    break
                }
            }

            if (isActive) {
                stopPlaybackFgs()
                _state.value = _state.value.copy(
                    isPrecaching = false,
                    precacheDone = done,
                    statusHint = if (aborted) "已暂停缓存（已保存 $done/$total 句）" else "本章缓存完成（$done/$total 句），现可零耗电秒播"
                )
            }
        }
    }

    fun cancelPrecache() {
        cancelPrecacheInternal(stopFgs = true)
    }

    private fun cancelPrecacheInternal(stopFgs: Boolean) {
        val wasPrecaching = precacheJob?.isActive == true
        precacheJob?.cancel()
        precacheJob = null
        if (wasPrecaching) {
            runCatching { daemon?.cancelCurrent() }
            if (stopFgs) stopPlaybackFgs()
            _state.value = _state.value.copy(
                isPrecaching = false,
                statusHint = "已停止章节缓存（已完成句子已保留）"
            )
        }
    }

    private suspend fun ensureVoiceEmbeddingReady(
        d: ITtsDaemon,
        assigned: VoiceProfileEntity,
        tierTag: String,
        showHint: Boolean
    ): Pair<String, String> {
        val tierSpkFile = if (tierTag == "fast") {
            File(assigned.dirPath, "openvoice_se.bin")
        } else {
            File(assigned.dirPath, "speaker_emb_$tierTag.bin")
        }
        val tierCodesFile = if (tierTag == "fast") {
            File(assigned.dirPath, "openvoice_codes_unused.bin")
        } else {
            File(assigned.dirPath, "ref_codes_$tierTag.bin")
        }

        var spkPath = if (tierSpkFile.isFile) tierSpkFile.absolutePath else ""
        var codesPath = if (tierTag != "fast" && tierCodesFile.isFile) tierCodesFile.absolutePath else ""

        if (spkPath.isBlank() && File(assigned.cleanWavPath).isFile) {
            if (showHint) {
                _state.value = _state.value.copy(
                    statusHint = "首次提取「${assigned.customName}」声纹特征（仅首次）…"
                )
            }
            val extractedOk = runCatching {
                d.extractVoiceLatents(
                    assigned.cleanWavPath,
                    tierSpkFile.absolutePath,
                    if (tierTag == "fast") "" else tierCodesFile.absolutePath
                )
            }.getOrDefault(false)
            if (extractedOk && tierSpkFile.isFile) {
                spkPath = tierSpkFile.absolutePath
                codesPath = if (tierTag != "fast" && tierCodesFile.isFile) tierCodesFile.absolutePath else ""
                if (tierTag != "fast") {
                    onLatentsExtracted(assigned.id, spkPath, codesPath)
                }
            }
        }
        return spkPath to codesPath
    }

    private fun concatFloatArrays(chunks: List<FloatArray>): FloatArray {
        var total = 0
        for (c in chunks) total += c.size
        val out = FloatArray(total)
        var pos = 0
        for (c in chunks) {
            c.copyInto(out, pos)
            pos += c.size
        }
        return out
    }

    fun stopPlaybackOnly() {
        stopPlaybackInternal(stopFgs = true)
    }

    private fun stopPlaybackInternal(stopFgs: Boolean) {
        playbackJob?.cancel()
        playbackJob = null
        runCatching { daemon?.cancelCurrent() }
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
        if (stopFgs) {
            stopPlaybackFgs()
        }
        _state.value = _state.value.copy(isPlaying = false, isSynthesizing = false)
    }

    /** 主动销毁 :tts 独立子进程，立即向操作系统归还全部推理内存 */
    fun releaseTtsMemoryNow() {
        prewarmJob?.cancel()
        prewarmJob = null
        cancelPrecacheInternal(stopFgs = false)
        stopPlaybackOnly()
        runCatching { daemon?.releaseAndKill() }
        runCatching { context.unbindService(connection) }
        daemon = null
        fgsActive = false
        _state.value = _state.value.copy(
            ttsProcessAlive = false,
            statusHint = "已释放本地推理引擎内存"
        )
    }

    private fun startPlaybackFgs(bookTitle: String) {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TtsDaemonService::class.java).apply {
                    action = TtsDaemonService.ACTION_START_PLAYBACK_FGS
                    putExtra(TtsDaemonService.EXTRA_BOOK_TITLE, bookTitle)
                }
            )
            fgsActive = true
        }
    }

    private fun stopPlaybackFgs() {
        if (!fgsActive) return
        fgsActive = false
        runCatching {
            context.startService(
                Intent(context, TtsDaemonService::class.java).setAction(TtsDaemonService.ACTION_STOP_PLAYBACK_FGS)
            )
        }
    }

    private fun ensureAudioTrackStarted() {
        if (audioTrack != null) return
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf * 4, SAMPLE_RATE * 4 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
    }
}
