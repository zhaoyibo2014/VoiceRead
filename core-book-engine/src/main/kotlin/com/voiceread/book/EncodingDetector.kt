package com.voiceread.book

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 纯本地流式编码探测器，专为中文网文 TXT 定制（精准识别 UTF-8 / UTF-8-BOM / GB18030 / UTF-16）。
 */
object EncodingDetector {
    fun detect(file: File, sampleSize: Int = 65536): Charset {
        val len = minOf(file.length(), sampleSize.toLong()).toInt().coerceAtLeast(0)
        if (len == 0) return Charsets.UTF_8
        val bytes = ByteArray(len)
        RandomAccessFile(file, "r").use { raf ->
            raf.readFully(bytes)
        }
        // 1. BOM 检测
        if (len >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return Charsets.UTF_8
        }
        if (len >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return Charsets.UTF_16LE
        }
        if (len >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return Charsets.UTF_16BE
        }
        // 2. 严格 UTF-8 解码校验（截断末尾不完整多字节边界避免误判）
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            val result = utf8Decoder.decode(ByteBuffer.wrap(bytes), CharBuffer.allocate(len), file.length() == len.toLong())
            if (result.isError) result.throwException()
            Charsets.UTF_8
        } catch (_: Exception) {
            runCatching { Charset.forName("GB18030") }.getOrElse { Charset.forName("GBK") }
        }
    }
}
