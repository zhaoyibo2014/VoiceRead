package com.voiceread.book

/**
 * 端侧听书短句切分 + 10 语种自动轻量检测（匹配 Qwen3-TTS-0.6B 语言码）。
 */
object SentenceSplitter {
    private val SPLIT_REGEX = Regex("""(?<=[。！？!?;；\.\?])\s*""")
    private val CJK_REGEX = Regex("""[\u4E00-\u9FFF]""")
    private val KANA_REGEX = Regex("""[\u3040-\u30FF]""")
    private val HANGUL_REGEX = Regex("""[\uAC00-\uD7AF]""")
    private val CYRILLIC_REGEX = Regex("""[\u0400-\u04FF]""")
    private val ITALIAN_CUES = Regex("""\b(grazie|buona|che|per|un|sono|non|con|alla|della|sei|vita|montagna|infinito)\b""", RegexOption.IGNORE_CASE)
    private val FRENCH_CUES = Regex("""\b(bonjour|merci|avec|dans|pour|est|une|les|des|vous|nous)\b""", RegexOption.IGNORE_CASE)
    private val SPANISH_CUES = Regex("""\b(hola|gracias|para|pero|como|está|una|los|las|por)\b""", RegexOption.IGNORE_CASE)
    private val GERMAN_CUES = Regex("""\b(und|der|die|das|ich|nicht|mit|ein|eine|ist)\b""", RegexOption.IGNORE_CASE)

    fun splitForTts(text: String, maxChars: Int = 72): List<String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.length <= maxChars) return listOf(cleaned)

        val rawSentences = cleaned.split(SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
        val result = ArrayList<String>(rawSentences.size)
        var buf = StringBuilder()

        for (sent in rawSentences) {
            if (sent.length > maxChars) {
                if (buf.isNotEmpty()) {
                    result.add(buf.toString())
                    buf = StringBuilder()
                }
                // 超长句再按逗号二级切分，压低端侧内存峰值
                val subParts = sent.split(Regex("""(?<=[，,、：:])\s*""")).filter { it.isNotBlank() }
                var subBuf = StringBuilder()
                for (sub in subParts) {
                    if (subBuf.length + sub.length <= maxChars) {
                        subBuf.append(sub)
                    } else {
                        if (subBuf.isNotEmpty()) result.add(subBuf.toString())
                        subBuf = StringBuilder(sub)
                    }
                }
                if (subBuf.isNotEmpty()) result.add(subBuf.toString())
            } else if (buf.length + sent.length <= maxChars) {
                if (buf.isNotEmpty() && sent.first().code < 128) buf.append(' ')
                buf.append(sent)
            } else {
                if (buf.isNotEmpty()) result.add(buf.toString())
                buf = StringBuilder(sent)
            }
        }
        if (buf.isNotEmpty()) result.add(buf.toString())
        return result
    }

    fun detectLanguageCode(text: String): String {
        if (KANA_REGEX.containsMatchIn(text)) return "japanese"
        if (HANGUL_REGEX.containsMatchIn(text)) return "korean"
        if (CYRILLIC_REGEX.containsMatchIn(text)) return "russian"
        val cjkCount = CJK_REGEX.findAll(text).count()
        if (cjkCount >= 2 || (text.isNotEmpty() && cjkCount * 3 >= text.length)) return "chinese"
        if (ITALIAN_CUES.findAll(text).count() >= 2) return "italian"
        if (FRENCH_CUES.findAll(text).count() >= 2) return "french"
        if (SPANISH_CUES.findAll(text).count() >= 2) return "spanish"
        if (GERMAN_CUES.findAll(text).count() >= 2) return "german"
        return "english"
    }

    /** 基于前期实测的防自回归退化硬上限（12Hz 码率） */
    fun estimateMaxTokens(text: String): Int {
        val cjk = CJK_REGEX.findAll(text).count()
        val other = (text.length - cjk).coerceAtLeast(0)
        val estSec = cjk / 3.5 + other / 12.0
        val maxSec = (estSec * 2.5 + 3.0).coerceIn(10.0, 35.0)
        return (maxSec * 12.0).toInt()
    }
}
