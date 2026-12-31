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
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.voiceread.app.R
import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.data.labelRes
import com.voiceread.app.data.miliVoice
import com.voiceread.app.data.miliVoices
import com.voiceread.tts.MiliVoice
import com.voiceread.book.SplitChunk
import kotlinx.coroutines.delay
import com.voiceread.book.SentenceSplitter
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.ScriptLine
import com.voiceread.tts.AudioDspPostProcessor
import com.voiceread.tts.DspPreset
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

// Playback outlives the activity. Resolve labels when displayed, including after a locale change.
class PlaybackHint(@StringRes val id: Int, vararg val args: Any?)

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
    val currentVoiceId: String = "",
    val currentCharacterColor: Long = 0xFF0A6655,
    val currentLineFromCache: Boolean = false,
    val languageOverride: String = "auto",
    val playbackSpeed: Float = 1.0f,
    val dspPresetId: String = DspPreset.WARM_GUARD.id,
    /** -1 = 按剧本角色分配, 0 = 全书锁定清润女声(sid=0), 1 = 全书锁定温婉女声(sid=1) */
    val customVoiceMode: Int = -1,
    val miliVoiceMode: Int = -1,
    val activeSampleRate: Int = 24000,
    val statusHint: PlaybackHint? = null,
    val ttsProcessAlive: Boolean = false,
    val isPrecaching: Boolean = false,
    val precacheBookId: String? = null,
    val precacheChapterIndex: Int = -1,
    val precacheDone: Int = 0,
    val precacheTotal: Int = 0
) {
    fun voiceMode(engine: String) =
        if (engine == ModelDownloadManager.PACK_TTS_MILI) miliVoiceMode else customVoiceMode

    fun voiceLabel(context: Context): String = when (currentVoiceId) {
        TtsPlaybackController.BUILTIN_CUSTOM_VOICE_SID0_ID -> context.getString(R.string.builtin_clear)
        TtsPlaybackController.BUILTIN_CUSTOM_VOICE_SID1_ID -> context.getString(R.string.builtin_gentle)
        else -> MiliVoice.fromId(currentVoiceId)?.let { context.getString(it.labelRes) } ?: currentVoiceName
    }

    fun characterLabel(context: Context): String = when (currentCharacterId) {
        FastCastScanner.ID_NARRATOR -> context.getString(R.string.narrator)
        FastCastScanner.ID_OTHER_MALE -> context.getString(R.string.other_male)
        FastCastScanner.ID_OTHER_FEMALE -> context.getString(R.string.other_female)
        else -> currentCharacterName
    }

    fun statusLabel(context: Context): String {
        val hint = statusHint ?: return ""
        return when (hint.id) {
            R.string.reading_voice -> context.getString(
                hint.id, characterLabel(context), voiceLabel(context),
                if (currentLineFromCache) context.getString(R.string.cached_suffix) else ""
            )
            R.string.buffering_voice -> context.getString(hint.id, characterLabel(context), voiceLabel(context))
            else -> context.getString(hint.id, *hint.args)
        }
    }
}

private sealed interface PlaybackPacket {
    data class LineStarted(
        val lineOrder: Int,
        val text: String,
        val characterId: String,
        val characterName: String,
        val voiceId: String,
        val voiceName: String,
        val colorHex: Long,
        val fromCache: Boolean,
        val prebufferSamples: Int
    ) : PlaybackPacket

    data class AudioChunk(val pcm: FloatArray, val sampleRate: Int) : PlaybackPacket
    data object LineEnded : PlaybackPacket
    data object ChapterDone : PlaybackPacket
}

