package com.voiceread.book

/**
 * 中文有声书专用文本规整前端（轻量纯 Kotlin，专为 Sherpa-ONNX MeloTTS / VITS 零 OOV 优化）：
 *  - 剔除装饰性分割线、作者 PS 符号、引发 lexicon OOV 警告的引号与括号；
 *  - 规整省略号、破折号、冒号、分号与重复标点；
 *  - 将章节序号（第2034章）、年份（2026年）、时间（12:30）、百分比（98.5%）、小数（3.5倍）及整数
 *    转换为自然中文口语读法，避免 TTS 漏读或误读。
 */
object ChineseTextNormalizer {
    private val DIGITS = charArrayOf('零', '一', '二', '三', '四', '五', '六', '七', '八', '九')

    private val DECORATIVE_LINE = Regex("""^[\s*=\-~_—–·•#=+─━═★☆◇◆■□▲△]+$""")
    private val PS_PREFIX = Regex("""^\s*(?:[Pp]\.?[Ss]\.?|作者的话|本章完|求月票|求推荐票)\s*[:：]?\s*""")
    private val CHAPTER_NUM_REGEX = Regex("""第(\d{1,6})([章节回卷节集部幕])""")
    private val YEAR_REGEX = Regex("""(?<!\d)((?:19|20)\d{2})年""")
    private val TIME_REGEX = Regex("""(?<!\d)(\d{1,2})[:：](\d{2})(?!\d)""")
    private val PERCENT_REGEX = Regex("""(-?)(\d+(?:\.\d+)?)%""")
    private val DECIMAL_REGEX = Regex("""(-?)(\d+)\.(\d+)""")
    private val INTEGER_REGEX = Regex("""(?<![A-Za-z0-9])(-?)(\d+)(?![A-Za-z0-9])""")

