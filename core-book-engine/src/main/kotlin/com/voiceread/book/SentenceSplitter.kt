package com.voiceread.book

/**
 * 带自然停顿元数据的有声书合成短句单元。
 */
data class SplitChunk(
    val text: String,
    val pauseAfterMs: Int
)

/**
 * 端侧听书短句切分 + 标点分级停顿 + 10 语种自动轻量检测。
 */
object SentenceSplitter {
    const val MAX_CHARS_CUSTOM_VITS = 58
    const val MAX_CHARS_QWEN = 60

    const val PAUSE_COMMA_MS = 120
    const val PAUSE_PERIOD_MS = 300
    const val PAUSE_ELLIPSIS_OR_DASH_MS = 380
    const val PAUSE_SHORT_PARAGRAPH_MS = 320
    const val PAUSE_PARAGRAPH_OR_QUOTE_MS = 480
    const val PAUSE_CHAPTER_TITLE_MS = 720

    private val SPLIT_REGEX = Regex("""(?<=[。！？!?;；\.\?])\s*""")
    private val SUB_SPLIT_REGEX = Regex("""(?<=[，,、：:；;…—])\s*""")
    private val CHAPTER_HEADING_REGEX = Regex("""^\s*第[零一二三四五六七八九十百千万两0-9]{1,8}[章节回卷节集部幕].*$""")

    private val CJK_REGEX = Regex("""[\u4E00-\u9FFF]""")
    private val KANA_REGEX = Regex("""[\u3040-\u30FF]""")
    private val HANGUL_REGEX = Regex("""[\uAC00-\uD7AF]""")
    private val CYRILLIC_REGEX = Regex("""[\u0400-\u04FF]""")
    private val ITALIAN_CUES = Regex("""\b(grazie|buona|che|per|un|sono|non|con|alla|della|sei|vita|montagna|infinito)\b""", RegexOption.IGNORE_CASE)
    private val FRENCH_CUES = Regex("""\b(bonjour|merci|avec|dans|pour|est|une|les|des|vous|nous)\b""", RegexOption.IGNORE_CASE)
    private val SPANISH_CUES = Regex("""\b(hola|gracias|para|pero|como|está|una|los|las|por)\b""", RegexOption.IGNORE_CASE)
    private val GERMAN_CUES = Regex("""\b(und|der|die|das|ich|nicht|mit|ein|eine|ist)\b""", RegexOption.IGNORE_CASE)

    fun isChapterHeading(text: String): Boolean {
        val t = text.trim()
        return t.length <= 42 && CHAPTER_HEADING_REGEX.matches(t)
    }

    /**
     * 按原始末尾标点与段落/对话边界计算自然有声书停顿时长（毫秒）。
     */
    fun estimatePauseAfterMs(
        rawText: String,
        isParagraphEnd: Boolean = false,
        isDialogueEnd: Boolean = false
    ): Int {
        val t = rawText.trim()
        if (t.isEmpty()) return 0
        if (isChapterHeading(t)) return PAUSE_CHAPTER_TITLE_MS
        if (isParagraphEnd || isDialogueEnd) {
            return if (t.length <= 8 && !isDialogueEnd) PAUSE_SHORT_PARAGRAPH_MS else PAUSE_PARAGRAPH_OR_QUOTE_MS
        }
        if (t.endsWith("”") || t.endsWith("」") || t.endsWith("』")) return PAUSE_PARAGRAPH_OR_QUOTE_MS
        if (t.endsWith("……") || t.endsWith("...") || t.endsWith("…") || t.endsWith("——") || t.endsWith("—")) {
            return PAUSE_ELLIPSIS_OR_DASH_MS
        }
        return when (t.last()) {
            '。', '！', '？', '!', '?', '.' -> PAUSE_PERIOD_MS
            '，', ',', '、', '；', ';', '：', ':' -> PAUSE_COMMA_MS
            else -> 180
        }
    }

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
                // 超长句再按逗号/分号/冒号二级切分，压低端侧内存峰值
                val subParts = sent.split(SUB_SPLIT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }
                var subBuf = StringBuilder()
                for (sub in subParts) {
                    if (sub.length > maxChars) {
                        if (subBuf.isNotEmpty()) {
                            result.add(subBuf.toString())
                            subBuf = StringBuilder()
                        }
                        var pos = 0
                        while (pos < sub.length) {
                            val end = minOf(pos + maxChars, sub.length)
                            result.add(sub.substring(pos, end))
                            pos = end
                        }
                    } else if (subBuf.length + sub.length <= maxChars) {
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

    /**
     * 专为单阶段 VITS（34 字短句稳态窗口）切分并规整中文文本，附带标点分级静音停顿时长。
     */
    fun splitForCustomVitsWithPauses(
        text: String,
        maxChars: Int = MAX_CHARS_CUSTOM_VITS,
        isParagraphEnd: Boolean = false,
        isDialogueEnd: Boolean = false
    ): List<SplitChunk> {
        val rawSegments = splitForTts(text, maxChars)
        if (rawSegments.isEmpty()) return emptyList()

        val out = ArrayList<SplitChunk>(rawSegments.size)
        for (i in rawSegments.indices) {
            val rawSeg = rawSegments[i]
            val isLast = (i == rawSegments.lastIndex)
            val pauseMs = estimatePauseAfterMs(
                rawText = rawSeg,
                isParagraphEnd = isLast && isParagraphEnd,
                isDialogueEnd = isLast && isDialogueEnd
            )
            val normalized = ChineseTextNormalizer.normalizeForTts(rawSeg)
            if (normalized.isEmpty()) continue

            if (normalized.length <= maxChars) {
                out.add(SplitChunk(normalized, pauseMs))
            } else {
                // 数字转汉字后若略超上限，再执行一次短句安全切分
                val expanded = splitForTts(normalized, maxChars)
                for (j in expanded.indices) {
                    val part = expanded[j]
                    val partPause = if (j == expanded.lastIndex) pauseMs else PAUSE_COMMA_MS
                    out.add(SplitChunk(part, partPause))
                }
            }
        }
        return out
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
