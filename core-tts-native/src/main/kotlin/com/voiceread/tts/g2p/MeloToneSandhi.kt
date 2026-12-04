package com.voiceread.tts.g2p

import java.io.File

/**
 * 1:1 逐行复刻上游 `MeloTTS/melo/text/tone_sandhi.py` 的全部变调与预合并规则。
 */
class MeloToneSandhi private constructor(
    private val mustNeuralToneWords: HashSet<String>,
    private val mustNotNeuralToneWords: HashSet<String>,
    private val jieba: JiebaPosseg,
    private val pypinyin: PypinyinEngine
) {
    companion object {
        private const val PUNC = "：，；。？！“”‘’':,;.?!"
        private const val NEURAL_SUFFIX_1 = "吧呢啊呐噻嘛吖嗨呐哦哒额滴哩哟喽啰耶喔诶"
        private const val NEURAL_DE = "的地得"
        private const val NEURAL_MEN_ZI = "们子"
        private const val NEURAL_LOC = "上下里"
        private const val NEURAL_DIR_END = "来去"
        private const val NEURAL_DIR_PREV = "上下进出回过起开"
        private const val NEURAL_GE_PREV = "几有两半多各整每做是"

        fun load(wordsTxtFile: File, jieba: JiebaPosseg, pypinyin: PypinyinEngine): MeloToneSandhi {
            val must = HashSet<String>()
            val mustNot = HashSet<String>()
            wordsTxtFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    val p = raw.split('\t')
                    if (p.size >= 2) {
                        if (p[0] == "MUST") must.add(p[1])
                        else if (p[0] == "NOT") mustNot.add(p[1])
                    }
                }
            }
            return MeloToneSandhi(must, mustNot, jieba, pypinyin)
        }
    }

    fun preMergeForModify(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        var cur = mergeBu(seg)
        cur = runCatching { mergeYi(cur) }.getOrDefault(cur)
        cur = mergeReduplication(cur)
        cur = mergeContinuousThreeTones(cur)
        cur = mergeContinuousThreeTones2(cur)
        cur = mergeEr(cur)
        return cur
    }

    fun modifiedTone(word: String, pos: String, finalsIn: MutableList<String>): MutableList<String> {
        var finals = buSandhi(word, finalsIn)
        finals = yiSandhi(word, finals)
        finals = neuralSandhi(word, pos, finals)
        finals = threeSandhi(word, finals)
        return finals
    }

    private fun isAllToneThree(finals: List<String>): Boolean =
        finals.isNotEmpty() && finals.all { it.isNotEmpty() && it.last() == '3' }

    private fun isReduplication(word: String): Boolean =
        word.length == 2 && word[0] == word[1]

    private fun replaceTone(fin: String, newTone: Char): String =
        if (fin.isEmpty()) fin else fin.substring(0, fin.length - 1) + newTone

    private fun mergeBu(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        val out = ArrayList<JiebaPosseg.WordPos>(seg.size)
        var lastWord = ""
        for (item in seg) {
            var w = item.word
            if (lastWord == "不") {
                w = lastWord + w
            }
            if (w != "不") {
                out.add(JiebaPosseg.WordPos(w, item.pos))
            }
            lastWord = w
        }
        if (lastWord == "不") {
            out.add(JiebaPosseg.WordPos(lastWord, "d"))
        }
        return out
    }

    private fun mergeYi(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        val step1 = ArrayList<JiebaPosseg.WordPos>(seg.size)
        for (i in seg.indices) {
            val (w, p) = seg[i]
            if (i - 1 >= 0 && w == "一" && i + 1 < seg.size && seg[i - 1].word == seg[i + 1].word && seg[i - 1].pos == "v") {
                // Note: mirrors Python `new_seg[i - 1][0] = ...`
                if (i - 1 < step1.size) {
                    step1[i - 1].word = step1[i - 1].word + "一" + step1[i - 1].word
                }
            } else {
                if (i - 2 >= 0 && seg[i - 1].word == "一" && seg[i - 2].word == w && p == "v") {
                    continue
                } else {
                    step1.add(JiebaPosseg.WordPos(w, p))
                }
            }
        }
        val step2 = ArrayList<JiebaPosseg.WordPos>(step1.size)
        for ((w, p) in step1) {
            if (step2.isNotEmpty() && step2.last().word == "一") {
                step2.last().word = step2.last().word + w
            } else {
                step2.add(JiebaPosseg.WordPos(w, p))
            }
        }
        return step2
    }

    private fun mergeReduplication(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        val out = ArrayList<JiebaPosseg.WordPos>(seg.size)
        for ((w, p) in seg) {
            if (out.isNotEmpty() && w == out.last().word) {
                out.last().word = out.last().word + w
            } else {
                out.add(JiebaPosseg.WordPos(w, p))
            }
        }
        return out
    }

    private fun mergeContinuousThreeTones(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        val out = ArrayList<JiebaPosseg.WordPos>(seg.size)
        val subFinals = seg.map { pypinyin.toInitialsAndFinals(it.word).second }
        val mergeLast = BooleanArray(seg.size)
        for (i in seg.indices) {
            val (w, p) = seg[i]
            if (i - 1 >= 0 && isAllToneThree(subFinals[i - 1]) && isAllToneThree(subFinals[i]) && !mergeLast[i - 1]) {
                if (!isReduplication(seg[i - 1].word) && seg[i - 1].word.length + seg[i].word.length <= 3) {
                    out.last().word = out.last().word + seg[i].word
                    mergeLast[i] = true
                } else {
                    out.add(JiebaPosseg.WordPos(w, p))
                }
            } else {
                out.add(JiebaPosseg.WordPos(w, p))
            }
        }
        return out
    }

    private fun mergeContinuousThreeTones2(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        val out = ArrayList<JiebaPosseg.WordPos>(seg.size)
        val subFinals = seg.map { pypinyin.toInitialsAndFinals(it.word).second }
        val mergeLast = BooleanArray(seg.size)
        for (i in seg.indices) {
            val (w, p) = seg[i]
            val prevLastTone = subFinals.getOrNull(i - 1)?.lastOrNull()?.lastOrNull()
            val curFirstTone = subFinals[i].firstOrNull()?.lastOrNull()
            if (i - 1 >= 0 && prevLastTone == '3' && curFirstTone == '3' && !mergeLast[i - 1]) {
                if (!isReduplication(seg[i - 1].word) && seg[i - 1].word.length + seg[i].word.length <= 3) {
                    out.last().word = out.last().word + seg[i].word
                    mergeLast[i] = true
                } else {
                    out.add(JiebaPosseg.WordPos(w, p))
                }
            } else {
                out.add(JiebaPosseg.WordPos(w, p))
            }
        }
        return out
    }

    private fun mergeEr(seg: List<JiebaPosseg.WordPos>): List<JiebaPosseg.WordPos> {
        val out = ArrayList<JiebaPosseg.WordPos>(seg.size)
        for (i in seg.indices) {
            val (w, p) = seg[i]
            if (i - 1 >= 0 && w == "儿" && seg[i - 1].word != "#") {
                out.last().word = out.last().word + w
            } else {
                out.add(JiebaPosseg.WordPos(w, p))
            }
        }
        return out
    }

    private fun splitWord(word: String): Pair<String, String> {
        val wl = jieba.cutForSearch(word).sortedBy { it.length }
        val first = wl.first()
        val beginIdx = word.indexOf(first)
        return if (beginIdx == 0) {
            first to word.substring(first.length)
        } else {
            word.substring(0, word.length - first.length) to first
        }
    }

    private fun buSandhi(word: String, finals: MutableList<String>): MutableList<String> {
        if (word.length == 3 && word[1] == '不') {
            finals[1] = replaceTone(finals[1], '5')
        } else {
            for (i in word.indices) {
                if (word[i] == '不' && i + 1 < word.length && finals[i + 1].lastOrNull() == '4') {
                    finals[i] = replaceTone(finals[i], '2')
                }
            }
        }
        return finals
    }

    private fun isNumericChar(ch: Char): Boolean = Character.isDigit(ch) || ch in "零一二三四五六七八九十百千万亿两〇"

    private fun yiSandhi(word: String, finals: MutableList<String>): MutableList<String> {
        if (word.indexOf('一') != -1 && word.all { it == '一' || Character.isDigit(it) || it in "零二三四五六七八九十百千万亿〇" }) {
            // Python str.isnumeric() is true for CJK numerals too
            return finals
        } else if (word.length == 3 && word[1] == '一' && word[0] == word[2]) {
            finals[1] = replaceTone(finals[1], '5')
        } else if (word.startsWith("第一")) {
            finals[1] = replaceTone(finals[1], '1')
        } else {
            for (i in word.indices) {
                if (word[i] == '一' && i + 1 < word.length) {
                    if (finals[i + 1].lastOrNull() == '4') {
                        finals[i] = replaceTone(finals[i], '2')
                    } else if (word[i + 1] !in PUNC) {
                        finals[i] = replaceTone(finals[i], '4')
                    }
                }
            }
        }
        return finals
    }

    private fun neuralSandhi(word: String, pos: String, finals: MutableList<String>): MutableList<String> {
        for (j in word.indices) {
            if (j - 1 >= 0 && word[j] == word[j - 1] && pos.isNotEmpty() && pos[0] in "nva" && word !in mustNotNeuralToneWords) {
                finals[j] = replaceTone(finals[j], '5')
            }
        }
        val geIdx = word.indexOf('个')
        val lastCh = word.lastOrNull()
        if (word.isNotEmpty() && lastCh != null && lastCh in NEURAL_SUFFIX_1) {
            finals[finals.lastIndex] = replaceTone(finals.last(), '5')
        } else if (word.isNotEmpty() && lastCh != null && lastCh in NEURAL_DE) {
            finals[finals.lastIndex] = replaceTone(finals.last(), '5')
        } else if (word.length > 1 && lastCh != null && lastCh in NEURAL_MEN_ZI && (pos == "r" || pos == "n") && word !in mustNotNeuralToneWords) {
            finals[finals.lastIndex] = replaceTone(finals.last(), '5')
        } else if (word.length > 1 && lastCh != null && lastCh in NEURAL_LOC && (pos == "s" || pos == "l" || pos == "f")) {
            finals[finals.lastIndex] = replaceTone(finals.last(), '5')
        } else if (word.length > 1 && lastCh != null && lastCh in NEURAL_DIR_END && word[word.length - 2] in NEURAL_DIR_PREV) {
            finals[finals.lastIndex] = replaceTone(finals.last(), '5')
        } else if ((geIdx >= 1 && (isNumericChar(word[geIdx - 1]) || word[geIdx - 1] in NEURAL_GE_PREV)) || word == "个") {
            finals[geIdx] = replaceTone(finals[geIdx], '5')
        } else {
            val tail2 = if (word.length >= 2) word.substring(word.length - 2) else word
            if (word in mustNeuralToneWords || tail2 in mustNeuralToneWords) {
                finals[finals.lastIndex] = replaceTone(finals.last(), '5')
            }
        }

        val (w0, w1) = splitWord(word)
        val f0 = finals.subList(0, w0.length).toMutableList()
        val f1 = finals.subList(w0.length, finals.size).toMutableList()
        for ((subW, subF) in listOf(w0 to f0, w1 to f1)) {
            if (subW.isEmpty() || subF.isEmpty()) continue
            val t2 = if (subW.length >= 2) subW.substring(subW.length - 2) else subW
            if (subW in mustNeuralToneWords || t2 in mustNeuralToneWords) {
                subF[subF.lastIndex] = replaceTone(subF.last(), '5')
            }
        }
        val merged = ArrayList<String>(finals.size)
        merged.addAll(f0)
        merged.addAll(f1)
        return merged
    }

    private fun threeSandhi(word: String, finals: MutableList<String>): MutableList<String> {
        if (word.length == 2 && isAllToneThree(finals)) {
            finals[0] = replaceTone(finals[0], '2')
        } else if (word.length == 3) {
            val (w0, _) = splitWord(word)
            if (isAllToneThree(finals)) {
                if (w0.length == 2) {
                    finals[0] = replaceTone(finals[0], '2')
                    finals[1] = replaceTone(finals[1], '2')
                } else if (w0.length == 1) {
                    finals[1] = replaceTone(finals[1], '2')
                }
            } else {
                val f0 = finals.subList(0, w0.length).toMutableList()
                val f1 = finals.subList(w0.length, finals.size).toMutableList()
                val pairList = listOf(f0, f1)
                for (i in pairList.indices) {
                    val sub = pairList[i]
                    if (isAllToneThree(sub) && sub.size == 2) {
                        sub[0] = replaceTone(sub[0], '2')
                    } else if (i == 1 && !isAllToneThree(sub) && sub.firstOrNull()?.lastOrNull() == '3' && pairList[0].lastOrNull()?.lastOrNull() == '3') {
                        pairList[0][pairList[0].lastIndex] = replaceTone(pairList[0].last(), '2')
                    }
                }
                val merged = ArrayList<String>(finals.size)
                merged.addAll(f0)
                merged.addAll(f1)
                return merged
            }
        } else if (word.length == 4) {
            val f0 = finals.subList(0, 2).toMutableList()
            val f1 = finals.subList(2, 4).toMutableList()
            if (isAllToneThree(f0)) f0[0] = replaceTone(f0[0], '2')
            if (isAllToneThree(f1)) f1[0] = replaceTone(f1[0], '2')
            val merged = ArrayList<String>(4)
            merged.addAll(f0)
            merged.addAll(f1)
            return merged
        }
        return finals
    }
}