    private val ELLIPSIS_REGEX = Regex("""…+|\.{2,}""")
    private val DASH_REGEX = Regex("""——+|--+|—|–""")
    private val STRIP_SYMBOLS_REGEX = Regex("""[“”‘’"'【】『』「」《》〈〉（）()\[\]{}〈〉<>★☆◇◆■□●○•·~`@#$^&*_=+|\\/]""")
    private val MULTI_COMMA_REGEX = Regex("""[，,、；;：:]{2,}""")
    private val MULTI_END_REGEX = Regex("""([。！？!?]){2,}""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    /**
     * 将原始小说句规整为适合离线 VITS 声学模型直吃的中文文本；
     * 若整句均为装饰符号或空白，返回空字符串。
     */
    fun normalizeForTts(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || DECORATIVE_LINE.matches(trimmed)) return ""

        var s = trimmed
        s = PS_PREFIX.replace(s, "")
        if (s.isBlank()) return ""

        // 1. 章节序号：第2034章 -> 第两千零三十四章
        s = CHAPTER_NUM_REGEX.replace(s) { m ->
            val num = m.groupValues[1].toLongOrNull() ?: return@replace m.value
            val unit = m.groupValues[2]
            "第${cardinalToChinese(num, useLiangForTwo = true)}$unit"
        }

        // 2. 四位年份：2026年 -> 二零二六年
        s = YEAR_REGEX.replace(s) { m ->
            "${digitsToChinese(m.groupValues[1])}年"
        }

        // 3. 时间：12:30 -> 十二点三十分，8:05 -> 八点零五分，8:00 -> 八点整
        s = TIME_REGEX.replace(s) { m ->
            val hh = m.groupValues[1].toIntOrNull()
            val mm = m.groupValues[2].toIntOrNull()
            if (hh == null || mm == null || hh !in 0..24 || mm !in 0..59) {
                m.value
            } else {
                val hText = cardinalToChinese(hh.toLong(), useLiangForTwo = false)
                when {
                    mm == 0 -> "${hText}点整"
                    mm < 10 -> "${hText}点零${cardinalToChinese(mm.toLong(), useLiangForTwo = false)}分"
                    else -> "${hText}点${cardinalToChinese(mm.toLong(), useLiangForTwo = false)}分"
                }
            }
        }

        // 4. 百分比：98.5% -> 百分之九十八点五
        s = PERCENT_REGEX.replace(s) { m ->
            val neg = if (m.groupValues[1] == "-") "负" else ""
            val body = m.groupValues[2]
            val numStr = if ('.' in body) {
                val parts = body.split('.', limit = 2)
                val intPart = parts[0].toLongOrNull()?.let { cardinalToChinese(it, useLiangForTwo = false) } ?: digitsToChinese(parts[0])
                "${intPart}点${digitsToChinese(parts[1])}"
            } else {
                body.toLongOrNull()?.let { cardinalToChinese(it, useLiangForTwo = false) } ?: digitsToChinese(body)
            }
            "百分之$neg$numStr"
        }

        // 5. 小数：3.5 -> 三点五
        s = DECIMAL_REGEX.replace(s) { m ->
            val neg = if (m.groupValues[1] == "-") "负" else ""
            val intPart = m.groupValues[2].toLongOrNull()?.let { cardinalToChinese(it, useLiangForTwo = false) }
                ?: digitsToChinese(m.groupValues[2])
            val fracPart = digitsToChinese(m.groupValues[3])
            "${neg}${intPart}点${fracPart}"
        }

        // 6. 独立整数（<= 8 位按基数读，>= 9 位或带前导零按逐位读）
        s = INTEGER_REGEX.replace(s) { m ->
            val neg = if (m.groupValues[1] == "-") "负" else ""
            val rawDigits = m.groupValues[2]
            if (rawDigits.length >= 9 || (rawDigits.length > 1 && rawDigits.startsWith("0"))) {
                "$neg${digitsToChinese(rawDigits)}"
            } else {
                val n = rawDigits.toLongOrNull() ?: return@replace m.value
                "$neg${cardinalToChinese(n, useLiangForTwo = false)}"
            }
        }

        // 7. 标点规整：消除 sherpa-onnx melo-tts-lexicon OOV 警告，避免把顿号强行改成重停顿逗号
        s = ELLIPSIS_REGEX.replace(s, "，")
        s = DASH_REGEX.replace(s, "，")
        s = STRIP_SYMBOLS_REGEX.replace(s, "")
        s = s
            .replace('：', '，')
            .replace(':', '，')
            .replace('；', '，')
            .replace(';', '，')
            .replace('、', ' ')
            .replace(',', '，')
            .replace('!', '！')
            .replace('?', '？')

        s = MULTI_COMMA_REGEX.replace(s, "，")
        s = MULTI_END_REGEX.replace(s, "$1")
        s = MULTI_SPACE_REGEX.replace(s, " ").trim()

        // 去除句首残留纯标点
        s = s.trimStart('，', '。', '！', '？', ' ')
        if (s.isBlank()) return ""

        // 确认仍有实质发音字符（中/英/日/韩等）
        val hasSpeakable = s.any { it.isLetterOrDigit() || it.code in 0x4E00..0x9FFF }
        return if (hasSpeakable) s else ""
    }

    fun digitsToChinese(digits: String): String {
        val sb = StringBuilder(digits.length)
        for (ch in digits) {
            if (ch in '0'..'9') sb.append(DIGITS[ch - '0'])
        }
        return sb.toString()
    }

    /**
     * 非负整数转自然中文读法（支持 0 .. 999_999_999_999）。
     */
    fun cardinalToChinese(value: Long, useLiangForTwo: Boolean = false): String {
        if (value == 0L) return "零"
        if (value < 0L) return "负${cardinalToChinese(-value, useLiangForTwo)}"

        val yi = value / 100_000_000L
        val wan = (value % 100_000_000L) / 10_000L
        val ge = (value % 10_000L).toInt()

        val sb = StringBuilder()
        if (yi > 0L) {
            sb.append(sectionToChinese(yi.toInt(), useLiangForTwo = true))
            sb.append('亿')
        }
        if (wan > 0L) {
            if (yi > 0L && wan < 1000L) sb.append('零')
            sb.append(sectionToChinese(wan.toInt(), useLiangForTwo = true))
            sb.append('万')
        }
        if (ge > 0) {
            if ((yi > 0L || wan > 0L) && ge < 1000) sb.append('零')
            val allowLiang = useLiangForTwo && sb.isEmpty()
            sb.append(sectionToChinese(ge, useLiangForTwo = allowLiang))
        }
        return sb.toString()
    }

    private fun sectionToChinese(section: Int, useLiangForTwo: Boolean): String {
        if (section <= 0) return ""
        val units = charArrayOf('\u0000', '十', '百', '千')
        val digits = intArrayOf(
            section % 10,
            (section / 10) % 10,
            (section / 100) % 10,
            (section / 1000) % 10
        )
        val sb = StringBuilder()
        var zeroPending = false
        for (pos in 3 downTo 0) {
            val d = digits[pos]
            if (d == 0) {
                if (sb.isNotEmpty()) zeroPending = true
            } else {
                if (zeroPending) {
                    sb.append('零')
                    zeroPending = false
                }
                if (pos == 1 && d == 1 && sb.isEmpty()) {
                    sb.append('十')
                } else {
                    val ch = if (d == 2 && useLiangForTwo && pos >= 2) '两' else DIGITS[d]
                    sb.append(ch)
                    if (pos > 0) sb.append(units[pos])
                }
            }
        }
        return sb.toString()
    }
}
