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
        // 拉丁字母文本（英文等）走独立的整句切分 / Latin-script prose is split by its own rules (see splitLatin).
        if (isMostlyLatin(cleaned)) return splitLatin(cleaned, maxChars * LATIN_LENGTH_FACTOR)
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
        // 这些线索词与英文常用词重叠（"die"、"per"、"non"、"las"），因此其他语种需同时满足：
        // 命中 2 个以上线索词，且多于英文线索词。
        // The cue lists share words with English, so another language only wins when it has two cues
        // AND more cues than English has.
        val english = ENGLISH_CUES.findAll(text).count()
        val candidates = listOf(
            "italian" to ITALIAN_CUES.findAll(text).count(),
            "french" to FRENCH_CUES.findAll(text).count(),
            "spanish" to SPANISH_CUES.findAll(text).count(),
            "german" to GERMAN_CUES.findAll(text).count()
        )
        val best = candidates.maxByOrNull { it.second }
        if (best != null && best.second >= 2 && best.second > english) return best.first
        return "english"
    }

    // ---------------------------------------------------------------------------------------
    // 拉丁字母文本切分 / Latin-script splitting
    // ---------------------------------------------------------------------------------------

    /**
     * 原有上限按汉字计数；英文朗读每秒字符数约为中文的三倍，因此同样时长的音频给拉丁文本三倍字符预算。
     * The limits are counted in Chinese characters. Spoken English runs at roughly three times as
     * many characters per second, so Latin text gets three times the budget for the same audio length.
     */
    const val LATIN_LENGTH_FACTOR = 3

    private val ENGLISH_CUES = Regex(
        """\b(the|and|of|to|was|is|in|it|that|he|she|you|his|her|with|for|had|not|said|but|at|on|as|they|were|have|this|from|what|there)\b""",
        RegexOption.IGNORE_CASE
    )

    /** Abbreviations whose full stop does not end a sentence. Compared in lower case, without the stop. */
    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "st", "jr", "sr", "prof", "rev", "hon", "gen", "col", "capt", "lt",
        "sgt", "cpl", "maj", "cmdr", "gov", "sen", "rep", "pres", "supt", "messrs", "mme", "mlle",
        "vs", "etc", "no", "vol", "fig", "ch", "pp", "ed", "eds", "est", "approx", "inc", "ltd", "co",
        "corp", "dept", "ave", "blvd", "rd", "mt", "ft", "e.g", "i.e", "a.m", "p.m", "cf", "viz"
    )

    private val CLOSERS = setOf('"', '\'', '”', '’', ')', ']', '»')

    fun isMostlyLatin(text: String): Boolean {
        var latin = 0
        var cjk = 0
        for (ch in text) {
            val c = ch.code
            when {
                c in 0x41..0x5A || c in 0x61..0x7A || c in 0xC0..0x24F -> latin++
                c in 0x3040..0x30FF || c in 0x3400..0x9FFF || c in 0xAC00..0xD7AF -> cjk++
            }
        }
        return latin > 0 && latin >= cjk * 4
    }

    /**
     * Splits Latin-script prose into sentences. A full stop ends a sentence only when it is
     * followed by white space, and not when it belongs to an abbreviation ("Mr."), an initial
     * ("J."), a number ("3.5") or an ellipsis in the middle of a sentence.
     */
    fun latinSentences(text: String): List<String> {
        val out = ArrayList<String>()
        val n = text.length
        var start = 0
        var i = 0
        while (i < n) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?' || ch == '…') {
                // swallow runs such as "?!" or "..." and any closing quotes or brackets
                var j = i + 1
                while (j < n && (text[j] == '.' || text[j] == '!' || text[j] == '?' || text[j] == '…')) j++
                while (j < n && text[j] in CLOSERS) j++
                val atEnd = j >= n
                val followedBySpace = !atEnd && text[j].isWhitespace()
                if (atEnd || followedBySpace) {
                    var k = j
                    while (k < n && text[k].isWhitespace()) k++
                    val next = if (k < n) text[k] else ' '
                    var boundary = true
                    if (ch == '.' && j == i + 1) {
                        // single full stop: check the word before it
                        var w = i
                        while (w > start && (text[w - 1].isLetterOrDigit() || text[w - 1] == '.')) w--
                        val word = text.substring(w, i).lowercase()
                        if (word in ABBREVIATIONS) boundary = false
                        if (word.length == 1 && word[0].isLetter() && word != "i" && word != "a") boundary = false
                    }
                    // an ellipsis or dash-like pause followed by a lower-case word continues the sentence
                    if (boundary && k < n && next.isLowerCase()) boundary = false
                    if (boundary) {
                        val sentence = text.substring(start, j).trim()
                        if (sentence.isNotEmpty()) out.add(sentence)
                        start = k
                        i = k
                        continue
                    }
                }
                i = j
                continue
            }
            i++
        }
        val tail = text.substring(start.coerceAtMost(n)).trim()
        if (tail.isNotEmpty()) out.add(tail)
        return out
    }

    private val LATIN_CLAUSE_BREAK = Regex("""(?<=[,;:—–])\s+|\s+(?=[—–(])""")

    /**
     * Packs whole sentences into segments of at most [maxChars]. A sentence that is too long on
     * its own is broken at clause punctuation, and only as a last resort between words. Words are
     * never cut and pieces are always joined with a space.
     */
    fun splitLatin(text: String, maxChars: Int): List<String> {
        val cleaned = text.replace(Regex("""\s+"""), " ").trim()
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.length <= maxChars) return listOf(cleaned)

        val pieces = ArrayList<String>()
        for (sentence in latinSentences(cleaned)) {
            if (sentence.length <= maxChars) {
                pieces.add(sentence)
                continue
            }
            val clauseBuf = StringBuilder()
            for (clause in sentence.split(LATIN_CLAUSE_BREAK).map { it.trim() }.filter { it.isNotEmpty() }) {
                if (clause.length > maxChars) {
                    if (clauseBuf.isNotEmpty()) {
                        pieces.add(clauseBuf.toString())
                        clauseBuf.setLength(0)
                    }
                    val wordBuf = StringBuilder()
                    for (word in clause.split(' ')) {
                        if (wordBuf.isNotEmpty() && wordBuf.length + 1 + word.length > maxChars) {
                            pieces.add(wordBuf.toString())
                            wordBuf.setLength(0)
                        }
                        if (wordBuf.isNotEmpty()) wordBuf.append(' ')
                        wordBuf.append(word)
                    }
                    if (wordBuf.isNotEmpty()) pieces.add(wordBuf.toString())
                } else if (clauseBuf.isEmpty()) {
                    clauseBuf.append(clause)
                } else if (clauseBuf.length + 1 + clause.length <= maxChars) {
                    clauseBuf.append(' ').append(clause)
                } else {
                    pieces.add(clauseBuf.toString())
                    clauseBuf.setLength(0)
                    clauseBuf.append(clause)
                }
            }
            if (clauseBuf.isNotEmpty()) pieces.add(clauseBuf.toString())
        }

        // Each sentence is its own segment, so the reader can highlight and replay sentence by
        // sentence. Very short ones ("Yes." "No!") are attached to a neighbour to avoid choppy audio.
        val result = ArrayList<String>(pieces.size)
        for (piece in pieces) {
            val last = result.lastOrNull()
            if (last != null && (piece.length < MIN_LATIN_SEGMENT || last.length < MIN_LATIN_SEGMENT) &&
                last.length + 1 + piece.length <= maxChars
            ) {
                result[result.lastIndex] = "$last $piece"
            } else {
                result.add(piece)
            }
        }
        return result
    }

    private const val MIN_LATIN_SEGMENT = 24

    /** 基于前期实测的防自回归退化硬上限（12Hz 码率） */
    fun estimateMaxTokens(text: String): Int {
        val cjk = CJK_REGEX.findAll(text).count()
        val other = (text.length - cjk).coerceAtLeast(0)
        val estSec = cjk / 3.5 + other / 12.0
        val maxSec = (estSec * 2.5 + 3.0).coerceIn(10.0, 35.0)
        return (maxSec * 12.0).toInt()
    }
}
