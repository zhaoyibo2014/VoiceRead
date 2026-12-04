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
    val lang: String,
    val modelVersion: String = "v1",
    val speedBucket: String = "1.00",
    val speakerId: Int = 0
)

data class CachedLineAudio(
    val pcm: FloatArray,
    val sampleRate: Int
)

/**
 * 本地章节有声音频缓存管理器（原生采样率 24kHz / 44.1kHz 单声道 16-bit PCM WAV，原子落盘 + 600MB LRU 自动淘汰）：
 *  - 存放于 files/audio_cache/，覆盖安装自动保留；
 *  - 缓存键隔离「书籍 + 章节 + 引擎档位 + 模型版本 + 语速档位 + 角色声线 + 文本语种」，切模型、升级权重或改语速绝不串音；
 *  - 读写自动保留原生 WAV 采样率头，定制 VITS 44.1kHz 全链路零重采样损毁；
 *  - 命中缓存毫秒级直读播放（0% TTS CPU / 0 内存），未命中边播边自动缓存。
 */
class ChapterAudioCacheManager(val cacheRoot: File) {
    constructor(context: Context) : this(File(context.filesDir, "audio_cache").apply { mkdirs() })

    companion object {
        private const val TAG = "VoiceReadAudioCache"
        const val DEFAULT_SAMPLE_RATE = 24000
        const val SAMPLE_RATE = DEFAULT_SAMPLE_RATE
        private const val MAX_CACHE_BYTES = 600L * 1024L * 1024L
        private const val EVICT_TARGET_BYTES = 510L * 1024L * 1024L

        fun formatSpeedBucket(speed: Float): String = String.format(java.util.Locale.US, "%.2f", speed)
    }

    init {
        cacheRoot.mkdirs()
    }

    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    @Volatile
    private var writesSinceLruCheck = 0

    fun fileFor(key: LineAudioKey): File {
        val bookDir = File(cacheRoot, sha1Short(key.bookId, 12))
        val chDir = File(bookDir, "ch_${key.chapterIndex}")
        val profileDir = File(chDir, "${key.tierTag}_${sha1Short(key.voiceId, 10)}")
        val hash = sha1Short(
            "${key.lang}|${key.modelVersion}|sid${key.speakerId}|${key.speedBucket}|${key.text}",
            12
        )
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

    fun readLineAudio(key: LineAudioKey): CachedLineAudio? {
        val f = fileFor(key)
        if (!f.isFile || f.length() <= 44L) return null
        return runCatching {
            val now = System.currentTimeMillis()
            if (now - f.lastModified() > 60_000L) {
                f.setLastModified(now)
            }
            val bytes = BufferedInputStream(FileInputStream(f)).use { it.readBytes() }
            if (bytes.size <= 44) return null
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

            var sampleRate = DEFAULT_SAMPLE_RATE
            var dataOff = 44
            var dataLen = bytes.size - 44

            // 标准 RIFF/WAVE 解析，提取真实采样率与 data 块偏移
            if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte()
            ) {
                var pos = 12
                while (pos + 8 <= bytes.size) {
                    val id = String(bytes, pos, 4, Charsets.US_ASCII)
                    val sz = bb.getInt(pos + 4).coerceAtLeast(0)
                    val body = pos + 8
                    if (id == "fmt " && body + 16 <= bytes.size) {
                        val parsedSr = bb.getInt(body + 4)
                        if (parsedSr in 8000..96000) {
                            sampleRate = parsedSr
                        }
                    } else if (id == "data") {
                        dataOff = body
                        dataLen = minOf(sz, bytes.size - body).coerceAtLeast(0)
                        break
                    }
                    pos = body + sz + (sz and 1)
                }
            }

            val sampleCount = dataLen / 2
            if (sampleCount <= 0) return null
            val out = FloatArray(sampleCount)
            var p = dataOff
            for (i in 0 until sampleCount) {
                val lo = bytes[p].toInt() and 0xFF
                val hi = bytes[p + 1].toInt()
                val s = ((hi shl 8) or lo).toShort()
                out[i] = s / 32768f
                p += 2
            }
            CachedLineAudio(pcm = out, sampleRate = sampleRate)
        }.getOrNull()
    }

    fun readLinePcm(key: LineAudioKey): FloatArray? = readLineAudio(key)?.pcm

    fun writeLinePcm(key: LineAudioKey, pcm: FloatArray, sampleRate: Int = DEFAULT_SAMPLE_RATE) {
        if (pcm.isEmpty()) return
        val safeSr = sampleRate.takeIf { it in 8000..96000 } ?: DEFAULT_SAMPLE_RATE
        val dst = fileFor(key)
        dst.parentFile?.mkdirs()
        val tmp = File(dst.parentFile, dst.name + ".tmp")
        try {
            val dataBytes = pcm.size * 2
            val header = buildWavHeader16Mono(dataBytes, safeSr)
            val payload = ByteArray(dataBytes)
            var p = 0
            for (v in pcm) {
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
            runCatching { Log.w(TAG, "writeLinePcm failed: ${t.message}") }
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
            runCatching { Log.i(TAG, "LRU evicted $removed cached audio lines, remaining=${total / (1024 * 1024)} MB") }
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