/**
 * 多人有声剧高性能四档引擎 + 原生采样率无损直通 + 广播级 DSP 润色 + 本地章节缓存播放总控：
 *  - 专属定制离线引擎 (CUSTOM_VITS / MeloTTS FP32)：免参考音频直播，原生 44.1kHz 零重采样直通 AudioTrack，
 *    短句切分（<=34字）+ 标点分级停顿 + 声学时长空间无损变速（0.8x~1.5x）+ 实时纯 Kotlin 因果 DSP 链；
 *  - 极速克隆引擎（Matcha + Vocos + OpenVoice V2）与 Qwen3-TTS 0.6B/1.7B 完整保留兼容；
 *  - 缓存键隔离「引擎档位 + 权重版本 + 语速档位 + 声线 + 文本」，实时切换 DSP 听感档位秒生效且不浪费缓存。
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
        private const val PREFS_NAME = "voiceread_playback_prefs"
        private const val KEY_SPEED = "playback_speed"
        private const val KEY_DSP_PRESET = "dsp_preset_id"
        private const val KEY_MILI_VOICE_MODE = "mili_voice_mode"
        private const val KEY_CUSTOM_VOICE_MODE = "custom_voice_mode"
        private const val DEFAULT_SAMPLE_RATE = 24000
        private const val CUSTOM_VITS_ENGINE_TYPE = "melo_vits"
        const val BUILTIN_CUSTOM_VOICE_ID = "builtin_custom_vits"
        const val BUILTIN_CUSTOM_VOICE_SID0_ID = "builtin_custom_vits_sid0"
        const val BUILTIN_CUSTOM_VOICE_SID1_ID = "builtin_custom_vits_sid1"
        private const val PREBUFFER_FAST_SEC = 0.6f
        private const val PREBUFFER_QWEN_SEC = 3.5f

        private fun builtInVoice(context: Context, sid: Int) = VoiceProfileEntity(
            id = if (sid == 1) BUILTIN_CUSTOM_VOICE_SID1_ID else BUILTIN_CUSTOM_VOICE_SID0_ID,
            customName = context.getString(if (sid == 1) R.string.builtin_gentle else R.string.builtin_clear),
            gender = "FEMALE",
            f0MedianHz = 0f,
            isBuiltIn = true,
            isNarratorPreferred = sid == 0,
            sourceType = "BUILTIN",
            dirPath = "",
            cleanWavPath = "",
            rawWavPath = "",
            createdAt = 0L
        )

        fun builtInBertVoices(context: Context): List<VoiceProfileEntity> =
            listOf(builtInVoice(context, 0), builtInVoice(context, 1))

        fun speakerIdForVoiceId(voiceId: String?): Int = when (voiceId) {
            BUILTIN_CUSTOM_VOICE_SID1_ID -> 1
            else -> MiliVoice.fromId(voiceId)?.sid ?: 0
        }

        val SUPPORTED_SPEEDS = listOf(0.8f, 1.0f, 1.25f, 1.5f)
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val initialSpeed = prefs.getFloat(KEY_SPEED, 1.0f).coerceIn(0.65f, 1.80f)
    private val initialDsp = DspPreset.fromId(prefs.getString(KEY_DSP_PRESET, DspPreset.WARM_GUARD.id))
    private val initialCustomVoiceMode = prefs.getInt(KEY_CUSTOM_VOICE_MODE, -1).coerceIn(-1, 1)

    private val _state = MutableStateFlow(
        PlaybackUiState(
            playbackSpeed = initialSpeed,
            dspPresetId = initialDsp.id,
            miliVoiceMode = prefs.getInt(KEY_MILI_VOICE_MODE, -1).coerceIn(-1, MiliVoice.entries.lastIndex),
            customVoiceMode = initialCustomVoiceMode
        )
    )
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private data class PlaybackSession(
        val bookId: String,
        val bookTitle: String,
        val chapterIndex: Int,
        val chapterTitle: String,
        val scriptLines: List<ScriptLine>,
        val characters: List<BookCharacterEntity>,
        val voices: List<VoiceProfileEntity>,
        val onChapterFinished: () -> Unit
    )

    @Volatile private var daemon: ITtsDaemon? = null
    @Volatile private var fgsActive: Boolean = false
    @Volatile private var lastSession: PlaybackSession? = null
    private var bindDeferred: CompletableDeferred<ITtsDaemon?>? = null
    private var playbackJob: Job? = null
    private var precacheJob: Job? = null
    private var prewarmJob: Job? = null
    private var audioTrack: AudioTrack? = null
    private var audioTrackSampleRate: Int = 0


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

    private suspend fun loadActiveEngineOnDaemon(d: ITtsDaemon): Triple<Boolean, PlaybackHint?, Int> {
        val engineId = modelManager.resolveEffectiveTtsEngineId()
        var loadErrorDetail = ""
        val loaded = try {
            when (engineId) {
                ModelDownloadManager.PACK_TTS_MILI -> d.ensureMiliLoaded()
                ModelDownloadManager.PACK_TTS_CUSTOM_VITS ->
                    d.ensureCustomVitsLoaded(
                        modelManager.customVitsModelDir().absolutePath,
                        CUSTOM_VITS_ENGINE_TYPE
                    )
                else ->
                    d.ensureModelLoaded(
                        modelManager.activeTalkerGgufFile().absolutePath,
                        modelManager.activeCodecGgufFile().absolutePath
                    )
            }
        } catch (_: DeadObjectException) {
            daemon = null
            loadErrorDetail = context.getString(R.string.engine_stopped_retry)
            false
        } catch (t: Throwable) {
            loadErrorDetail = t.message?.take(80).orEmpty()
            false
        }
        if (loaded) {
            val sr = runCatching { d.activeSampleRate }.getOrDefault(DEFAULT_SAMPLE_RATE)
                .takeIf { it in 8000..96000 } ?: DEFAULT_SAMPLE_RATE
            _state.value = _state.value.copy(activeSampleRate = sr)
            return Triple(true, null, sr)
        }

        if (engineId == ModelDownloadManager.PACK_TTS_MILI) {
            return Triple(false, PlaybackHint(R.string.mili_load_failed), DEFAULT_SAMPLE_RATE)
        }
        val nativeErr = if (loadErrorDetail.isBlank()) {
            runCatching { d.lastError }.getOrDefault("")
        } else ""
        val reason = loadErrorDetail.ifBlank { nativeErr.take(80) }
        val hint = when {
            engineId == ModelDownloadManager.PACK_TTS_CUSTOM_VITS && !modelManager.isCustomVitsReady() ->
                PlaybackHint(R.string.custom_engine_missing)
            engineId == ModelDownloadManager.PACK_TTS_17B_HQ &&
                (!modelManager.activeTalkerGgufFile().isFile || !modelManager.activeCodecGgufFile().isFile) ->
                PlaybackHint(R.string.engine_missing)
            reason.isNotBlank() -> PlaybackHint(R.string.engine_load_failed, reason)
            else -> PlaybackHint(R.string.engine_try_again)
        }
        return Triple(false, hint, DEFAULT_SAMPLE_RATE)
    }

    /**
     * 进入阅读器时在后台静默预热本地引擎（闲置 60 秒后仍会自动销毁归零内存）。
     */
    fun prewarmEngine() {
        if (!modelManager.isTtsCoreReady()) return
        if (modelManager.resolveEffectiveTtsEngineId() == ModelDownloadManager.PACK_TTS_MILI) return
        if (prewarmJob?.isActive == true || _state.value.isPlaying || _state.value.isPrecaching) return
        prewarmJob = scope.launch {
            val d = ensureDaemonBound() ?: return@launch
            runCatching { loadActiveEngineOnDaemon(d) }
        }
    }

    fun setLanguageOverride(lang: String) {
        _state.value = _state.value.copy(languageOverride = lang)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.65f, 1.80f)
        val changed = kotlin.math.abs(_state.value.playbackSpeed - clamped) > 0.005f
        prefs.edit().putFloat(KEY_SPEED, clamped).apply()
        _state.value = _state.value.copy(playbackSpeed = clamped)
        if (changed && _state.value.isPlaying) {
            hotRestartCurrentLine()
        }
    }

    fun setDspPreset(presetId: String) {
        val preset = DspPreset.fromId(presetId)
        val changed = _state.value.dspPresetId != preset.id
        prefs.edit().putString(KEY_DSP_PRESET, preset.id).apply()
        _state.value = _state.value.copy(dspPresetId = preset.id)
        if (changed && _state.value.isPlaying) {
            hotRestartCurrentLine()
        }
    }

    /** Keep the two engines' whole-book overrides independent. */
    fun setCustomVoiceMode(mode: Int) {
        val engine = modelManager.resolveEffectiveTtsEngineId()
        val mili = engine == ModelDownloadManager.PACK_TTS_MILI
        val selected = mode.coerceIn(-1, if (mili) MiliVoice.entries.lastIndex else 1)
        val old = _state.value
        if (old.voiceMode(engine) == selected) return
        prefs.edit().putInt(if (mili) KEY_MILI_VOICE_MODE else KEY_CUSTOM_VOICE_MODE, selected).apply()
        _state.value = if (mili) old.copy(miliVoiceMode = selected) else old.copy(customVoiceMode = selected)
        if (old.isPlaying) hotRestartCurrentLine()
    }

    fun resumeLastPlayback(): Boolean {
        val session = lastSession ?: return false
        val startOrder = _state.value.currentLineOrder.coerceAtLeast(0)
        startChapterPlayback(
            bookId = session.bookId,
            bookTitle = session.bookTitle,
            chapterIndex = session.chapterIndex,
            chapterTitle = session.chapterTitle,
            scriptLines = session.scriptLines,
            startFromOrder = startOrder,
            characters = session.characters,
            voices = session.voices,
            onChapterFinished = session.onChapterFinished
        )
        return true
    }

    fun togglePlayPause() {
        if (_state.value.isPlaying) {
            stopPlaybackOnly()
        } else {
            resumeLastPlayback()
        }
    }

    /**
     * 播放中切换语速或 DSP 听感风格时，自动清空旧队列并从当前句无缝热重播，无需用户手动暂停重启。
     */
    private fun hotRestartCurrentLine() {
        val session = lastSession ?: return
        val resumeOrder = _state.value.currentLineOrder.coerceAtLeast(0)
        startChapterPlayback(
            bookId = session.bookId,
            bookTitle = session.bookTitle,
            chapterIndex = session.chapterIndex,
            chapterTitle = session.chapterTitle,
            scriptLines = session.scriptLines,
            startFromOrder = resumeOrder,
            characters = session.characters,
            voices = session.voices,
            onChapterFinished = session.onChapterFinished
        )
    }

    private fun currentDspPreset(): DspPreset = DspPreset.fromId(_state.value.dspPresetId)

    // One immutable voice selection per request. Playback, precache and the cache
    // counter must agree even while the user switches voices.
    private inner class LineVoices(engine: String, profiles: List<VoiceProfileEntity>) {
        private val mili = engine == ModelDownloadManager.PACK_TTS_MILI
        val fixed = mili || engine == ModelDownloadManager.PACK_TTS_CUSTOM_VITS
        private val voices = when {
            mili -> miliVoices(context)
            fixed -> builtInBertVoices(context)
            else -> profiles.filter { it.cleanWavPath.isNotBlank() && File(it.cleanWavPath).isFile }
        }
        private val byId = voices.associateBy { it.id }
        private val forced = if (fixed) voices.getOrNull(_state.value.voiceMode(engine)) else null
        val fallback = voices.firstOrNull()

        fun resolve(character: BookCharacterEntity?): VoiceProfileEntity? {
            forced?.let { return it }
            val id = if (mili) character?.miliVoice(keepManual = true)?.id else character?.assignedVoiceId
            return byId[id] ?: fallback
        }
    }

    private fun buildLineKey(
        bookId: String,
        chapterIndex: Int,
        tierTag: String,
        modelVersion: String,
        speedBucket: String,
        voiceId: String,
        line: ScriptLine,
        langOverride: String
    ): LineAudioKey {
        // A Qwen language override must not fragment the Mandarin voice cache.
        val lang = if (tierTag == "mili") "chinese" else langOverride.takeIf { it != "auto" } ?: line.detectedLang
        return LineAudioKey(
            bookId = bookId,
            chapterIndex = chapterIndex,
            tierTag = tierTag,
            voiceId = voiceId,
            lineOrder = line.lineOrder,
            text = line.text,
            lang = lang,
            modelVersion = modelVersion,
            speedBucket = speedBucket,
            speakerId = speakerIdForVoiceId(voiceId)
        )
    }

    /** 计算指定章节在当前引擎档位、模型版本、语速与配音方案下已缓存的句数 */
    fun buildChapterCacheKeys(
        bookId: String,
        chapterIndex: Int,
        scriptLines: List<ScriptLine>,
        characters: List<BookCharacterEntity>,
        voices: List<VoiceProfileEntity>
    ): List<LineAudioKey> {
        val engineId = modelManager.resolveEffectiveTtsEngineId()
        val selection = LineVoices(engineId, voices)
        val charMap = characters.associateBy { it.characterId }
        val fallbackVoice = selection.fallback ?: return emptyList()
        val tierTag = modelManager.activeTtsTierTag()
        val modelVersion = modelManager.activeModelVersionTag()
        val speedBucket = ChapterAudioCacheManager.formatSpeedBucket(
            if (selection.fixed) _state.value.playbackSpeed else 1.0f
        )
        val langOverride = _state.value.languageOverride
        return scriptLines.map { line ->
            val assigned = selection.resolve(charMap[line.characterId])
                ?: fallbackVoice
            buildLineKey(bookId, chapterIndex, tierTag, modelVersion, speedBucket, assigned.id, line, langOverride)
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

        val engineId = modelManager.resolveEffectiveTtsEngineId()
        val selection = LineVoices(engineId, voices)
        val charMap = characters.associateBy { it.characterId }
        val fallbackVoice = selection.fallback
        if (fallbackVoice == null) {
            stopPlaybackFgs()
            _state.value = _state.value.copy(
                isPlaying = false,
                statusHint = PlaybackHint(R.string.add_voice_to_play)
            )
            return
        }

        val startIdx = scriptLines.indexOfFirst { it.lineOrder >= startFromOrder }.coerceAtLeast(0)
        val tierTag = modelManager.activeTtsTierTag()
        val modelVersion = modelManager.activeModelVersionTag()
        val speedSnapshot = if (selection.fixed) _state.value.playbackSpeed else 1.0f
        val speedBucket = ChapterAudioCacheManager.formatSpeedBucket(speedSnapshot)
        val engineReady = modelManager.isTtsCoreReady()

        val firstLine = scriptLines.getOrNull(startIdx)
        val firstCached = if (firstLine != null) {
            val assigned = selection.resolve(charMap[firstLine.characterId])
                ?: fallbackVoice
            val key = buildLineKey(
                bookId, chapterIndex, tierTag, modelVersion, speedBucket,
                assigned.id, firstLine, _state.value.languageOverride
            )
            audioCache.isCached(key)
        } else false

        if (!engineReady && !firstCached) {
            stopPlaybackFgs()
            _state.value = _state.value.copy(
                isPlaying = false,
                statusHint = PlaybackHint(R.string.setup_engine)
            )
            return
        }

        lastSession = PlaybackSession(
            bookId = bookId,
            bookTitle = bookTitle,
            chapterIndex = chapterIndex,
            chapterTitle = chapterTitle,
            scriptLines = scriptLines,
            characters = characters,
            voices = voices,
            onChapterFinished = onChapterFinished
        )
        startPlaybackFgs(bookTitle)
        ensurePersistentPlaybackBarRunning()

        playbackJob = scope.launch {
            _state.value = _state.value.copy(
                isPlaying = true,
                isSynthesizing = !firstCached,
                bookId = bookId,
                bookTitle = bookTitle,
                chapterIndex = chapterIndex,
                chapterTitle = chapterTitle,
                statusHint = if (firstCached) PlaybackHint(R.string.playing_cache) else PlaybackHint(R.string.starting_engine)
            )

            var activeDaemon: ITtsDaemon? = null
            var engineLoaded = false
            var activeSr = if (engineId == ModelDownloadManager.PACK_TTS_CUSTOM_VITS) 44100 else DEFAULT_SAMPLE_RATE

            suspend fun ensureEngineReadyForSynthesis(): ITtsDaemon? {
                if (engineLoaded && activeDaemon != null) return activeDaemon
                if (!modelManager.isTtsCoreReady()) {
                    _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.setup_for_uncached))
                    return null
                }
                val d = ensureDaemonBound()
                if (d == null) {
                    _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.engine_connection_failed))
                    return null
                }
                val (ok, errHint, loadedSr) = loadActiveEngineOnDaemon(d)
                if (!ok) {
                    _state.value = _state.value.copy(statusHint = errHint)
                    return null
                }
                activeDaemon = d
                activeSr = loadedSr
                engineLoaded = true
                return d
            }

            val packetQueue = Channel<PlaybackPacket>(capacity = if (engineId == ModelDownloadManager.PACK_TTS_MILI) 16 else 96)

            val consumerJob = launch(Dispatchers.IO) {
                val pendingPrebuf = ArrayList<PlaybackPacket.AudioChunk>(16)
                var prebufSamples = 0
                var prebufTarget = 0
                var isPrebuffering = false
                var activeLineMeta: PlaybackPacket.LineStarted? = null

                fun applyLineMeta(meta: PlaybackPacket.LineStarted) {
                    Log.i(TAG, "Playing ch=$chapterIndex line=${meta.lineOrder} tier=$tierTag " +
                        "sid=${speakerIdForVoiceId(meta.voiceId)} cached=${meta.fromCache}")
                    _state.value = _state.value.copy(
                        currentLineOrder = meta.lineOrder,
                        currentLineText = meta.text,
                        currentCharacterId = meta.characterId,
                        currentCharacterName = meta.characterName,
                        currentVoiceId = meta.voiceId,
                        currentVoiceName = meta.voiceName,
                        currentCharacterColor = meta.colorHex,
                        currentLineFromCache = meta.fromCache,
                        statusHint = PlaybackHint(R.string.reading_voice)
                    )
                    launch { onProgressUpdated(bookId, chapterIndex, meta.lineOrder) }
                }

                var written = 0L
                var playingTrack: AudioTrack? = null
                fun writeAudioChunkBlocking(chunk: PlaybackPacket.AudioChunk) {
                    ensureAudioTrackStarted(chunk.sampleRate)
                    val track = audioTrack ?: return
                    if (playingTrack !== track) {
                        playingTrack = track
                        written = track.playbackHeadPosition.toLong() and 0xffffffffL
                    }
                    var offset = 0
                    while (isActive && offset < chunk.pcm.size) {
                        val n = track.write(chunk.pcm, offset, chunk.pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                        if (n <= 0) break
                        offset += n
                        written += n
                    }
                }

                fun flushPrebuffer() {
                    if (pendingPrebuf.isEmpty()) {
                        isPrebuffering = false
                        return
                    }
                    activeLineMeta?.let { applyLineMeta(it) }
                    for (buf in pendingPrebuf) {
                        if (!isActive) return
                        writeAudioChunkBlocking(buf)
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
                                    currentVoiceId = pkt.voiceId,
                                    currentVoiceName = pkt.voiceName,
                                    currentCharacterColor = pkt.colorHex,
                                    currentLineFromCache = false,
                                    statusHint = PlaybackHint(R.string.buffering_voice)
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
                                pendingPrebuf.add(pkt)
                                prebufSamples += pkt.pcm.size
                                if (prebufSamples >= prebufTarget) {
                                    flushPrebuffer()
                                }
                            } else {
                                writeAudioChunkBlocking(pkt)
                            }
                        }

                        PlaybackPacket.LineEnded -> {
                            if (isPrebuffering && pendingPrebuf.isNotEmpty()) {
                                flushPrebuffer()
                            }
                        }

                        PlaybackPacket.ChapterDone -> {
                            flushPrebuffer()
                            // WRITE_BLOCKING can return before the last frames are heard.
                            // Let the track drain before the next chapter releases it.
                            val track = playingTrack
                            if (track != null && track === audioTrack) {
                                withTimeoutOrNull(3000L) {
                                    while (isActive && track === audioTrack &&
                                        (track.playbackHeadPosition.toLong() and 0xffffffffL) < written) delay(20)
                                }
                                Log.i(TAG, "Chapter drained ch=$chapterIndex tier=$tierTag frames=$written " +
                                    "played=${track.playbackHeadPosition} underruns=${track.underrunCount}")
                            }
                            break
                        }
                    }
                }
            }

            var finishedNormally = true
            try {
                for (i in startIdx until scriptLines.size) {
                    if (!isActive) break
                    val line = scriptLines[i]
                    val nextLine = scriptLines.getOrNull(i + 1)
                    val isParagraphEnd = nextLine == null || nextLine.paragraphIndex != line.paragraphIndex
                    val charEntity = charMap[line.characterId]
                    val assigned = selection.resolve(charEntity)
                        ?: fallbackVoice
                    val curSpeed = if (selection.fixed) _state.value.playbackSpeed else 1.0f
                    val curSpeedBucket = ChapterAudioCacheManager.formatSpeedBucket(curSpeed)
                    val cacheKey = buildLineKey(
                        bookId = bookId,
                        chapterIndex = chapterIndex,
                        tierTag = tierTag,
                        modelVersion = modelVersion,
                        speedBucket = curSpeedBucket,
                        voiceId = assigned.id,
                        line = line,
                        langOverride = _state.value.languageOverride
                    )

                    val cached = audioCache.readLineAudio(cacheKey)
                    if (cached != null && cached.pcm.isNotEmpty()) {
                        Log.i(
                            TAG,
                            "[AudioCache] HIT ch=$chapterIndex line=${line.lineOrder} tier=$tierTag " +
                                "sr=${cached.sampleRate} samples=${cached.pcm.size}"
                        )
                        _state.value = _state.value.copy(activeSampleRate = cached.sampleRate)
                        val processed = applyPlaybackDspIfNeeded(cached.pcm, cached.sampleRate, selection.fixed)
                        packetQueue.send(
                            PlaybackPacket.LineStarted(
                                lineOrder = line.lineOrder,
                                text = line.text,
                                characterId = line.characterId,
                                characterName = line.characterName,
                                voiceId = assigned.id,
                                voiceName = assigned.customName,
                                colorHex = charEntity?.colorHex ?: 0xFF0A6655,
                                fromCache = true,
                                prebufferSamples = 0
                            )
                        )
                        sendPcmInChunks(packetQueue, processed, cached.sampleRate)
                        packetQueue.send(PlaybackPacket.LineEnded)
                        continue
                    }

                    val d = ensureEngineReadyForSynthesis()
                    if (d == null) {
                        finishedNormally = false
                        break
                    }
                    _state.value = _state.value.copy(isSynthesizing = true)

                    if (selection.fixed) {
                        packetQueue.send(
                            PlaybackPacket.LineStarted(
                                lineOrder = line.lineOrder,
                                text = line.text,
                                characterId = line.characterId,
                                characterName = line.characterName,
                                voiceId = assigned.id,
                                voiceName = assigned.customName,
                                colorHex = charEntity?.colorHex ?: 0xFF0A6655,
                                fromCache = false,
                                prebufferSamples = 0
                            )
                        )
                        val synthRes = synthesizeFixedVoiceLine(
                            d = d,
                            mili = engineId == ModelDownloadManager.PACK_TTS_MILI,
                            line = line,
                            isParagraphEnd = isParagraphEnd,
                            speed = curSpeed,
                            speakerId = speakerIdForVoiceId(assigned.id),
                            sampleRate = activeSr,
                            isJobActive = { isActive }
                        )
                        val (status, errMsg, rawLinePcm) = synthRes
                        if (!isActive || status == -5) {
                            finishedNormally = false
                            break
                        }
                        if (status == 0 && rawLinePcm.isNotEmpty()) {
                            audioCache.writeLinePcm(cacheKey, rawLinePcm, activeSr)
                            val processed = AudioDspPostProcessor.process(
                                pcm = rawLinePcm,
                                sampleRate = activeSr,
                                preset = currentDspPreset()
                            )
                            sendPcmInChunks(packetQueue, processed, activeSr)
                        } else if (status != 0) {
                            if (status == -4) {
                                daemon = null
                                activeDaemon = null
                                engineLoaded = false
                            }
                            if (errMsg.isNotBlank()) {
                                _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.reading_stopped, errMsg))
                            }
                            if (status == -4 || engineId == ModelDownloadManager.PACK_TTS_MILI) {
                                finishedNormally = false
                                break
                            }
                        }
                        packetQueue.send(PlaybackPacket.LineEnded)
                        continue
                    }

                    // FAST_CLONE / QWEN 既有路径（零回退）
                    val (spkPath, codesPath) = ensureVoiceEmbeddingReady(
                        d = d,
                        assigned = assigned,
                        tierTag = tierTag,
                        showHint = (i == startIdx)
                    )
                    val prebufSec = if (tierTag == "fast") PREBUFFER_FAST_SEC else PREBUFFER_QWEN_SEC
                    val prebufTargetSamples = (activeSr * prebufSec).toInt()

                    packetQueue.send(
                        PlaybackPacket.LineStarted(
                            lineOrder = line.lineOrder,
                            text = line.text,
                            characterId = line.characterId,
                            characterName = line.characterName,
                            voiceId = assigned.id,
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
                            cacheKey.lang,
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
                                    val pkt = PlaybackPacket.AudioChunk(copy, activeSr)
                                    val res = packetQueue.trySend(pkt)
                                    if (res.isSuccess) return isActive
                                    val sent = runCatching {
                                        kotlinx.coroutines.runBlocking { packetQueue.send(pkt) }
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
                        lineDone.complete(-4 to context.getString(R.string.engine_stopped_retry))
                    } catch (t: Throwable) {
                        lineDone.complete(-3 to (t.message ?: context.getString(R.string.synthesis_error)))
                    }
                    val (status, errMsg) = lineDone.await()
                    if (!isActive || status == -5) {
                        finishedNormally = false
                        break
                    }
                    if (status == 0 && lineAccum.isNotEmpty()) {
                        audioCache.writeLinePcm(cacheKey, concatFloatArrays(lineAccum), activeSr)
                    } else if (status != 0) {
                        if (errMsg.isNotBlank()) {
                            _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.reading_stopped, errMsg))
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
                        statusHint = PlaybackHint(R.string.chapter_finished)
                    )
                    onChapterFinished()
                } else {
                    _state.value = _state.value.copy(isPlaying = false, isSynthesizing = false)
                }
            }
        }
    }

    /**
     * 后台一键「缓存本章」：逐句预合成整章音频到本地 WAV 缓存（保留原生采样率），完成后 0 CPU / 0 耗电秒播。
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
            _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.download_engine))
            return
        }
        val engineId = modelManager.resolveEffectiveTtsEngineId()
        val selection = LineVoices(engineId, voices)
        val charMap = characters.associateBy { it.characterId }
        val fallbackVoice = selection.fallback
        if (fallbackVoice == null) {
            _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.add_voice))
            return
        }

        stopPlaybackInternal(stopFgs = false)
        cancelPrecacheInternal(stopFgs = false)

        val tierTag = modelManager.activeTtsTierTag()
        val modelVersion = modelManager.activeModelVersionTag()
        val speedSnapshot = if (selection.fixed) _state.value.playbackSpeed else 1.0f
        val speedBucket = ChapterAudioCacheManager.formatSpeedBucket(speedSnapshot)
        val langOverride = _state.value.languageOverride
        val total = scriptLines.size

        startPlaybackFgs(bookTitle, caching = true)

        precacheJob = scope.launch {
            val keys = scriptLines.map { line ->
                val assigned = selection.resolve(charMap[line.characterId])
                    ?: fallbackVoice
                buildLineKey(bookId, chapterIndex, tierTag, modelVersion, speedBucket, assigned.id, line, langOverride) to assigned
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
                    statusHint = PlaybackHint(R.string.chapter_already_cached, total)
                )
                return@launch
            }

            _state.value = _state.value.copy(
                isPrecaching = true,
                precacheBookId = bookId,
                precacheChapterIndex = chapterIndex,
                precacheDone = done,
                precacheTotal = total,
                statusHint = PlaybackHint(R.string.caching_chapter, done, total)
            )

            val d = ensureDaemonBound()
            if (d == null) {
                stopPlaybackFgs()
                _state.value = _state.value.copy(isPrecaching = false, statusHint = PlaybackHint(R.string.engine_connection_failed))
                return@launch
            }
            val (ok, errHint, activeSr) = loadActiveEngineOnDaemon(d)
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
                val nextLine = scriptLines.getOrNull(idx + 1)
                val isParagraphEnd = nextLine == null || nextLine.paragraphIndex != line.paragraphIndex
                val (key, assigned) = keys[idx]
                if (audioCache.isCached(key)) continue

                if (selection.fixed) {
                    val (status, errMsg, rawLinePcm) = synthesizeFixedVoiceLine(
                        d = d,
                        mili = engineId == ModelDownloadManager.PACK_TTS_MILI,
                        line = line,
                        isParagraphEnd = isParagraphEnd,
                        speed = speedSnapshot,
                        speakerId = speakerIdForVoiceId(assigned.id),
                        sampleRate = activeSr,
                        isJobActive = { isActive }
                    )
                    if (!isActive || status == -5) {
                        aborted = true
                        break
                    }
                    if (status == 0 && rawLinePcm.isNotEmpty()) {
                        audioCache.writeLinePcm(key, rawLinePcm, activeSr)
                        done++
                        _state.value = _state.value.copy(
                            precacheDone = done,
                            statusHint = PlaybackHint(R.string.caching_chapter, done, total)
                        )
                    } else if (status == -4 || engineId == ModelDownloadManager.PACK_TTS_MILI) {
                        if (status == -4) daemon = null
                        aborted = true
                        _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.caching_stopped, errMsg))
                        break
                    }
                    continue
                }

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
                    lineDone.complete(-4 to context.getString(R.string.engine_stopped))
                } catch (t: Throwable) {
                    lineDone.complete(-3 to (t.message ?: context.getString(R.string.caching_error)))
                }

                val (status, errMsg) = lineDone.await()
                if (!isActive || status == -5) {
                    aborted = true
                    break
                }
                if (status == 0 && chunks.isNotEmpty()) {
                    audioCache.writeLinePcm(key, concatFloatArrays(chunks), activeSr)
                    done++
                    _state.value = _state.value.copy(
                        precacheDone = done,
                        statusHint = PlaybackHint(R.string.caching_chapter, done, total)
                    )
                } else if (status == -4) {
                    aborted = true
                    _state.value = _state.value.copy(statusHint = PlaybackHint(R.string.caching_stopped, errMsg))
                    break
                }
            }

            if (isActive) {
                stopPlaybackFgs()
                _state.value = _state.value.copy(
                    isPrecaching = false,
                    precacheDone = done,
                    statusHint = if (aborted) PlaybackHint(R.string.caching_paused, done, total) else PlaybackHint(R.string.caching_complete, done, total)
                )
            }
        }
    }

    /**
     * Mili handles its own punctuation and number normalization. Only Melo needs extra pauses.
     */
    private suspend fun synthesizeFixedVoiceLine(
        d: ITtsDaemon,
        mili: Boolean,
        line: ScriptLine,
        isParagraphEnd: Boolean,
        speed: Float,
        speakerId: Int,
        sampleRate: Int,
        isJobActive: () -> Boolean
    ): Triple<Int, String, FloatArray> {
        val splitChunks = if (mili) {
            SentenceSplitter.splitForTts(line.text, maxChars = 60).map { SplitChunk(it, 0) }
        } else SentenceSplitter.splitForCustomVitsWithPauses(
            text = line.text,
            maxChars = SentenceSplitter.MAX_CHARS_CUSTOM_VITS,
            isParagraphEnd = isParagraphEnd,
            isDialogueEnd = line.isDialogue
        )
        if (splitChunks.isEmpty()) {
            return Triple(0, "", FloatArray(0))
        }

        val assembled = ArrayList<FloatArray>(splitChunks.size * 2)
        for (chunk in splitChunks) {
            if (!isJobActive()) return Triple(-5, "", FloatArray(0))
            val subPieces = ArrayList<FloatArray>(8)
            val done = CompletableDeferred<Pair<Int, String>>()
            try {
                d.synthesizeStreamWithSpeedAndSpeaker(
                    chunk.text,
                    "chinese",
                    "",
                    "",
                    "",
                    "",
                    0,
                    1.0f,
                    speed,
                    speakerId,
                    object : ITtsStreamCallback.Stub() {
                        override fun onPcmChunk(pcm: FloatArray): Boolean {
                            if (!isJobActive()) return false
                            subPieces.add(pcm.copyOf())
                            return isJobActive()
                        }

                        override fun onComplete(statusCode: Int, errorMessage: String?) {
                            done.complete(statusCode to errorMessage.orEmpty())
                        }
                    }
                )
            } catch (_: DeadObjectException) {
                done.complete(-4 to context.getString(R.string.engine_stopped_retry))
            } catch (t: Throwable) {
                done.complete(-3 to (t.message ?: context.getString(R.string.synthesis_error)))
            }
            val (status, errMsg) = done.await()
            if (status != 0) {
                val message = if (mili && status != -4 && status != -5) {
                    context.getString(R.string.mili_synthesis_failed)
                } else errMsg
                return Triple(status, message, FloatArray(0))
            }
            if (subPieces.isNotEmpty()) {
                assembled.addAll(subPieces)
                val pauseSamples = ((sampleRate.toLong() * chunk.pauseAfterMs) / 1000L).toInt().coerceAtLeast(0)
                if (pauseSamples > 0) {
                    assembled.add(FloatArray(pauseSamples))
                }
            }
        }
        return Triple(0, "", concatFloatArrays(assembled))
    }

    private fun applyPlaybackDspIfNeeded(
        pcm: FloatArray,
        sampleRate: Int,
        isCustomVits: Boolean
    ): FloatArray {
        val preset = currentDspPreset()
        if (!isCustomVits && preset == DspPreset.RAW_BYPASS) return pcm
        return AudioDspPostProcessor.process(pcm = pcm, sampleRate = sampleRate, preset = preset)
    }

    private suspend fun sendPcmInChunks(
        queue: Channel<PlaybackPacket>,
        pcm: FloatArray,
        sampleRate: Int
    ) {
        val step = (sampleRate / 2).coerceAtLeast(4096)
        var off = 0
        while (off < pcm.size) {
            val end = minOf(off + step, pcm.size)
            queue.send(PlaybackPacket.AudioChunk(pcm.copyOfRange(off, end), sampleRate))
            off = end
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
                statusHint = PlaybackHint(R.string.caching_cancelled)
            )
        }
    }

    private suspend fun ensureVoiceEmbeddingReady(
        d: ITtsDaemon,
        assigned: VoiceProfileEntity,
        tierTag: String,
        showHint: Boolean
    ): Pair<String, String> {
        if (tierTag == "custom_vits") return "" to ""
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
                    statusHint = PlaybackHint(R.string.building_voiceprint, assigned.customName)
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
        releaseAudioTrack()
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
            statusHint = PlaybackHint(R.string.engine_released)
        )
    }

    private fun startPlaybackFgs(bookTitle: String, caching: Boolean = false) {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TtsDaemonService::class.java).apply {
                    action = TtsDaemonService.ACTION_START_PLAYBACK_FGS
                    putExtra(TtsDaemonService.EXTRA_BOOK_TITLE, bookTitle)
                    putExtra(TtsDaemonService.EXTRA_CACHING, caching)
                }
            )
            fgsActive = true
        }
    }

    private fun ensurePersistentPlaybackBarRunning() {
        runCatching {
            ContextCompat.startForegroundService(
                context,
                Intent(context, PlaybackStatusBarService::class.java).apply {
                    action = PlaybackStatusBarService.ACTION_ENSURE_ACTIVE
                }
            )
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

    private fun releaseAudioTrack() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.release()
        }
        audioTrack = null
        audioTrackSampleRate = 0
    }

    /**
     * 原生采样率自适应 AudioTrack：24kHz 与 44.1kHz 自动无损直通，切换采样率时平滑重建。
     */
    private fun ensureAudioTrackStarted(sampleRate: Int) {
        val safeSr = sampleRate.takeIf { it in 8000..96000 } ?: DEFAULT_SAMPLE_RATE
        if (audioTrack != null && audioTrackSampleRate == safeSr) return
        releaseAudioTrack()
        val minBuf = AudioTrack.getMinBufferSize(
            safeSr,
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
                    .setSampleRate(safeSr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setBufferSizeInBytes(if (modelManager.resolveEffectiveTtsEngineId() == ModelDownloadManager.PACK_TTS_MILI)
                maxOf(minBuf * 2, safeSr) else maxOf(minBuf * 4, safeSr * 4 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .apply { play() }
        audioTrackSampleRate = safeSr
        Log.i(TAG, "Started native AudioTrack at ${safeSr}Hz (zero resampling)")
    }
}
