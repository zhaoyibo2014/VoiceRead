package com.voiceread.tts

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * 独立懒加载可休眠 TTS 推理进程（android:process=":tts"）：
 *  - 支持双引擎按需互斥常驻：极速克隆引擎（MeloTTS + OpenVoice V2）或高保真剧场引擎（Qwen3-TTS GGUF），
 *    任一时刻只驻留单一引擎，切换档位即时释放旧模型内存；
 *  - 朗读与章节预缓存时升格为 mediaPlayback 前台服务 + THREAD_PRIORITY_URGENT_AUDIO，保障锁屏听书与大核调度；
 *  - 空闲暂停超过 60 秒自动销毁进程，操作系统 100% 回收全部推理内存。
 */
class TtsDaemonService : Service() {
    companion object {
        const val ACTION_START_PLAYBACK_FGS = "com.voiceread.tts.START_PLAYBACK_FGS"
        const val ACTION_STOP_PLAYBACK_FGS = "com.voiceread.tts.STOP_PLAYBACK_FGS"
        const val EXTRA_BOOK_TITLE = "book_title"
        const val EXTRA_CACHING = "caching"

        private const val CHANNEL_ID = "voiceread_playback"
        private const val NOTIF_ID = 2003
        private const val IDLE_AUTO_KILL_MS = 60_000L
    }

