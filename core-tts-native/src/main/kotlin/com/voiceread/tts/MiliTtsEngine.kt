package com.voiceread.tts

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest

/** These IDs are stored in character assignments and chapter cache keys. */
enum class MiliVoice(val sid: Int, val key: String) {
    LINXI(0, "linxi"), SUQING(1, "suqing"), LUCHUAN(2, "luchuan");

    val id = "mili_$key"
    internal val filename = "mili-tts-zh-$key-q8_0.gguf"

    companion object {
        const val VERSION = "v0.2.0-q8-yomi4-1"
        fun fromId(id: String?) = entries.firstOrNull { it.id == id }
    }
}

private object MiliNative {
    init { System.loadLibrary("voiceread_mili") }
    external fun open(voice: String, yomi: String): Long
    external fun synthesize(handle: Long, text: ByteArray, speed: Float): FloatArray
    external fun close(handle: Long)
}

/** Owned by :tts. Synchronization prevents release while Rust is using a voice. */
internal class MiliTtsEngine private constructor() : AutoCloseable {
    private val handles = LongArray(MiliVoice.entries.size)

    companion object {
        const val SAMPLE_RATE = 24000
        private const val YOMI = "mili-yomi-zh-q4_1.gguf"

        fun load(context: Context): MiliTtsEngine {
            val dir = File(context.noBackupFilesDir, "mili/${MiliVoice.VERSION}").apply { mkdirs() }
            val hashes = context.assets.open("mili/models.sha256").bufferedReader().useLines { lines ->
                lines.associate { it.substringAfter("  ") to it.substringBefore("  ") }
            }
            fun prepare(name: String): String {
                val target = File(dir, name)
                val hash = hashes.getValue(name)
                if (target.isFile && digest(target) == hash) return target.absolutePath
                val tmp = File.createTempFile("model", ".part", dir)
                try {
                    context.assets.open("mili/$name").use { src -> tmp.outputStream().use { src.copyTo(it) } }
                    check(digest(tmp) == hash && tmp.renameTo(target)) { "Mili asset error: $name" }
                } finally {
                    tmp.delete()
                }
                return target.absolutePath
            }

            val engine = MiliTtsEngine()
            try {
                val yomi = prepare(YOMI)
                for (voice in MiliVoice.entries) {
                    engine.handles[voice.sid] = MiliNative.open(prepare(voice.filename), yomi)
                }
                return engine
            } catch (t: Throwable) {
                engine.close()
                throw t
            }
        }

        private fun digest(file: File): String {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val length = input.read(buf)
                    if (length < 0) break
                    hash.update(buf, 0, length)
                }
            }
            return hash.digest().joinToString("") { "%02x".format(it) }
        }
    }

    @Synchronized
    fun synthesize(text: String, speed: Float, sid: Int): FloatArray {
        val handle = handles.getOrNull(sid) ?: error("Invalid Mili voice $sid")
        check(handle != 0L) { "Mili engine released" }
        val start = System.nanoTime()
        val pcm = MiliNative.synthesize(handle, text.replace('\u0000', ' ').toByteArray(), speed)
        Log.d("VoiceReadMili", "sid=$sid samples=${pcm.size} ms=${(System.nanoTime() - start) / 1_000_000}")
        // Keep a beat for punctuation-only lines so they are also cacheable.
        return if (pcm.isEmpty()) FloatArray(SAMPLE_RATE / 4) else pcm
    }

    @Synchronized
    override fun close() {
        for (index in handles.indices) {
            if (handles[index] != 0L) MiliNative.close(handles[index])
            handles[index] = 0
        }
    }
}
