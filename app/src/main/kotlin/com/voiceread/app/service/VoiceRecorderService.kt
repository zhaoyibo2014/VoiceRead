package com.voiceread.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import com.voiceread.app.MainActivity
import com.voiceread.app.R
import com.voiceread.purify.WavCodec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

data class RecorderUiState(
    val isRecording: Boolean = false,
    val isInternalMode: Boolean = true,
    val videoCaptureReady: Boolean = false,
    val elapsedSec: Float = 0f,
    val maxSec: Float = 15f,
    val liveLevel: Float = 0f,
    val isSignalDetected: Boolean = false,
    val lastCapturedFilePath: String? = null,
    val lastCapturedSource: String? = null,
    val errorDetail: String? = null,
    val lastCaptureSilentWarning: Boolean = false,
    @StringRes val statusRes: Int = R.string.capture_prompt
)

/**
 * 前台双源录声服务：
 *  - 手机内录（AudioPlaybackCapture）：纯系统媒体音轨直采，零环境杂音，录完立即释放通道；
 *  - 麦克风直录（MIC）：适合安静环境直接录制真人说话声。
 */
class VoiceRecorderService : Service() {
    companion object {
        const val ACTION_START_MIC = "com.voiceread.app.REC_START_MIC"
        const val ACTION_START_INTERNAL = "com.voiceread.app.REC_START_INTERNAL"
        const val ACTION_STOP_FINISH = "com.voiceread.app.REC_STOP_FINISH"
        const val ACTION_CANCEL = "com.voiceread.app.REC_CANCEL"
        const val EXTRA_VIDEO = "video_capture"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_OPEN_APP_ON_FINISH = "open_app_on_finish"

        private const val PREFS_RECORDER = "voiceread_recorder_prefs"
        private const val KEY_MAX_SECONDS = "max_record_seconds"
        private const val KEY_DEFAULT_FULLBAND = "default_fullband_24k"
        private const val KEY_PREFER_INTERNAL = "prefer_internal_capture"

        private const val CHANNEL_ID = "voiceread_recorder"
        private const val NOTIF_ID = 2001
        private const val SAMPLE_RATE = 44100

        private val _state = MutableStateFlow(RecorderUiState())
        val state: StateFlow<RecorderUiState> = _state.asStateFlow()

        fun getMaxSeconds(context: Context): Int =
            context.getSharedPreferences(PREFS_RECORDER, Context.MODE_PRIVATE)
                .getInt(KEY_MAX_SECONDS, 15).coerceIn(10, 15)

        fun setMaxSeconds(context: Context, sec: Int) {
            val clamped = if (sec <= 10) 10 else 15
            context.getSharedPreferences(PREFS_RECORDER, Context.MODE_PRIVATE)
                .edit().putInt(KEY_MAX_SECONDS, clamped).apply()
            _state.value = _state.value.copy(maxSec = clamped.toFloat())
        }

        fun isDefaultFullband(context: Context): Boolean =
            context.getSharedPreferences(PREFS_RECORDER, Context.MODE_PRIVATE)
                .getBoolean(KEY_DEFAULT_FULLBAND, true)

        fun setDefaultFullband(context: Context, fullband: Boolean) {
            context.getSharedPreferences(PREFS_RECORDER, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_DEFAULT_FULLBAND, fullband).apply()
        }

        fun isPreferInternalCapture(context: Context): Boolean =
            context.getSharedPreferences(PREFS_RECORDER, Context.MODE_PRIVATE)
                .getBoolean(KEY_PREFER_INTERNAL, true)

        fun setPreferInternalCapture(context: Context, internal: Boolean) {
            context.getSharedPreferences(PREFS_RECORDER, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PREFER_INTERNAL, internal).apply()
        }

        fun consumeCapturedResult(@StringRes nextStatusRes: Int = R.string.capture_prompt) {
            _state.value = _state.value.copy(
                lastCapturedFilePath = null,
                lastCaptureSilentWarning = false,
                statusRes = nextStatusRes,
                errorDetail = null
            )
        }
    }