    private enum class EngineMode { NONE, QWEN, FAST_CLONE, CUSTOM_VITS, MILI }

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            r.run()
        }, "VoiceReadTtsInfer")
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val engineLock = Any()
    private val handleRef = AtomicLong(0L)
    @Volatile private var engineMode: EngineMode = EngineMode.NONE
    @Volatile private var loadedTalker: String = ""
    @Volatile private var loadedCodec: String = ""
    @Volatile private var loadedFastDir: String = ""
    @Volatile private var loadedCustomVitsDir: String = ""
    @Volatile private var loadedCustomVitsType: String = ""
    @Volatile private var fastEngine: FastCloneTtsEngine? = null
    @Volatile private var customVitsEngine: CustomVitsBackend? = null

    @Volatile private var mili: MiliTtsEngine? = null
    @Volatile private var miliError = ""
    private val cancelEpoch = AtomicLong()

    private val idleKillRunnable = Runnable {
        releaseInternalAndKill()
    }

    private fun resetIdleTimer() {
        mainHandler.removeCallbacks(idleKillRunnable)
        if (foregroundTitle == null) mainHandler.postDelayed(idleKillRunnable, IDLE_AUTO_KILL_MS)
    }

    @Volatile private var foregroundTitle: String? = null
    private var caching = false

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        foregroundTitle?.let { promoteToPlaybackForeground(it) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_PLAYBACK_FGS -> {
                mainHandler.removeCallbacks(idleKillRunnable)
                val title = intent.getStringExtra(EXTRA_BOOK_TITLE).orEmpty()
                caching = intent.getBooleanExtra(EXTRA_CACHING, false)
                foregroundTitle = title
                promoteToPlaybackForeground(title)
            }
            ACTION_STOP_PLAYBACK_FGS -> {
                foregroundTitle = null
                runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
                resetIdleTimer()
            }
        }
        return START_NOT_STICKY
    }

    private fun promoteToPlaybackForeground(bookTitle: String) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.tts_channel), NotificationManager.IMPORTANCE_LOW)
            )
            val title = bookTitle.ifBlank { getString(R.string.tts_audiobook) }
            val notif = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(if (caching) R.string.tts_caching else R.string.tts_reading, title))
                .setContentText(getString(R.string.tts_offline))
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
    }

    private fun releaseFastEngineLocked() {
        fastEngine?.release()
        fastEngine = null
        loadedFastDir = ""
    }

    private fun releaseCustomVitsEngineLocked() {
        customVitsEngine?.release()
        customVitsEngine = null
        loadedCustomVitsDir = ""
        loadedCustomVitsType = ""
    }

    private fun releaseQwenLocked() {
        val old = handleRef.getAndSet(0L)
        if (old != 0L) runCatching { QwenTtsBridge.nativeFree(old) }
        loadedTalker = ""
        loadedCodec = ""
    }

    private fun releaseEnginesLocked() {
        engineMode = EngineMode.NONE
        mili?.close()
        mili = null
        miliError = ""
        releaseCustomVitsEngineLocked()
        releaseFastEngineLocked()
        releaseQwenLocked()
    }

    private val binder = object : ITtsDaemon.Stub() {
        override fun ensureMiliLoaded(): Boolean = synchronized(engineLock) {
            mainHandler.removeCallbacks(idleKillRunnable)
            try {
                if (engineMode != EngineMode.MILI) {
                    releaseEnginesLocked()
                    mili = MiliTtsEngine.load(this@TtsDaemonService)
                    engineMode = EngineMode.MILI
                }
                true
            } catch (t: Throwable) {
                miliError = getString(R.string.tts_model_not_loaded)
                android.util.Log.e("VoiceReadMili", "Cannot load bundled voices", t)
                false
            } finally {
                resetIdleTimer()
            }
        }

        override fun ensureModelLoaded(talkerGgufPath: String, codecGgufPath: String): Boolean {
            mainHandler.removeCallbacks(idleKillRunnable)
            synchronized(engineLock) {
                if (engineMode == EngineMode.QWEN &&
                    handleRef.get() != 0L &&
                    loadedTalker == talkerGgufPath &&
                    loadedCodec == codecGgufPath
                ) {
                    resetIdleTimer()
                    return true
                }
                releaseEnginesLocked()

                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val h = QwenTtsBridge.nativeInit(talkerGgufPath, codecGgufPath, 8.0f)
                if (h != 0L) {
                    handleRef.set(h)
                    loadedTalker = talkerGgufPath
                    loadedCodec = codecGgufPath
                    engineMode = EngineMode.QWEN
                    resetIdleTimer()
                    return true
                }
                engineMode = EngineMode.NONE
                return false
            }
        }

        override fun ensureFastModelLoaded(fastModelDir: String): Boolean {
            mainHandler.removeCallbacks(idleKillRunnable)
            synchronized(engineLock) {
                if (engineMode == EngineMode.FAST_CLONE &&
                    fastEngine != null &&
                    loadedFastDir == fastModelDir
                ) {
                    resetIdleTimer()
                    return true
                }
                releaseEnginesLocked()

                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val loaded = FastCloneTtsEngine.load(fastModelDir)
                if (loaded != null) {
                    fastEngine = loaded
                    loadedFastDir = fastModelDir
                    engineMode = EngineMode.FAST_CLONE
                    resetIdleTimer()
                    return true
                }
                engineMode = EngineMode.NONE
                return false
            }
        }

        override fun ensureCustomVitsLoaded(modelDir: String, engineType: String?): Boolean {
            mainHandler.removeCallbacks(idleKillRunnable)
            val resolvedType = engineType.orEmpty().ifBlank { CustomVitsTtsEngine.ENGINE_TYPE_MELO_VITS }
            synchronized(engineLock) {
                if (engineMode == EngineMode.CUSTOM_VITS &&
                    customVitsEngine != null &&
                    loadedCustomVitsDir == modelDir &&
                    loadedCustomVitsType == resolvedType
                ) {
                    resetIdleTimer()
                    return true
                }
                releaseEnginesLocked()

                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                val rootDir = File(modelDir)
                val loaded: CustomVitsBackend? = if (CustomVitsWithBertEngine.isSupportedDir(rootDir)) {
                    runCatching { QwenTtsBridge.nativePinPerfCores() }
                    CustomVitsWithBertEngine.load(modelDir)
                        ?: CustomVitsTtsEngine.load(modelDir, resolvedType)
                } else {
                    CustomVitsTtsEngine.load(modelDir, resolvedType)
                }
                if (loaded != null) {
                    customVitsEngine = loaded
                    loadedCustomVitsDir = modelDir
                    loadedCustomVitsType = resolvedType
                    engineMode = EngineMode.CUSTOM_VITS
                    resetIdleTimer()
                    return true
                }
                engineMode = EngineMode.NONE
                return false
            }
        }

        override fun getActiveSampleRate(): Int {
            return when (engineMode) {
                EngineMode.MILI -> MiliTtsEngine.SAMPLE_RATE
                EngineMode.CUSTOM_VITS -> customVitsEngine?.sampleRate ?: 44100
                EngineMode.FAST_CLONE, EngineMode.QWEN, EngineMode.NONE -> OpenVoiceDsp.OUTPUT_SR
            }
        }

        override fun getActiveSpeakerCount(): Int {
            return when (engineMode) {
                EngineMode.MILI -> MiliVoice.entries.size
                EngineMode.CUSTOM_VITS -> customVitsEngine?.numSpeakers ?: 1
                else -> 1
            }
        }

        override fun isBertCustomVitsActive(): Boolean {
            return engineMode == EngineMode.CUSTOM_VITS && (customVitsEngine?.isBertEngine == true)
        }

        override fun extractVoiceLatents(
            refWav24kPath: String,
            outSpkEmbPath: String,
            outRefCodesPath: String
        ): Boolean {
            mainHandler.removeCallbacks(idleKillRunnable)
            synchronized(engineLock) {
                if (engineMode == EngineMode.CUSTOM_VITS || engineMode == EngineMode.MILI) {
                    // 单阶段定制 VITS 模型已固化目标音色，无需提取参考音频声纹
                    resetIdleTimer()
                    return true
                }
                val pcm = readWavMonoFloat(File(refWav24kPath)) ?: return false
                val ok = when (engineMode) {
                    EngineMode.FAST_CLONE -> {
                        val fe = fastEngine ?: return false
                        fe.extractToneEmbeddingFromPcm24k(pcm, outSpkEmbPath)
                    }
                    EngineMode.QWEN -> {
                        val h = handleRef.get()
                        if (h == 0L) return false
                        QwenTtsBridge.nativeExtractVoiceRefToFiles(h, pcm, outSpkEmbPath, outRefCodesPath)
                    }
                    EngineMode.MILI, EngineMode.CUSTOM_VITS -> true
                    EngineMode.NONE -> false
                }
                resetIdleTimer()
                return ok
            }
        }

        override fun synthesizeStream(
            text: String,
            langCode: String,
            spkEmbPath: String?,
            refCodesPath: String?,
            refText: String?,
            fallbackWav24kPath: String?,
            maxTokens: Int,
            repPenalty: Float,
            callback: ITtsStreamCallback
        ) {
            synthesizeStreamWithSpeed(
                text,
                langCode,
                spkEmbPath,
                refCodesPath,
                refText,
                fallbackWav24kPath,
                maxTokens,
                repPenalty,
                1.0f,
                callback
            )
        }

        override fun synthesizeStreamWithSpeed(
            text: String,
            langCode: String,
            spkEmbPath: String?,
            refCodesPath: String?,
            refText: String?,
            fallbackWav24kPath: String?,
            maxTokens: Int,
            repPenalty: Float,
            speed: Float,
            callback: ITtsStreamCallback
        ) {
            synthesizeStreamWithSpeedAndSpeaker(
                text,
                langCode,
                spkEmbPath,
                refCodesPath,
                refText,
                fallbackWav24kPath,
                maxTokens,
                repPenalty,
                speed,
                0,
                callback
            )
        }

        override fun synthesizeStreamWithSpeedAndSpeaker(
            text: String,
            langCode: String,
            spkEmbPath: String?,
            refCodesPath: String?,
            refText: String?,
            fallbackWav24kPath: String?,
            maxTokens: Int,
            repPenalty: Float,
            speed: Float,
            speakerId: Int,
            callback: ITtsStreamCallback
        ) {
            mainHandler.removeCallbacks(idleKillRunnable)
            val epoch = cancelEpoch.get()
            val requestedMili = mili
            worker.execute {
                try {
                    if (epoch != cancelEpoch.get()) {
                        callback.onComplete(-5, "")
                        return@execute
                    }
                    when (engineMode) {
                        EngineMode.MILI -> {
                            val engine = checkNotNull(requestedMili)
                            val pcm = engine.synthesize(text, speed, speakerId)
                            // Limit each Binder transaction to half a second of float PCM.
                            val step = MiliTtsEngine.SAMPLE_RATE / 2
                            for (i in pcm.indices step step) {
                                if (epoch != cancelEpoch.get() ||
                                    !callback.onPcmChunk(pcm.copyOfRange(i, minOf(i + step, pcm.size)))) {
                                    callback.onComplete(-5, "")
                                    return@execute
                                }
                            }
                            callback.onComplete(0, "")
                        }
                        EngineMode.CUSTOM_VITS -> {
                            val ce = customVitsEngine
                            if (ce == null) {
                                callback.onComplete(-1, getString(R.string.tts_vits_not_loaded))
                                return@execute
                            }
                            val st = ce.synthesizeStream(
                                text = text,
                                speed = speed,
                                speakerId = speakerId,
                                onAudioChunk = { samples ->
                                    runCatching { callback.onPcmChunk(samples) }.getOrDefault(false)
                                }
                            )
                            val err = if (st != 0) {
                                if (ce.isBertEngine) CustomVitsWithBertEngine.lastError else CustomVitsTtsEngine.lastError
                            } else ""
                            runCatching { callback.onComplete(st, err) }
                        }

                        EngineMode.FAST_CLONE -> {
                            val fe = fastEngine
                            if (fe == null) {
                                callback.onComplete(-1, getString(R.string.tts_fast_not_loaded))
                                return@execute
                            }
                            val fallbackPcm = if (spkEmbPath.isNullOrBlank() || !File(spkEmbPath).isFile) {
                                fallbackWav24kPath?.let { File(it) }?.takeIf { it.isFile }?.let(::readWavMonoFloat)
                            } else null
                            val st = fe.synthesizeStream(
                                text = text,
                                targetSePath = spkEmbPath,
                                fallbackPcm24k = fallbackPcm,
                                onAudioChunk = { samples ->
                                    runCatching { callback.onPcmChunk(samples) }.getOrDefault(false)
                                }
                            )
                            val err = if (st != 0) FastCloneTtsEngine.lastError else ""
                            runCatching { callback.onComplete(st, err) }
                        }

                        EngineMode.QWEN -> {
                            val h = handleRef.get()
                            if (h == 0L) {
                                callback.onComplete(-1, getString(R.string.tts_model_not_loaded))
                                return@execute
                            }
                            val fallbackPcm = if (spkEmbPath.isNullOrBlank() || !File(spkEmbPath).isFile) {
                                fallbackWav24kPath?.let { File(it) }?.takeIf { it.isFile }?.let(::readWavMonoFloat)
                            } else null

                            val st = QwenTtsBridge.nativeSynthesizeStream(
                                handle = h,
                                text = text,
                                lang = langCode,
                                spkEmbPath = spkEmbPath,
                                refCodesPath = refCodesPath,
                                refText = refText,
                                fallbackAudio24k = fallbackPcm,
                                maxTokens = maxTokens,
                                repPenalty = repPenalty,
                                callback = object : NativeChunkCallback {
                                    override fun onAudioChunk(samples: FloatArray): Boolean {
                                        return runCatching { callback.onPcmChunk(samples) }.getOrDefault(false)
                                    }
                                }
                            )
                            val err = if (st != 0) QwenTtsBridge.nativeLastError() else ""
                            runCatching { callback.onComplete(st, err) }
                        }

                        EngineMode.NONE -> {
                            runCatching { callback.onComplete(-1, getString(R.string.tts_model_not_loaded)) }
                        }
                    }
                } catch (t: Throwable) {
                    val message = if (requestedMili != null) {
                        android.util.Log.e("VoiceReadMili", "Synthesis failed", t)
                        getString(R.string.tts_synthesis_error)
                    } else t.message ?: getString(R.string.tts_synthesis_error)
                    runCatching { callback.onComplete(-3, message) }
                } finally {
                    resetIdleTimer()
                }
            }
        }

        override fun cancelCurrent() {
            cancelEpoch.incrementAndGet()
            customVitsEngine?.cancel()
            fastEngine?.cancel()
            val h = handleRef.get()
            if (h != 0L) QwenTtsBridge.nativeCancel(h)
        }

        override fun releaseAndKill() {
            releaseInternalAndKill()
        }

        override fun getLastError(): String {
            return when (engineMode) {
                EngineMode.MILI -> miliError
                EngineMode.CUSTOM_VITS -> if (customVitsEngine?.isBertEngine == true) {
                    CustomVitsWithBertEngine.lastError
                } else {
                    CustomVitsTtsEngine.lastError
                }
                EngineMode.FAST_CLONE -> FastCloneTtsEngine.lastError
                EngineMode.QWEN -> runCatching { QwenTtsBridge.nativeLastError() }.getOrDefault("")
                EngineMode.NONE -> miliError.ifBlank { CustomVitsWithBertEngine.lastError }
                    .ifBlank { CustomVitsTtsEngine.lastError }
                    .ifBlank { FastCloneTtsEngine.lastError }
                    .ifBlank { runCatching { QwenTtsBridge.nativeLastError() }.getOrDefault("") }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    private fun releaseInternalAndKill() {
        mainHandler.removeCallbacks(idleKillRunnable)
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        synchronized(engineLock) {
            releaseEnginesLocked()
            engineMode = EngineMode.NONE
        }
        stopSelf()
        Thread {
            runCatching { Thread.sleep(100) }
            Process.killProcess(Process.myPid())
        }.start()
    }

    private fun readWavMonoFloat(file: File): FloatArray? {
        if (!file.isFile) return null
        return runCatching {
            val bytes = BufferedInputStream(FileInputStream(file)).use { it.readBytes() }
            if (bytes.size < 44) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var pos = 12
            var channels = 1
            var bits = 16
            var dataOff = -1
            var dataLen = 0
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4, Charsets.US_ASCII)
                val sz = bb.getInt(pos + 4)
                val body = pos + 8
                if (id == "fmt " && body + 16 <= bytes.size) {
                    channels = bb.getShort(body + 2).toInt().coerceAtLeast(1)
                    bits = bb.getShort(body + 14).toInt().coerceAtLeast(8)
                } else if (id == "data") {
                    dataOff = body
                    dataLen = minOf(sz, bytes.size - body)
                    break
                }
                pos = body + sz + (sz and 1)
            }
            if (dataOff < 0 || dataLen <= 0) return null
            val bps = bits / 8
            val frames = dataLen / (bps * channels)
            val out = FloatArray(frames)
            var p = dataOff
            for (i in 0 until frames) {
                var acc = 0f
                for (c in 0 until channels) {
                    acc += if (bits == 16) bb.getShort(p) / 32768f else bb.getFloat(p)
                    p += bps
                }
                out[i] = acc / channels
            }
            out
        }.getOrNull()
    }
}
