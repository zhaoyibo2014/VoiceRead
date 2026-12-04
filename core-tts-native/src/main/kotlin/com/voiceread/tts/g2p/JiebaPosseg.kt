package com.voiceread.tts.g2p

import java.io.File
import kotlin.math.ln

/**
 * 1:1 复刻 Python `jieba 0.42.1`（`jieba.posseg.lcut` 与 `jieba.cut_for_search`）：
 *  - 直接加载导出的原版 `jieba_dict.txt` + `jieba_hmm.json`（含 posseg HMM 与 finalseg HMM）；
 *  - 支持热加载 `user_dict.txt` 专有名词表（C3 小说专词表）。
 */
class JiebaPosseg private constructor(
    private val freq: HashMap<String, Long>,
    private val wordTag: HashMap<String, String>,
    private var totalFreq: Double,
    private val psStart: HashMap<String, Double>,
    private val psTrans: HashMap<String, HashMap<String, Double>>,
    private val psEmit: HashMap<String, HashMap<Char, Double>>,
    private val psCharState: HashMap<Char, List<String>>,
    private val fsStart: HashMap<Char, Double>,
    private val fsTrans: HashMap<Char, HashMap<Char, Double>>,
    private val fsEmit: HashMap<Char, HashMap<Char, Double>>
) {
    data class WordPos(var word: String, var pos: String)

    companion object {
        private const val MIN_FLOAT = -3.14e100
        private val POS_DETAIL_RE = Regex("([\u4E00-\u9FD5]+)")
        private val POS_SKIP_DETAIL_RE = Regex("([.0-9]+|[a-zA-Z0-9]+)")
        private val POS_HAN_INTERNAL_RE = Regex("([\u4E00-\u9FD5a-zA-Z0-9+#&._]+)")
        private val POS_SKIP_INTERNAL_RE = Regex("(\r\n|\\s)")
        private val POS_ENG_RE = Regex("[a-zA-Z0-9]+")
        private val POS_NUM_RE = Regex("[.0-9]+")

        private val CUT_HAN_DEFAULT_RE = Regex("([\u4E00-\u9FD5a-zA-Z0-9+#&._%-]+)")
        private val CUT_SKIP_DEFAULT_RE = Regex("(\r\n|\\s)")
        private val FS_HAN_RE = Regex("([\u4E00-\u9FD5]+)")
        private val FS_PREV_STATUS = mapOf(
            'B' to charArrayOf('E', 'S'),
            'M' to charArrayOf('M', 'B'),
            'S' to charArrayOf('S', 'E'),
            'E' to charArrayOf('B', 'M')
        )

        fun load(dictFile: File, hmmJsonFile: File, userDictFile: File? = null): JiebaPosseg {
            val freq = HashMap<String, Long>(600_000)
            val wordTag = HashMap<String, String>(400_000)
            var total = 0L

            dictFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    val line = raw.trim()
                    if (line.isEmpty()) continue
                    val parts = line.split(' ')
                    if (parts.size < 2) continue
                    val w = parts[0]
                    val f = parts[1].toLongOrNull() ?: continue
                    val tag = if (parts.size >= 3) parts[2] else "x"
                    freq[w] = f
                    wordTag[w] = tag
                    total += f
                    for (k in 1 until w.length) {
                        val prefix = w.substring(0, k)
                        if (!freq.containsKey(prefix)) {
                            freq[prefix] = 0L
                        }
                    }
                }
            }

            val psStart = HashMap<String, Double>()
            val psTrans = HashMap<String, HashMap<String, Double>>()
            val psEmit = HashMap<String, HashMap<Char, Double>>()
            val psCharState = HashMap<Char, List<String>>()
            val fsStart = HashMap<Char, Double>()
            val fsTrans = HashMap<Char, HashMap<Char, Double>>()
            val fsEmit = HashMap<Char, HashMap<Char, Double>>()

            hmmJsonFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    if (raw.isEmpty()) continue
                    val p = raw.split('\t')
                    when (p[0]) {
                        "PS_S" -> if (p.size >= 3) psStart[p[1]] = p[2].toDouble()
                        "PS_T" -> if (p.size >= 4) psTrans.getOrPut(p[1]) { HashMap() }[p[2]] = p[3].toDouble()
                        "PS_E" -> if (p.size >= 4 && p[2].isNotEmpty()) psEmit.getOrPut(p[1]) { HashMap() }[p[2][0]] = p[3].toDouble()
                        "PS_C" -> if (p.size >= 3 && p[1].isNotEmpty()) psCharState[p[1][0]] = p[2].split(',')
                        "FS_S" -> if (p.size >= 3 && p[1].isNotEmpty()) fsStart[p[1][0]] = p[2].toDouble()
                        "FS_T" -> if (p.size >= 4 && p[1].isNotEmpty() && p[2].isNotEmpty()) fsTrans.getOrPut(p[1][0]) { HashMap() }[p[2][0]] = p[3].toDouble()
                        "FS_E" -> if (p.size >= 4 && p[1].isNotEmpty() && p[2].isNotEmpty()) fsEmit.getOrPut(p[1][0]) { HashMap() }[p[2][0]] = p[3].toDouble()
                    }
                }
            }

            val inst = JiebaPosseg(
                freq, wordTag, total.toDouble(),
                psStart, psTrans, psEmit, psCharState,
                fsStart, fsTrans, fsEmit
            )
            if (userDictFile != null && userDictFile.isFile) {
                inst.loadUserDict(userDictFile)
            }
            return inst
        }
    }

    fun loadUserDict(file: File) {
        file.bufferedReader(Charsets.UTF_8).useLines { lines ->
            for (raw in lines) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                val parts = line.split(Regex("\\s+"))
                val w = parts[0]
                val f = parts.getOrNull(1)?.toLongOrNull() ?: suggestFreq(w)
                val tag = parts.getOrNull(2) ?: "n"
                addWord(w, f, tag)
            }
        }
    }

    private fun suggestFreq(segment: String): Long {
        var ftotal = 1.0
        for (word in cut(segment, hmm = false)) {
            val wf = (freq[word] ?: 1L).coerceAtLeast(1L).toDouble()
            ftotal *= wf / totalFreq
        }
        return maxOf((ftotal * totalFreq).toLong() + 1L, freq[segment] ?: 1L)
    }

    fun addWord(word: String, f: Long, tag: String) {
        val old = freq[word] ?: 0L
        freq[word] = f
        totalFreq += (f - old).toDouble()
        wordTag[word] = tag
        for (k in 1 until word.length) {
            val prefix = word.substring(0, k)
            if (!freq.containsKey(prefix)) freq[prefix] = 0L
        }
    }

    private fun getDag(sentence: String): Array<IntArray> {
        val n = sentence.length
        val dag = Array(n) { IntArray(0) }
        for (k in 0 until n) {
            val tmp = ArrayList<Int>(4)
            var i = k
            var frag = sentence.substring(k, k + 1)
            while (i < n && freq.containsKey(frag)) {
                if ((freq[frag] ?: 0L) > 0L) tmp.add(i)
                i++
                if (i < n) frag = sentence.substring(k, i + 1)
            }
            if (tmp.isEmpty()) tmp.add(k)
            dag[k] = tmp.toIntArray()
        }
        return dag
    }

    private fun calcRoute(sentence: String, dag: Array<IntArray>): IntArray {
        val n = sentence.length
        val routeProb = DoubleArray(n + 1)
        val routeIdx = IntArray(n)
        routeProb[n] = 0.0
        val logTotal = ln(totalFreq)
        for (idx in n - 1 downTo 0) {
            var bestProb = Double.NEGATIVE_INFINITY
            var bestX = idx
            for (x in dag[idx]) {
                val w = sentence.substring(idx, x + 1)
                val wf = (freq[w] ?: 1L).coerceAtLeast(1L).toDouble()
                val p = ln(wf) - logTotal + routeProb[x + 1]
                // Python max() on (prob, x): ties break by larger x!
                if (p > bestProb || (p == bestProb && x > bestX)) {
                    bestProb = p
                    bestX = x
                }
            }
            routeProb[idx] = bestProb
            routeIdx[idx] = bestX
        }
        return routeIdx
    }

    // ---- Python jieba.posseg.lcut ----
    fun lcut(sentence: String): List<WordPos> {
        val out = ArrayList<WordPos>()
        for (blk in splitKeepMatches(POS_HAN_INTERNAL_RE, sentence)) {
            if (blk.isEmpty()) continue
            if (POS_HAN_INTERNAL_RE.matches(blk)) {
                cutDagPosseg(blk, out)
            } else {
                for (x in splitKeepMatches(POS_SKIP_INTERNAL_RE, blk)) {
                    if (POS_SKIP_INTERNAL_RE.matches(x)) {
                        out.add(WordPos(x, "x"))
                    } else {
                        for (xx in x) {
                            val s = xx.toString()
                            val tag = when {
                                POS_NUM_RE.matches(s) -> "m"
                                POS_ENG_RE.matches(s) -> "eng"
                                else -> "x"
                            }
                            out.add(WordPos(s, tag))
                        }
                    }
                }
            }
        }
        return out
    }

    private fun cutDagPosseg(sentence: String, out: MutableList<WordPos>) {
        val dag = getDag(sentence)
        val route = calcRoute(sentence, dag)
        var x = 0
        val buf = StringBuilder()
        val n = sentence.length
        while (x < n) {
            val y = route[x] + 1
            val lWord = sentence.substring(x, y)
            if (y - x == 1) {
                buf.append(lWord)
            } else {
                if (buf.isNotEmpty()) {
                    flushPossegBuf(buf.toString(), out)
                    buf.setLength(0)
                }
                out.add(WordPos(lWord, wordTag[lWord] ?: "x"))
            }
            x = y
        }
        if (buf.isNotEmpty()) {
            flushPossegBuf(buf.toString(), out)
        }
    }

    private fun flushPossegBuf(b: String, out: MutableList<WordPos>) {
        if (b.length == 1) {
            out.add(WordPos(b, wordTag[b] ?: "x"))
        } else if ((freq[b] ?: 0L) == 0L) {
            cutDetailPosseg(b, out)
        } else {
            for (elem in b) {
                val s = elem.toString()
                out.add(WordPos(s, wordTag[s] ?: "x"))
            }
        }
    }

    private fun cutDetailPosseg(sentence: String, out: MutableList<WordPos>) {
        for (blk in splitKeepMatches(POS_DETAIL_RE, sentence)) {
            if (blk.isEmpty()) continue
            if (POS_DETAIL_RE.matches(blk)) {
                cutPossegViterbi(blk, out)
            } else {
                for (x in splitKeepMatches(POS_SKIP_DETAIL_RE, blk)) {
                    if (x.isEmpty()) continue
                    val tag = when {
                        POS_NUM_RE.matches(x) -> "m"
                        POS_ENG_RE.matches(x) -> "eng"
                        else -> "x"
                    }
                    out.add(WordPos(x, tag))
                }
            }
        }
    }

    private fun cutPossegViterbi(obs: String, out: MutableList<WordPos>) {
        val n = obs.length
        if (n == 0) return
        val v = ArrayList<HashMap<String, Double>>(n)
        var memPath = HashMap<String, List<String>>()
        val allStates = psTrans.keys

        val v0 = HashMap<String, Double>()
        val initStates = psCharState[obs[0]] ?: allStates
        for (y in initStates) {
            v0[y] = (psStart[y] ?: MIN_FLOAT) + (psEmit[y]?.get(obs[0]) ?: MIN_FLOAT)
            memPath[y] = listOf(y)
        }
        v.add(v0)

        for (t in 1 until n) {
            val vt = HashMap<String, Double>()
            val newPath = HashMap<String, List<String>>()
            val prevStates = v[t - 1].keys.filter { (psTrans[it]?.size ?: 0) > 0 }
            val prevNextSet = HashSet<String>()
            for (ps in prevStates) {
                psTrans[ps]?.keys?.let { prevNextSet.addAll(it) }
            }
            val charStates = psCharState[obs[t]]
            val obsStates = if (charStates != null) {
                val inter = charStates.filter { it in prevNextSet }
                if (inter.isNotEmpty()) inter else prevNextSet.toList()
            } else {
                prevNextSet.toList()
            }
            val finalObsStates = if (obsStates.isNotEmpty()) obsStates else allStates.toList()

            for (y in finalObsStates) {
                val emP = psEmit[y]?.get(obs[t]) ?: MIN_FLOAT
                var bestProb = Double.NEGATIVE_INFINITY
                var bestPrev: String? = null
                for (y0 in prevStates) {
                    val tr = psTrans[y0]?.get(y) ?: continue
                    val prob = (v[t - 1][y0] ?: MIN_FLOAT) + tr + emP
                    if (bestPrev == null || prob > bestProb || (prob == bestProb && y0 > bestPrev)) {
                        bestProb = prob
                        bestPrev = y0
                    }
                }
                if (bestPrev != null) {
                    vt[y] = bestProb
                    val prevList = memPath[bestPrev] ?: emptyList()
                    val nextList = ArrayList<String>(prevList.size + 1)
                    nextList.addAll(prevList)
                    nextList.add(y)
                    newPath[y] = nextList
                }
            }
            v.add(vt)
            memPath = newPath
        }

        val lastV = v[n - 1]
        var bestProb = Double.NEGATIVE_INFINITY
        var bestState: String? = null
        for ((state, prob) in lastV) {
            if (bestState == null || prob > bestProb || (prob == bestProb && state > bestState)) {
                bestProb = prob
                bestState = state
            }
        }
        val posList = memPath[bestState] ?: return
        var begin = 0
        var nexti = 0
        for (i in 0 until n) {
            val st = posList[i]
            val pos = st[0]
            val tag = st.substring(2)
            when (pos) {
                'B' -> begin = i
                'E' -> {
                    out.add(WordPos(obs.substring(begin, i + 1), tag))
                    nexti = i + 1
                }
                'S' -> {
                    out.add(WordPos(obs.substring(i, i + 1), tag))
                    nexti = i + 1
                }
            }
        }
        if (nexti < n) {
            val tag = posList[nexti].substring(2)
            out.add(WordPos(obs.substring(nexti), tag))
        }
    }

    // ---- Python jieba.cut & jieba.cut_for_search (for ToneSandhi._split_word) ----
    fun cut(sentence: String, hmm: Boolean = true): List<String> {
        val out = ArrayList<String>()
        for (blk in splitKeepMatches(CUT_HAN_DEFAULT_RE, sentence)) {
            if (blk.isEmpty()) continue
            if (CUT_HAN_DEFAULT_RE.matches(blk)) {
                cutDag(blk, hmm, out)
            } else {
                for (x in splitKeepMatches(CUT_SKIP_DEFAULT_RE, blk)) {
                    if (CUT_SKIP_DEFAULT_RE.matches(x)) {
                        out.add(x)
                    } else {
                        for (xx in x) out.add(xx.toString())
                    }
                }
            }
        }
        return out
    }

    fun cutForSearch(sentence: String): List<String> {
        val out = ArrayList<String>()
        for (w in cut(sentence, hmm = true)) {
            if (w.length > 2) {
                for (i in 0..w.length - 2) {
                    val gram2 = w.substring(i, i + 2)
                    if ((freq[gram2] ?: 0L) > 0L) out.add(gram2)
                }
            }
            if (w.length > 3) {
                for (i in 0..w.length - 3) {
                    val gram3 = w.substring(i, i + 3)
                    if ((freq[gram3] ?: 0L) > 0L) out.add(gram3)
                }
            }
            out.add(w)
        }
        return out
    }

    private fun cutDag(sentence: String, hmm: Boolean, out: MutableList<String>) {
        val dag = getDag(sentence)
        val route = calcRoute(sentence, dag)
        var x = 0
        val buf = StringBuilder()
        val n = sentence.length
        while (x < n) {
            val y = route[x] + 1
            val lWord = sentence.substring(x, y)
            if (y - x == 1) {
                buf.append(lWord)
            } else {
                if (buf.isNotEmpty()) {
                    flushCutBuf(buf.toString(), hmm, out)
                    buf.setLength(0)
                }
                out.add(lWord)
            }
            x = y
        }
        if (buf.isNotEmpty()) flushCutBuf(buf.toString(), hmm, out)
    }

    private fun flushCutBuf(b: String, hmm: Boolean, out: MutableList<String>) {
        if (b.length == 1) {
            out.add(b)
        } else if (hmm && (freq[b] ?: 0L) == 0L) {
            cutFinalseg(b, out)
        } else {
            for (elem in b) out.add(elem.toString())
        }
    }

    private fun cutFinalseg(sentence: String, out: MutableList<String>) {
        for (blk in splitKeepMatches(FS_HAN_RE, sentence)) {
            if (blk.isEmpty()) continue
            if (FS_HAN_RE.matches(blk)) {
                viterbiFinalseg(blk, out)
            } else {
                out.add(blk)
            }
        }
    }

    private fun viterbiFinalseg(obs: String, out: MutableList<String>) {
        val states = charArrayOf('B', 'M', 'E', 'S')
        val n = obs.length
        val v = Array(n) { HashMap<Char, Double>(4) }
        var path = HashMap<Char, List<Char>>(4)
        for (y in states) {
            v[0][y] = (fsStart[y] ?: MIN_FLOAT) + (fsEmit[y]?.get(obs[0]) ?: MIN_FLOAT)
            path[y] = listOf(y)
        }
        for (t in 1 until n) {
            val newPath = HashMap<Char, List<Char>>(4)
            for (y in states) {
                val emP = fsEmit[y]?.get(obs[t]) ?: MIN_FLOAT
                var bestP = Double.NEGATIVE_INFINITY
                var bestY0 = 'S'
                for (y0 in FS_PREV_STATUS[y]!!) {
                    val p = (v[t - 1][y0] ?: MIN_FLOAT) + (fsTrans[y0]?.get(y) ?: MIN_FLOAT) + emP
                    if (p > bestP || (p == bestP && y0 > bestY0)) {
                        bestP = p
                        bestY0 = y0
                    }
                }
                v[t][y] = bestP
                val prev = path[bestY0] ?: emptyList()
                val next = ArrayList<Char>(prev.size + 1)
                next.addAll(prev)
                next.add(y)
                newPath[y] = next
            }
            path = newPath
        }
        val pE = v[n - 1]['E'] ?: MIN_FLOAT
        val pS = v[n - 1]['S'] ?: MIN_FLOAT
        val bestEnd = if (pS > pE) 'S' else 'E'
        val posList = path[bestEnd] ?: return
        var begin = 0
        var nexti = 0
        for (i in 0 until n) {
            when (posList[i]) {
                'B' -> begin = i
                'E' -> {
                    out.add(obs.substring(begin, i + 1))
                    nexti = i + 1
                }
                'S' -> {
                    out.add(obs.substring(i, i + 1))
                    nexti = i + 1
                }
            }
        }
        if (nexti < n) out.add(obs.substring(nexti))
    }

    private fun splitKeepMatches(regex: Regex, text: String): List<String> {
        val result = ArrayList<String>()
        var last = 0
        for (m in regex.findAll(text)) {
            if (m.range.first > last) result.add(text.substring(last, m.range.first))
            result.add(m.value)
            last = m.range.last + 1
        }
        if (last < text.length) result.add(text.substring(last))
        return result
    }
}