    private val recording = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaProjection: MediaProjection? = null
    @Volatile private var openAppOnFinish = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            recording.set(false)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_FINISH -> {
                recording.set(false)
                return START_NOT_STICKY
            }
            ACTION_CANCEL -> {
                cancelled.set(true)
                recording.set(false)
                return START_NOT_STICKY
            }
            ACTION_START_MIC -> {
                if (recording.get()) return START_NOT_STICKY
                openAppOnFinish = intent.getBooleanExtra(EXTRA_OPEN_APP_ON_FINISH, false)
                val maxSec = getMaxSeconds(this)
                startForegroundSafe(false, maxSec)
                startCaptureThread(internalMode = false, maxSeconds = maxSec)
            }
            ACTION_START_INTERNAL -> {
                if (recording.get()) return START_NOT_STICKY
                openAppOnFinish = intent.getBooleanExtra(EXTRA_OPEN_APP_ON_FINISH, false)
                val rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                if (data == null) {
                    stopSelfClean()
                    return START_NOT_STICKY
                }
                val video = intent.getBooleanExtra(EXTRA_VIDEO, false)
                val maxSec = if (video) 4 * 3600 else getMaxSeconds(this)
                mediaProjection = runCatching {
                    startForegroundSafe(true, maxSec)
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    mpm.getMediaProjection(rc, data)?.also {
                        it.registerCallback(projectionCallback, mainHandler)
                    }
                }.getOrNull()
                if (mediaProjection == null) {
                    _state.value = RecorderUiState(statusRes = R.string.internal_capture_failed)
                    stopSelfClean()
                    return START_NOT_STICKY
                }
                startCaptureThread(internalMode = true, maxSeconds = maxSec, video = video)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val st = state.value
        if (st.isRecording) startForegroundSafe(st.isInternalMode, st.maxSec.toInt())
    }

