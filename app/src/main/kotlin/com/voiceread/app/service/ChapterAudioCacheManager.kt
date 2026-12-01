package com.voiceread.app.service

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class LineAudioKey(
    val bookId: String,
    val chapterIndex: Int,
    val tierTag: String,
    val voiceId: String,
    val lineOrder: Int,
    val text: String,
    val lang: String
)

/**
 * 本地章节有声音频缓存管理器（24kHz 单声道 16-bit PCM WAV，原子落盘 + 600MB LRU 自动淘汰）：
 *  - 存放于 files/audio_cache/，覆盖安装自动保留；
 *  - 缓存键隔离「书籍 + 章节 + 引擎档位 + 角色声线 + 文本语种」，切引擎或换配音绝不串音；
 *  - 命中缓存毫秒级直读播放（0% TTS CPU / 0 内存），未命中边播边自动缓存；
 *  - 支撑「缓存本章」后台整章离线预合成。
 */
class ChapterAudioCacheManager(context: Context) {
    companion object {
        private const val TAG = "VoiceReadAudioCache"
        const val SAMPLE_RATE = 24000
        private const val MAX_CACHE_BYTES = 600L * 1024L * 1024L
        private const val EVICT_TARGET_BYTES = 510L * 1024L * 1024L
    }

    val cacheRoot = File(context.filesDir, "audio_cache").apply { mkdirs() }

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Volatile
    private var writesSinceLruCheck = 0

    fun fileFor(key: LineAudioKey): File {
        val bookDir = File(cacheRoot, sha1Short(key.bookId, 12))
        val chDir = File(bookDir, "ch_${key.chapterIndex}")
        val profileDir = File(chDir, "${key.tierTag}_${sha1Short(key.voiceId, 10)}")
        val hash = sha1Short("${key.lang}|${key.text}", 10)
        return File(profileDir, "L${key.lineOrder}_$hash.wav")
    }

    fun isCached(key: LineAudioKey): Boolean {
        val f = fileFor(key)
        return f.isFile && f.length() > 44L
    }

    fun countCached(keys: List<LineAudioKey>): Int {
        var count = 0
        for (k in keys) {
            if (isCached(k)) count++
        }
        return count
    }

    fun readLinePcm(key: LineAudioKey): FloatArray? {
        val f = fileFor(key)
        if (!f.isFile || f.length() <= 44L) return null
        return runCatching {
            val now = System.currentTimeMillis()
            if (now - f.lastModified() > 60_000L) {
                f.setLastModified(now)
            }
            val bytes = BufferedInputStream(FileInputStream(f)).use { it.readBytes() }
            if (bytes.size <= 44) return null
            val dataLen = bytes.size - 44
            val sampleCount = dataLen / 2
            val out = FloatArray(sampleCount)
            var p = 44
            for (i in 0 until sampleCount) {
                val lo = bytes[p].toInt() and 0xFF
                val hi = bytes[p + 1].toInt()
                val s = ((hi shl 8) or lo).toShort()
                out[i] = s / 32768f
                p += 2
            }
            out
        }.getOrNull()
    }

    fun writeLinePcm(key: LineAudioKey, pcm24k: FloatArray) {
        if (pcm24k.isEmpty()) return
        val dst = fileFor(key)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        try {
            val dataBytes = pcm24k.size * 2
            val header = buildWavHeader16Mono(dataBytes, SAMPLE_RATE)
            val payload = ByteArray(dataBytes)
            var p = 0
            for (v in pcm24k) {
                val clamped = v.coerceIn(-1f, 1f)
                val s = (clamped * 32767f).toInt().coerceIn(-32768, 32767)
                payload[p] = (s and 0xFF).toByte()
                payload[p + 1] = ((s shr 8) and 0xFF).toByte()
                p += 2
            }
            BufferedOutputStream(FileOutputStream(tmp)).use { bos ->
                bos.write(header)
                bos.write(payload)
                bos.flush()
            }
            if (dst.exists()) dst.delete()
            if (!tmp.renameTo(dst)) {
                tmp.delete()
                return
            }
            _revision.value = _revision.value + 1
            writesSinceLruCheck++
            if (writesSinceLruCheck >= 16) {
                writesSinceLruCheck = 0
                evictLruIfNeeded()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeLinePcm failed: ${t.message}")
            runCatching { tmp.delete() }
        }
    }

    fun totalCacheBytes(): Long {
        if (!cacheRoot.exists()) return 0L
        var total = 0L
        cacheRoot.walkTopDown().forEach { f ->
            if (f.isFile && f.name.endsWith(".wav")) {
                total += f.length()
            }
        }
        return total
    }

    fun clearAllCache() {
        runCatching {
            cacheRoot.deleteRecursively()
            cacheRoot.mkdirs()
        }
        _revision.value = _revision.value + 1
    }

    private fun evictLruIfNeeded() {
        runCatching {
            val files = ArrayList<File>()
            var total = 0L
            cacheRoot.walkTopDown().forEach { f ->
                if (f.isFile) {
                    if (f.name.endsWith(".tmp")) {
                        f.delete()
                    } else if (f.name.endsWith(".wav")) {
                        files.add(f)
                        total += f.length()
                    }
                }
            }
            if (total <= MAX_CACHE_BYTES) return
            files.sortBy { it.lastModified() }
            var removed = 0
            for (f in files) {
                if (total <= EVICT_TARGET_BYTES) break
                val len = f.length()
                if (f.delete()) {
                    total -= len
                    removed++
                }
            }
            Log.i(TAG, "LRU evicted $removed cached audio lines, remaining=${total / (1024 * 1024)} MB")
        }
    }

    private fun buildWavHeader16Mono(dataSize: Int, sampleRate: Int): ByteArray {
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataSize)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(1) // PCM
        bb.putShort(1) // Mono
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * 2)
        bb.putShort(2)
        bb.putShort(16)
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataSize)
        return bb.array()
    }

    private fun sha1Short(input: String, hexLen: Int): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(hexLen)
        for (b in digest) {
            sb.append(String.format("%02x", b))
            if (sb.length >= hexLen) break
        }
        return sb.substring(0, minOf(hexLen, sb.length))
    }
}
