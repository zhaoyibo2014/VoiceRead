package com.voiceread.app.service

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.*
import com.voiceread.app.VoiceReadApp
import com.voiceread.purify.MediaAudioExtractor
import com.voiceread.purify.VideoSpeakerPipeline
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/** A bound worker keeps decoder buffers and neural networks out of the reader process.
 * Only short metadata messages cross Binder, even for several hours of speech. */
class VideoSpeakerService : Service() {
    companion object {
        const val RUN = 1
        const val UPDATE = 2
        const val CLIP = 3
        const val FINISHED = 4
        const val FAILED = 5
    }

    private var worker: Thread? = null
    private val requests = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.what == RUN && worker == null) {
            val destination = msg.replyTo
            val args = msg.data
            worker = thread(name = "VideoSpeakers") {
                runCatching { process(args, destination) }.onFailure {
                    runCatching { destination.send(Message.obtain(null, FAILED)) }
                }
            }
        }
        true
    })
    override fun onBind(intent: Intent) = requests.binder

    private fun process(args: Bundle, destination: Messenger) {
        fun send(code: Int, contents: Bundle.() -> Unit = {}) {
            destination.send(Message.obtain(null, code).apply { data = Bundle().apply(contents) })
        }
        val id = requireNotNull(args.getString("session"))
        require(id.matches(Regex("[0-9a-f-]{36}")))
        val root = File(cacheDir, "speaker-imports/$id")
        val uri = args.getString("uri")?.let(Uri::parse)
        val manager = (application as VoiceReadApp).modelManager
        val paths = manager.speakerModels(args.getBoolean("vocals"))
        VideoSpeakerPipeline.extract(root, paths,
            decode = { feed ->
                if (uri != null) MediaAudioExtractor.stream(this, uri, feed)
                else {
                    val raw = File(root, "playback.pcm")
                    val duration = raw.length() * 1000000L / 32000
                    raw.inputStream().buffered().use { source ->
                        val bytes = ByteBuffer.allocate(32000).order(ByteOrder.LITTLE_ENDIAN)
                        while (true) {
                            val size = source.read(bytes.array())
                            if (size < 0) break
                            val pcm = bytes.asShortBuffer()
                            feed(FloatArray(size / 2) { pcm.get() / 32768f }, 16000, duration)
                        }
                    }
                    raw.delete()
                }
            },
            progress = { done, total, preparing ->
                send(UPDATE) {
                    putLong("done", done)
                    putLong("total", total)
                    putBoolean("preparing", preparing)
                }
            },
            result = { sample, seconds ->
                send(CLIP) {
                    putString("clean", sample.cleanRefWav24kPath)
                    putString("raw", sample.rawPreviewWav24kPath)
                    putString("text", sample.refText)
                    putString("gender", sample.detectedGender.code)
                    putFloat("pitch", sample.f0MedianHz)
                    putFloat("duration", sample.durationSec)
                    putFloat("speech", seconds)
                }
            }
        )
        send(FINISHED)
    }

    override fun onDestroy() {
        super.onDestroy()
        // This service is the sole component in :speakers. Native inference may be
        // running; unbinding cancels it even while MediaCodec/JNI is blocked.
        if (android.app.Application.getProcessName() == "$packageName:speakers") {
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}