    private fun startForegroundSafe(internalMode: Boolean, maxSec: Int) {
        val contentText = getString(
            if (internalMode) R.string.recording_internal_notice else R.string.recording_mic_notice, maxSec
        )
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.recorder_channel), NotificationManager.IMPORTANCE_LOW)
        )
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { putExtra("open_tab", "studio") },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, VoiceRecorderService::class.java).setAction(ACTION_STOP_FINISH),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 2, Intent(this, VoiceRecorderService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (internalMode) getString(R.string.recording_internal) else getString(R.string.recording_mic))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_tile_mic)
            .setContentIntent(openPi)
            .addAction(0, getString(R.string.finish), stopPi)
            .addAction(0, getString(R.string.cancel), cancelPi)
            .setOngoing(true)
            .build()

        val fgsType = if (internalMode) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            if (android.os.Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        }
        startForeground(NOTIF_ID, notif, fgsType)
    }

    private fun startCaptureThread(internalMode: Boolean, maxSeconds: Int, video: Boolean = false) {
        val sampleRate = if (video) 16000 else SAMPLE_RATE
        recording.set(true)
        cancelled.set(false)
        _state.value = RecorderUiState(
            isRecording = true,
            isInternalMode = internalMode,
            elapsedSec = 0f,
            maxSec = maxSeconds.toFloat(),
            statusRes = if (internalMode) R.string.recording_internal_hint else R.string.recording_mic_hint
        )

        Thread({
            var audioRecord: AudioRecord? = null
            var output: java.io.OutputStream? = null
            var temporary: File? = null
            try {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    error(getString(R.string.microphone_permission))
                }
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val bufSize = maxOf(minBuf * 2, 8192)
                audioRecord = if (internalMode) {
                    val proj = mediaProjection ?: error(getString(R.string.internal_unavailable))
                    val cfg = AudioPlaybackCaptureConfiguration.Builder(proj)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    val fmt = AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build()
                    AudioRecord.Builder()
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(bufSize)
                        .setAudioPlaybackCaptureConfig(cfg)
                        .build()
                } else {
                    AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        sampleRate,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufSize
                    )
                }

                if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                    error(getString(R.string.recording_unavailable))
                }

                val maxSamples = sampleRate * maxSeconds
                val collected = if (video) null else FloatArray(maxSamples)
                val bytes = ByteArray(4096)
                if (video) {
                    val dir = File(cacheDir, "video-captures").apply { mkdirs() }
                    dir.listFiles()?.forEach { it.delete() }
                    temporary = File.createTempFile("capture-", ".pcm", dir)
                    output = temporary.outputStream().buffered(65536)
                }
                var totalRead = 0
                val shortBuf = ShortArray(2048)

                audioRecord.startRecording()
                if (video) _state.value = _state.value.copy(videoCaptureReady = true)
                val startMs = System.currentTimeMillis()
                var maxAbs = 0
                var lastEmitMs = 0L

                while (recording.get() && totalRead < maxSamples) {
                    val n = audioRecord.read(shortBuf, 0, shortBuf.size)
                    if (n > 0) {
                        var sumSq = 0.0
                        val take = minOf(n, maxSamples - totalRead)
                        for (i in 0 until take) {
                            val v = shortBuf[i]
                            val av = abs(v.toInt())
                            if (av > maxAbs) maxAbs = av
                            sumSq += av.toDouble() * av.toDouble()
                            if (collected != null) collected[totalRead + i] = v / 32768f
                            else {
                                bytes[i * 2] = v.toInt().toByte()
                                bytes[i * 2 + 1] = (v.toInt() shr 8).toByte()
                            }
                        }
                        output?.write(bytes, 0, take * 2)
                        totalRead += take
                        val rms = sqrt(sumSq / take.coerceAtLeast(1))
                        val level = (rms / 6500.0).coerceIn(0.0, 1.0).toFloat()
                        val now = System.currentTimeMillis()
                        if (video && totalRead / sampleRate != (totalRead - take) / sampleRate &&
                            android.os.StatFs(cacheDir.path).availableBytes < 48L * 1024 * 1024) {
                            error(getString(R.string.director_no_space))
                        }
                        if (now - lastEmitMs >= 80L) {
                            lastEmitMs = now
                            val elapsed = ((now - startMs) / 1000f).coerceAtMost(maxSeconds.toFloat())
                            _state.value = _state.value.copy(
                                elapsedSec = elapsed,
                                liveLevel = level,
                                isSignalDetected = rms > 120.0
                            )
                        }
                    } else if (n < 0) {
                        break
                    }
                }

                output?.close()
                if (cancelled.get() || totalRead < sampleRate / 2) {
                    _state.value = RecorderUiState(
                        isInternalMode = internalMode,
                        maxSec = maxSeconds.toFloat(),
                        statusRes = R.string.recording_cancelled
                    )
                } else {
                    val tempDir = File(cacheDir, "raw_captures").apply { mkdirs() }
                    val outWav = temporary ?: File(tempDir, "cap_${System.currentTimeMillis()}.wav")
                    if (collected != null) WavCodec.writeMonoWav16(outWav, collected.copyOf(totalRead), sampleRate)
                    val isSilent = maxAbs < 30
                    if (isSilent) outWav.delete() else temporary = null
                    _state.value = RecorderUiState(
                        isRecording = false,
                        isInternalMode = internalMode,
                        elapsedSec = totalRead / sampleRate.toFloat(),
                        maxSec = maxSeconds.toFloat(),
                        lastCapturedFilePath = if (isSilent) null else outWav.absolutePath,
                        lastCapturedSource = if (video) "VIDEO" else if (internalMode) "INTERNAL" else "MIC",
                        lastCaptureSilentWarning = isSilent,
                        statusRes = if (isSilent) {
                            if (internalMode) R.string.internal_silent
                            else R.string.microphone_silent
                        } else {
                            R.string.recording_complete
                        }
                    )
                    if (!isSilent && openAppOnFinish) {
                        runCatching {
                            val openIntent = Intent(this, MainActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                                putExtra("open_tab", "studio")
                            }
                            startActivity(openIntent)
                        }
                    }
                }
            } catch (t: Throwable) {
                _state.value = RecorderUiState(
                    isInternalMode = internalMode,
                    maxSec = maxSeconds.toFloat(),
                    errorDetail = t.message ?: t.javaClass.simpleName,
                    statusRes = R.string.recording_failed
                )
            } finally {
                recording.set(false)
                runCatching { output?.close() }
                temporary?.delete()
                runCatching { audioRecord?.stop() }
                runCatching { audioRecord?.release() }
                stopSelfClean()
            }
        }, "VoiceReadRecorder").start()
    }

    private fun stopSelfClean() {
        mediaProjection?.let {
            runCatching { it.unregisterCallback(projectionCallback) }
            runCatching { it.stop() }
        }
        mediaProjection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
}
