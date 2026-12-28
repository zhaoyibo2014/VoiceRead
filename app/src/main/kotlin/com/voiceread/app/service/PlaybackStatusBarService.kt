package com.voiceread.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.IBinder
import com.voiceread.app.MainActivity
import com.voiceread.app.R
import com.voiceread.app.VoiceReadApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 轻量常驻媒体播控前台服务（运行于 :main 进程，<1MB 内存）：
 *  - 接入系统 MediaSession + MediaStyle 前台通知，退后台时由系统原生在状态栏/居中超级岛展示播控胶囊；
 *  - App 打开在前台时不额外自绘顶部胶囊，界面零遮挡；
 *  - 独立 :tts 推理子进程暂停 60s 仍照常自动销毁归零内存，互不影响；
 *  - 仅当用户在最近任务划掉杀掉 App（onTaskRemoved）或主动关闭时才彻底移除通知并停止服务。
 */
class PlaybackStatusBarService : Service() {
    companion object {
        const val ACTION_ENSURE_ACTIVE = "com.voiceread.app.PLAYBACK_BAR_ENSURE"
        const val ACTION_TOGGLE_PLAY_PAUSE = "com.voiceread.app.PLAYBACK_BAR_TOGGLE"
        const val ACTION_STOP_AND_HIDE = "com.voiceread.app.PLAYBACK_BAR_STOP"

        private const val CHANNEL_ID = "voiceread_media_bar"
        private const val NOTIF_ID = 2018
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null
    private var mediaSession: MediaSession? = null

    private val appInstance: VoiceReadApp get() = application as VoiceReadApp

    override fun onCreate() {
        super.onCreate()
        initMediaSession()
        observePlaybackState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE_PLAY_PAUSE -> {
                appInstance.playbackController.togglePlayPause()
                syncWithState(appInstance.playbackController.state.value)
            }
            ACTION_STOP_AND_HIDE -> {
                shutdownService()
                return START_NOT_STICKY
            }
            else -> {
                syncWithState(appInstance.playbackController.state.value)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        syncWithState(appInstance.playbackController.state.value)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // 仅当用户真正划掉杀掉 App 时才彻底停止播控与系统状态栏胶囊
        runCatching { appInstance.playbackController.releaseTtsMemoryNow() }
        shutdownService()
    }

    override fun onDestroy() {
        runCatching {
            mediaSession?.isActive = false
            mediaSession?.release()
        }
        mediaSession = null
        stateJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun initMediaSession() {
        mediaSession = MediaSession(this, "VoiceReadMediaBar").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    appInstance.playbackController.resumeLastPlayback()
                }

                override fun onPause() {
                    appInstance.playbackController.stopPlaybackOnly()
                }

                override fun onStop() {
                    appInstance.playbackController.stopPlaybackOnly()
                }
            })
            isActive = true
        }
    }

    private fun observePlaybackState() {
        stateJob?.cancel()
        stateJob = scope.launch {
            appInstance.playbackController.state.collect { st ->
                syncWithState(st)
            }
        }
    }

    private fun syncWithState(st: PlaybackUiState) {
        if (st.bookId == null) return
        updateMediaSession(st)
        updateForegroundNotification(st)
    }

    private fun updateMediaSession(st: PlaybackUiState) {
        val session = mediaSession ?: return
        val meta = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, st.bookTitle.ifBlank { getString(R.string.playback_title) })
            .putString(
                MediaMetadata.METADATA_KEY_ARTIST,
                st.chapterTitle.ifBlank { st.voiceLabel(this).ifBlank { getString(R.string.playback_offline_engine) } }
            )
            .build()
        session.setMetadata(meta)
        val ps = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP
            )
            .setState(
                if (st.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                st.playbackSpeed
            )
            .build()
        session.setPlaybackState(ps)
    }

    private fun updateForegroundNotification(st: PlaybackUiState) {
        runCatching {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.playback_channel), NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                    setSound(null, null)
                }
            )
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra("open_reader_book_id", st.bookId)
            }
            val contentPi = PendingIntent.getActivity(
                this,
                101,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val toggleIntent = Intent(this, PlaybackStatusBarService::class.java).apply {
                action = ACTION_TOGGLE_PLAY_PAUSE
            }
            val togglePi = PendingIntent.getService(
                this,
                102,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = st.bookTitle.ifBlank { getString(R.string.playback_title) }
            val statePrefix = if (st.isPlaying) getString(R.string.reading) else getString(R.string.paused)
            val subText = st.chapterTitle.ifBlank { st.voiceLabel(this).ifBlank { getString(R.string.offline_reading) } }
            val toggleIcon = if (st.isPlaying) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            val toggleLabel = if (st.isPlaying) getString(R.string.pause) else getString(R.string.resume)

            val builder = Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(if (st.isPlaying) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
                .setContentTitle("$statePrefix · $title")
                .setContentText(subText)
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(
                    Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, toggleIcon),
                        toggleLabel,
                        togglePi
                    ).build()
                )

            mediaSession?.let { session ->
                builder.setStyle(
                    Notification.MediaStyle()
                        .setMediaSession(session.sessionToken)
                        .setShowActionsInCompactView(0)
                )
            }
            startForeground(NOTIF_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        }
    }

    private fun shutdownService() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }
}
