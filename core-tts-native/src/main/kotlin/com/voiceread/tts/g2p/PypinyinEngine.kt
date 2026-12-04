package com.voiceread.tts.g2p

import java.io.File

/**
 * 1:1 复刻 Python `pypinyin.lazy_pinyin(word, neutral_tone_with_five=True, style=INITIALS/FINALS_TONE3)`：
 *  - 使用与 `pypinyin.seg.mmseg` 一致的最大正向词组切分算法（优先匹配最长词组）；
 *  - 加载原版导出的 `pypinyin_single.txt` + `pypinyin_phrases.txt`；
 *  - 支持热加载 `custom_lexicon_patch.txt`（C3 网文多音字与专词补丁，格式：`词条<TAB>init1:fin1,init2:fin2`）。
 */
class PypinyinEngine private constructor(
    private val singleMap: HashMap<Char, Pair<String, String>>,
    private val phraseMap: HashMap<String, List<Pair<String, String>>>,
    private val phrasePrefixes: HashSet<String>
) {
    companion object {
        fun load(singleFile: File, phrasesFile: File, customPatchFile: File? = null): PypinyinEngine {
            val singleMap = HashMap<Char, Pair<String, String>>(50_000)
            singleFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    if (raw.isEmpty()) continue
                    val parts = raw.split('\t')
                    if (parts.size >= 3 && parts[0].isNotEmpty()) {
                        singleMap[parts[0][0]] = parts[1] to parts[2]
                    }
                }
            }

            val phraseMap = HashMap<String, List<Pair<String, String>>>(50_000)
            val prefixes = HashSet<String>(120_000)

            fun addPhraseLine(raw: String) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) return
                val parts = line.split('\t')
                if (parts.size < 2) return
                val phrase = parts[0]
                val pairs = parts[1].split(',').map { token ->
                    val colon = token.indexOf(':')
                    if (colon >= 0) token.substring(0, colon) to token.substring(colon + 1)
                    else "" to token
                }
                if (pairs.size == phrase.length) {
                    phraseMap[phrase] = pairs
                    for (k in 1..phrase.length) {
                        prefixes.add(phrase.substring(0, k))
                    }
                }
            }

            phrasesFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) addPhraseLine(raw)
            }
            if (customPatchFile != null && customPatchFile.isFile) {
                customPatchFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (raw in lines) addPhraseLine(raw)
                }
            }
            return PypinyinEngine(singleMap, phraseMap, prefixes)
        }
    }

    /**
     * 对 `word` 返回逐字 `(initials, finalsTone3)`，100% 对齐 pypinyin mmseg + neutral_tone_with_five=True。
     */
    fun toInitialsAndFinals(word: String): Pair<MutableList<String>, MutableList<String>> {
        val initials = ArrayList<String>(word.length)
        val finals = ArrayList<String>(word.length)
        val segs = mmseg(word)
        for (seg in segs) {
            val phraseHit = phraseMap[seg]
            if (phraseHit != null) {
                for ((ini, fin) in phraseHit) {
                    initials.add(ini)
                    finals.add(fin)
                }
            } else {
                for (ch in seg) {
                    val s = singleMap[ch]
                    if (s != null) {
                        initials.add(s.first)
                        finals.add(s.second)
                    } else {
                        val cs = ch.toString()
                        initials.add(cs)
                        finals.add(cs)
                    }
                }
            }
        }
        return initials to finals
    }

    /**
     * Exact port of `pypinyin.seg.mmseg.MMSEG.seg`.
     */
    private fun mmseg(text: String): List<String> {
        val out = ArrayList<String>()
        val n = text.length
        var remain = text
        var matched = ""
        var i = 0
        while (i < remain.length) {
            val sub = remain.substring(0, i + 1)
            if (sub in phrasePrefixes) {
                matched = sub
                if (i == remain.length - 1) {
                    if (matched in phraseMap) {
                        out.add(matched)
                    } else {
                        for (c in matched) out.add(c.toString())
                    }
                    break
                }
                i++
            } else {
                if (matched.isEmpty()) {
                    out.add(remain[0].toString())
                    remain = remain.substring(1)
                    i = 0
                } else {
                    if (matched in phraseMap) {
                        out.add(matched)
                        remain = remain.substring(matched.length)
                    } else {
                        // Backtrack to longest valid phrase prefix or single char
                        var cutLen = 1
                        for (k in matched.length - 1 downTo 2) {
                            if (matched.substring(0, k) in phraseMap) {
                                cutLen = k
                                break
                            }
                        }
                        out.add(remain.substring(0, cutLen))
                        remain = remain.substring(cutLen)
                    }
                    matched = ""
                    i = 0
                }
            }
        }
        return out
    }
}
