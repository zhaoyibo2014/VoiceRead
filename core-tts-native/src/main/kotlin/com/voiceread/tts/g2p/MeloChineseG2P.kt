package com.voiceread.tts.g2p

import java.io.File

/**
 * C0 核心前端：与训练脚本 `train_melo_3spk_bert.py` 中 `CleanChineseG2PWithBert` 逐字 100% 一致的纯 Kotlin 前端：
 *   文本规整 (含 cn2an) → jieba.posseg 分词 → ToneSandhi 预合并 → pypinyin 带调拼音 →
 *   ToneSandhi 变调 → opencpop-strict 拼音到音素映射 → 首尾 `_` → add_blank 插空 →
 *   word2ph 对齐 → ChineseBertTokenizer 逐字查 vocab.txt。
 */
class MeloChineseG2P private constructor(
    private val jieba: JiebaPosseg,
    private val pypinyin: PypinyinEngine,
    private val toneSandhi: MeloToneSandhi,
    private val bertTokenizer: ChineseBertTokenizer,
    private val opencpop: HashMap<String, List<String>>,
    private val symbolToId: HashMap<String, Int>
) {
    data class G2pResult(
        val cleanNorm: String,
        val phoneIds: LongArray,
        val toneIds: LongArray,
        val word2ph: IntArray,
        val bertInputIds: LongArray,
        val bertUnkCount: Int,
        val charCount: Int
    )

    companion object {
        private val PUNCTUATION = setOf("!", "?", "…", ",", ".", "'", "-")
        private val REP_MAP: LinkedHashMap<String, String> = linkedMapOf(
            "..." to "…",
            "……" to "…",
            "——" to "-",
            "：" to ",",
            "；" to ",",
            "，" to ",",
            "。" to ".",
            "！" to "!",
            "？" to "?",
            "\n" to ".",
            "·" to ",",
            "、" to ",",
            "$" to ".",
            "“" to "'",
            "”" to "'",
            "‘" to "'",
            "’" to "'",
            "（" to "'",
            "）" to "'",
            "(" to "'",
            ")" to "'",
            "《" to "'",
            "》" to "'",
            "【" to "'",
            "】" to "'",
            "[" to "'",
            "]" to "'",
            "—" to "-",
            "～" to "-",
            "~" to "-",
            "「" to "'",
            "」" to "'"
        )
        private val REP_REGEX = Regex(
            REP_MAP.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        )
        private val CLEAN_REGEX = Regex("[^\\u4e00-\\u9fa5!?…,.\\'-]+")
        private val SEG_SPLIT_REGEX = Regex("(?<=[!?…,.\\'-])\\s*")
        private val NUM_REGEX = Regex("\\d+(?:\\.\\d+)?")
        private val LATIN_REGEX = Regex("[a-zA-Z]+")

        private val V_REP = mapOf("uei" to "ui", "iou" to "iu", "uen" to "un")
        private val PY_REP = mapOf("ing" to "ying", "i" to "yi", "in" to "yin", "u" to "wu")
        private val S_REP = mapOf('v' to "yu", 'e' to "e", 'i' to "y", 'u' to "w")

        fun load(modelRootDir: File, enableCustomDicts: Boolean = true): MeloChineseG2P {
            val g2pDir = File(modelRootDir, "g2p_assets")
            val userDict = if (enableCustomDicts) File(modelRootDir, "user_dict.txt").takeIf { it.isFile } else null
            val customPatch = if (enableCustomDicts) File(modelRootDir, "custom_lexicon_patch.txt").takeIf { it.isFile } else null

            val jieba = JiebaPosseg.load(
                dictFile = File(g2pDir, "jieba_dict.txt"),
                hmmJsonFile = File(g2pDir, "jieba_hmm.txt"),
                userDictFile = userDict
            )
            val pypinyin = PypinyinEngine.load(
                singleFile = File(g2pDir, "pypinyin_single.txt"),
                phrasesFile = File(g2pDir, "pypinyin_phrases.txt"),
                customPatchFile = customPatch
            )
            val toneSandhi = MeloToneSandhi.load(
                wordsTxtFile = File(g2pDir, "tone_sandhi_words.txt"),
                jieba = jieba,
                pypinyin = pypinyin
            )
            val vocabFile = File(modelRootDir, "bert_tokenizer/vocab.txt").takeIf { it.isFile }
                ?: File(modelRootDir, "vocab.txt")
            val bertTokenizer = ChineseBertTokenizer.load(vocabFile)

            val opencpop = HashMap<String, List<String>>(512)
            File(modelRootDir, "opencpop-strict.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    val ps = raw.trim().split('\t')
                    if (ps.size == 2) opencpop[ps[0]] = ps[1].split(' ')
                }
            }

            val symToId = HashMap<String, Int>(256)
            File(modelRootDir, "symbols.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                var idx = 0
                for (raw in lines) {
                    val s = raw.trimEnd('\r', '\n')
                    if (s.isNotEmpty()) {
                        symToId[s] = idx
                        idx++
                    }
                }
            }

            return MeloChineseG2P(jieba, pypinyin, toneSandhi, bertTokenizer, opencpop, symToId)
        }

        /**
         * 1:1 复刻 `cn2an.an2cn` 常用阿拉伯数字/小数转中文读法。
         */
        fun an2cn(numStr: String): String {
            val parts = numStr.split('.')
            val intPart = intToCn(parts[0])
            if (parts.size == 1) return intPart
            val digits = "零一二三四五六七八九"
            val fracPart = parts[1].map { ch -> digits.getOrElse(ch - '0') { ch } }.joinToString("")
            return "${intPart}点${fracPart}"
        }

        private fun intToCn(s: String): String {
            val trimmed = s.trimStart('0')
            if (trimmed.isEmpty()) return "零"
            val value = trimmed.toLongOrNull() ?: return s
            if (value == 0L) return "零"
            val digits = charArrayOf('零', '一', '二', '三', '四', '五', '六', '七', '八', '九')
            val units = arrayOf("", "十", "百", "千")
            val bigUnits = arrayOf("", "万", "亿", "兆")

            fun fourDigits(n: Int): String {
                val sb = StringBuilder()
                var zeroFlag = false
                val d = intArrayOf(n / 1000, (n / 100) % 10, (n / 10) % 10, n % 10)
                for (i in 0..3) {
                    if (d[i] == 0) {
                        if (sb.isNotEmpty()) zeroFlag = true
                    } else {
                        if (zeroFlag) {
                            sb.append('零')
                            zeroFlag = false
                        }
                        sb.append(digits[d[i]]).append(units[3 - i])
                    }
                }
                return sb.toString()
            }

            val sections = ArrayList<Int>()
            var rem = value
            while (rem > 0) {
                sections.add((rem % 10000).toInt())
                rem /= 10000
            }
            val sb = StringBuilder()
            var needZero = false
            for (idx in sections.indices.reversed()) {
                val sec = sections[idx]
                if (sec == 0) {
                    if (sb.isNotEmpty()) needZero = true
                } else {
                    if (needZero || (sb.isNotEmpty() && sec < 1000)) {
                        if (!sb.endsWith("零")) sb.append('零')
                    }
                    needZero = false
                    sb.append(fourDigits(sec))
                    if (idx < bigUnits.size) sb.append(bigUnits[idx])
                }
            }
            var res = sb.toString()
            if (res.startsWith("一十")) res = res.substring(1)
            return res
        }
    }

    fun normalize(text: String): String {
        var t = text.replace("%", "百分之")
        var match = NUM_REGEX.find(t)
        while (match != null) {
            val converted = an2cn(match.value)
            t = t.replaceRange(match.range, converted)
            match = NUM_REGEX.find(t)
        }
        t = t.replace("嗯", "恩").replace("呣", "母")
        t = REP_REGEX.replace(t) { m -> REP_MAP[m.value] ?: m.value }
        t = CLEAN_REGEX.replace(t, "")
        return t
    }

    fun convert(text: String): G2pResult {
        val norm = normalize(text)
        val segments = SEG_SPLIT_REGEX.split(norm).filter { it.isNotBlank() }

        val phonesList = ArrayList<String>(norm.length * 2 + 4)
        val tonesList = ArrayList<Int>(norm.length * 2 + 4)
        val word2phBody = ArrayList<Int>(norm.length + 2)
        val keptChars = StringBuilder(norm.length)

        for (rawSeg in segments) {
            val seg = LATIN_REGEX.replace(rawSeg, "")
            if (seg.isEmpty()) continue
            val segCut = toneSandhi.preMergeForModify(jieba.lcut(seg))
            for ((word, pos) in segCut) {
                if (pos == "eng") continue
                val (subInit, rawFin) = pypinyin.toInitialsAndFinals(word)
                val subFin = toneSandhi.modifiedTone(word, pos, rawFin)
                if (subInit.size != word.length || subFin.size != word.length) continue

                for (i in word.indices) {
                    val ch = word[i]
                    val c = subInit[i]
                    val v = subFin[i]
                    if (c == v) {
                        if (c in PUNCTUATION && symbolToId.containsKey(c)) {
                            phonesList.add(c)
                            tonesList.add(0)
                            word2phBody.add(1)
                            keptChars.append(ch)
                        }
                        continue
                    }
                    if (v.isEmpty() || v.last() !in '1'..'5') continue
                    val vWithoutTone = v.substring(0, v.length - 1)
                    val tone = v.last() - '0'
                    var py = c + vWithoutTone
                    if (c.isNotEmpty()) {
                        py = c + (V_REP[vWithoutTone] ?: vWithoutTone)
                    } else {
                        py = PY_REP[py] ?: if (py.isNotEmpty()) {
                            (S_REP[py[0]] ?: py[0].toString()) + py.substring(1)
                        } else py
                    }
                    val ph = opencpop[py] ?: continue
                    if (ph.any { !symbolToId.containsKey(it) }) continue
                    phonesList.addAll(ph)
                    repeat(ph.size) { tonesList.add(tone) }
                    word2phBody.add(ph.size)
                    keptChars.append(ch)
                }
            }
        }

        val cleanNorm = keptChars.toString()
        val fullPhones = ArrayList<String>(phonesList.size + 2).apply {
            add("_"); addAll(phonesList); add("_")
        }
        val fullTones = ArrayList<Int>(tonesList.size + 2).apply {
            add(0); addAll(tonesList); add(0)
        }
        val fullW2p = IntArray(word2phBody.size + 2)
        fullW2p[0] = 1
        for (i in word2phBody.indices) fullW2p[i + 1] = word2phBody[i]
        fullW2p[fullW2p.lastIndex] = 1

        // add_blank = true (intersperse 0)
        val nPhones = fullPhones.size * 2 + 1
        val phoneIds = LongArray(nPhones)
        val toneIds = LongArray(nPhones)
        for (i in fullPhones.indices) {
            phoneIds[i * 2 + 1] = (symbolToId[fullPhones[i]] ?: 0).toLong()
            toneIds[i * 2 + 1] = fullTones[i].toLong()
        }
        for (i in fullW2p.indices) fullW2p[i] = fullW2p[i] * 2
        fullW2p[0] += 1

        val tokRes = bertTokenizer.tokenizePerChar(cleanNorm)
        return G2pResult(
            cleanNorm = cleanNorm,
            phoneIds = phoneIds,
            toneIds = toneIds,
            word2ph = fullW2p,
            bertInputIds = tokRes.inputIds,
            bertUnkCount = tokRes.unkCount,
            charCount = tokRes.charCount
        )
    }
}
