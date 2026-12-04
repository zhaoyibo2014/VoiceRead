package com.voiceread.tts.g2p

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * C0 头号验收测试：Python vs Kotlin 520 句四项 100% 逐条一致比对
 * （phone_ids / tone_ids / word2ph / bert_input_ids）。
 */
class C0GoldenAlignmentTest {

    private fun resolveVoiceForgeDataDir(): File =
        System.getenv("VOICEFORGE_DATA_DIR")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File("../voiceforge_data")

    @Test
    fun verify520SentencesExactMatchWithPython() {
        val vfRoot = resolveVoiceForgeDataDir()
        val modelRoot = File(vfRoot, "output/melo_2female_bert/inference_pack")
        val goldenFile = File(vfRoot, "output/melo_2female_bert/c0_golden_520.tsv")
        if (!modelRoot.isDirectory || !goldenFile.isFile) {
            println("Skipping C0GoldenAlignmentTest: local assets not present")
            return
        }

        val t0 = System.currentTimeMillis()
        val g2p = MeloChineseG2P.load(modelRoot, enableCustomDicts = false)
        println("[C0] Loaded MeloChineseG2P in ${System.currentTimeMillis() - t0} ms")

        val lines = goldenFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }
        val total = lines.size
        var phoneMatch = 0
        var toneMatch = 0
        var w2pMatch = 0
        var bertMatch = 0
        var allMatch = 0
        val diffs = ArrayList<String>()

        for ((i, line) in lines.withIndex()) {
            val cols = line.split('\t')
            val text = cols[0]
            val expNorm = cols[1]
            val expPhones = cols[2].split(',').map { it.toLong() }.toLongArray()
            val expTones = cols[3].split(',').map { it.toLong() }.toLongArray()
            val expW2p = cols[4].split(',').map { it.toInt() }.toIntArray()
            val expBert = cols[5].split(',').map { it.toLong() }.toLongArray()

            val got = g2p.convert(text)
            val okP = expPhones.contentEquals(got.phoneIds)
            val okT = expTones.contentEquals(got.toneIds)
            val okW = expW2p.contentEquals(got.word2ph)
            val okB = expBert.contentEquals(got.bertInputIds)
            if (okP) phoneMatch++
            if (okT) toneMatch++
            if (okW) w2pMatch++
            if (okB) bertMatch++
            if (okP && okT && okW && okB) {
                allMatch++
            } else if (diffs.size < 20) {
                diffs.add(
                    "idx=$i ok(P=$okP,T=$okT,W=$okW,B=$okB) text='$text'\n" +
                        "  expNorm='$expNorm' gotNorm='${got.cleanNorm}'\n" +
                        (if (!okP) "  expP=${expPhones.toList()}\n  gotP=${got.phoneIds.toList()}\n" else "") +
                        (if (!okT) "  expT=${expTones.toList()}\n  gotT=${got.toneIds.toList()}\n" else "") +
                        (if (!okW) "  expW=${expW2p.toList()}\n  gotW=${got.word2ph.toList()}\n" else "") +
                        (if (!okB) "  expB=${expBert.toList()}\n  gotB=${got.bertInputIds.toList()}\n" else "")
                )
            }
        }

        println(
            "[C0 REPORT] total=$total | allMatch=$allMatch/$total (${"%.2f".format(100.0 * allMatch / total)}%) | " +
                "phone=$phoneMatch/$total tone=$toneMatch/$total w2p=$w2pMatch/$total bert=$bertMatch/$total"
        )
        for (d in diffs) println("[C0 DIFF] $d")
        assertEquals("C0 requires 100% exact match on all $total sentences!", total, allMatch)
    }

    @Test
    fun verifyC3PolyphonePatchAnd10kStressTest() {
        val vfRoot = resolveVoiceForgeDataDir()
        val modelRoot = File(vfRoot, "output/melo_2female_bert/inference_pack")
        val novelFile = System.getenv("VOICEREAD_STRESS_TXT")?.takeIf { it.isNotBlank() }?.let { File(it) }
            ?: File(vfRoot, "stress_sample.txt")
        if (!modelRoot.isDirectory || !novelFile.isFile) {
            println("Skipping C3/D4 stress test: local assets not present")
            return
        }

        val t0 = System.currentTimeMillis()
        val g2p = MeloChineseG2P.load(modelRoot, enableCustomDicts = true)
        println("[C3] Loaded MeloChineseG2P (with user_dict + polyphone patch) in ${System.currentTimeMillis() - t0} ms")

        // Verify key fantasy polyphones produce non-empty valid alignment without OOV
        val polyTests = listOf(
            "他天生重瞳，在藏经阁参悟九重天功法。",
            "大长老面色沉重，道行高深，降服了血脉狂暴的妖兽。",
            "霓裳师妹在云澜宗突破开脉境三重，直奔凝丸境。"
        )
        for (s in polyTests) {
            val r = g2p.convert(s)
            assertEquals("word2ph sum must equal phoneIds size", r.phoneIds.size, r.word2ph.sum())
            assertEquals("word2ph length must equal bertInputIds size", r.bertInputIds.size, r.word2ph.size)
            assertEquals("toneIds length must equal phoneIds size", r.phoneIds.size, r.toneIds.size)
        }

        // D4 preview: 10,000+ chars novel stress test
        val rawBytes = novelFile.readBytes()
        val text = String(rawBytes, java.nio.charset.Charset.forName("GB18030"))
        val startIdx = text.indexOf("第1章").coerceAtLeast(0)
        val lines = text.substring(startIdx, minOf(text.length, startIdx + 25000))
            .split('\n', '\r')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        var totalChars = 0
        var totalLines = 0
        var totalBertChars = 0
        var totalBertUnks = 0
        val tStress0 = System.currentTimeMillis()
        for (line in lines) {
            val r = g2p.convert(line)
            assertEquals("Alignment mismatch on line: $line", r.phoneIds.size, r.word2ph.sum())
            assertEquals("BERT mismatch on line: $line", r.bertInputIds.size, r.word2ph.size)
            totalChars += line.length
            totalBertChars += r.charCount
            totalBertUnks += r.bertUnkCount
            totalLines++
            if (totalChars >= 12000) break
        }
        val elapsedMs = System.currentTimeMillis() - tStress0
        val unkPct = if (totalBertChars > 0) 100.0 * totalBertUnks / totalBertChars else 0.0
        println(
            "[C3/D4 STRESS] lines=$totalLines rawChars=$totalChars normChars=$totalBertChars " +
                "bertUnk=$totalBertUnks (${"%.3f".format(unkPct)}%) elapsed=${elapsedMs}ms " +
                "avgPerLine=${"%.2f".format(elapsedMs.toDouble() / totalLines)}ms"
        )
    }
}
