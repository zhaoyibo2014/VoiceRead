package com.voiceread.app

import android.app.Application
import android.content.*
import android.net.Uri
import android.os.*
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.VideoLink
import com.voiceread.app.service.VideoSpeakerService
import com.voiceread.app.service.VoiceRecorderService
import kotlinx.coroutines.*
import java.io.File
import java.util.UUID

internal data class VideoVoice(
    val profile: VoiceProfileEntity, val speechSeconds: Float, val name: String, val saved: Boolean = false
)

/** Survives activity recreation. Staged files are never used as library paths. */
internal class VideoImport(application: Application) : AndroidViewModel(application) {
    private val app = application as VoiceReadApp
    var open by mutableStateOf(false)
    var text by mutableStateOf("")
    var source by mutableStateOf<Uri?>(null)
        private set
    var separate by mutableStateOf(false)
    var running by mutableStateOf(false)
        private set
    var done by mutableLongStateOf(0)
    var total by mutableLongStateOf(0)
    var preparing by mutableStateOf(false)
    var saving by mutableStateOf(false)
        private set
    var error by mutableIntStateOf(0)
    var voices by mutableStateOf<List<VideoVoice>>(emptyList())
        private set
    var pendingLink: VideoLink? = null
    var awaitingPlayback by mutableStateOf(false)
    private var folder: File? = null
    private var connection: ServiceConnection? = null

    init {
        val root = File(app.cacheDir, "speaker-imports")
        val abandoned = root.listFiles().orEmpty()
        viewModelScope.launch(Dispatchers.IO) { abandoned.forEach { it.deleteRecursively() } }
    }

    fun share(message: String, stream: Uri?): Boolean {
        if (running || saving || pendingLink != null || awaitingPlayback || voices.isNotEmpty() ||
            VoiceRecorderService.state.value.isRecording) return false
        text = VideoLink.parse(message)?.url.orEmpty()
        source = stream?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT }
        error = if (text.isBlank() && source == null) R.string.video_invalid_link else 0
        open = true
        return true
    }

    fun download(id: String) {
        viewModelScope.launch { app.modelManager.downloadPack(id) }
    }

    fun select(uri: Uri) {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT) return
        source = uri
        open = true
        val available = app.modelManager.packs.value.filter { it.isDownloaded }.map { it.id }
        if (ModelDownloadManager.PACK_SPEAKERS in available && (!separate || ModelDownloadManager.PACK_VOCALS in available)) run()
    }

    fun captured(file: File) {
        open = true
        awaitingPlayback = false
        pendingLink = null
        source = null
        run(file)
    }

    fun run(recording: File? = null) {
        if (running || saving || voices.isNotEmpty() || (recording == null && source == null)) return
        val dir = File(app.cacheDir, "speaker-imports/${UUID.randomUUID()}")
        if (!dir.mkdirs() || (recording != null && !recording.renameTo(File(dir, "playback.pcm")))) {
            recording?.delete()
            dir.delete()
            error = R.string.video_error
            return
        }
        folder = dir
        error = 0
        done = 0
        total = 0
        preparing = false
        running = true
        val results = mutableListOf<VideoVoice>()
        val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
            if (dir != folder || !running) return@Handler true
            val data = msg.data
            when (msg.what) {
                VideoSpeakerService.UPDATE -> {
                    done = data.getLong("done")
                    total = data.getLong("total")
                    preparing = data.getBoolean("preparing")
                }
                VideoSpeakerService.CLIP -> {
                    val name = app.getString(R.string.video_speaker, results.size + 1)
                    val clean = data.getString("clean").orEmpty()
                    val profile = VoiceProfileEntity(
                        id = "v_${UUID.randomUUID()}", customName = name, gender = data.getString("gender") ?: "NEUTRAL",
                        f0MedianHz = data.getFloat("pitch"), sourceType = "IMPORT",
                        dirPath = File(clean).parent.orEmpty(), cleanWavPath = clean,
                        rawWavPath = data.getString("raw").orEmpty(), refText = data.getString("text").orEmpty(),
                        durationSec = data.getFloat("duration")
                    )
                    results += VideoVoice(profile, data.getFloat("speech"), name)
                }
                VideoSpeakerService.FINISHED -> {
                    if (results.isEmpty()) fail(R.string.video_no_speech)
                    else {
                        disconnect()
                        voices = results.toList()
                        source = null
                    }
                }
                VideoSpeakerService.FAILED -> fail(R.string.video_error)
            }
            true
        })
        val request = Message.obtain(null, VideoSpeakerService.RUN).apply {
            replyTo = replies
            data = Bundle().apply {
                putString("session", dir.name)
                putString("uri", source?.toString())
                putBoolean("vocals", separate)
            }
        }
        val client = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                if (folder == dir && running) runCatching { Messenger(service).send(request) }
                    .onFailure { fail(R.string.video_error) }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                if (folder == dir && running) fail(R.string.video_error)
            }
            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
        }
        connection = client
        if (!runCatching {
            app.bindService(Intent(app, VideoSpeakerService::class.java), client, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)) fail(R.string.video_error)
    }

    private fun disconnect() {
        running = false
        connection?.let { runCatching { app.unbindService(it) } }
        connection = null
    }

    private fun fail(message: Int) {
        disconnect()
        folder?.deleteRecursively()
        folder = null
        error = message
    }

    fun rename(id: String, name: String) {
        if (!saving) voices = voices.map { if (it.profile.id == id && !it.saved) it.copy(name = name.take(80)) else it }
    }

    fun save(id: String? = null) {
        if (saving) return
        val selected = voices.filter { !it.saved && (id == null || id == it.profile.id) }
        if (selected.isEmpty()) return
        saving = true
        error = 0
        viewModelScope.launch {
            try {
                app.repository.saveVideoVoices(selected.map {
                    it.profile.copy(customName = it.name.trim().ifEmpty { it.profile.customName })
                })
                voices = voices.map { if (it in selected) it.copy(saved = true, name = it.name.trim().ifEmpty { it.profile.customName }) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = R.string.video_save_error
            } finally {
                saving = false
            }
        }
    }

    fun close() {
        if (saving) return
        fail(0)
        voices = emptyList()
        source = null
        text = ""
        separate = false
        open = false
        pendingLink = null
        awaitingPlayback = false
    }

    override fun onCleared() {
        disconnect()
        folder?.deleteRecursively()
    }
}
