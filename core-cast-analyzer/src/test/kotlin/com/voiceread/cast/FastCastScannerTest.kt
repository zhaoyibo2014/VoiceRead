package com.voiceread.cast

import com.voiceread.book.EncodingDetector
import com.voiceread.book.TxtChapterIndexer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FastCastScannerTest {
    @Test
    fun testJiuYangTongTianRealNovelIndexAndCastScan() {
        val novel = File("/Users/zz/Documents/Read/九阳通天.txt")
        if (!novel.isFile) return

        val charset = EncodingDetector.detect(novel)
        assertTrue("应识别为 GB18030/GBK，实际=${charset.name()}", charset.name().contains("GB", ignoreCase = true))

        val t0 = System.currentTimeMillis()
        val indexed = TxtChapterIndexer.index(novel)
        val indexMs = System.currentTimeMillis() - t0
        println("Indexed ${indexed.title} (${indexed.author}): ${indexed.chapters.size} chapters in ${indexMs}ms")

        assertEquals("九阳通天", indexed.title)
        assertEquals("天上锦鲤", indexed.author)
        assertTrue("应识别出 2000+ 章，实际=${indexed.chapters.size}", indexed.chapters.size >= 2000)
        assertTrue("索引耗时应极快，实际=${indexMs}ms", indexMs < 3000)

        val report = FastCastScanner.scanTxtBook(novel, indexed.chapters, charset)
        println("Cast scan (${report.totalChaptersScanned} chapters) finished in ${report.elapsedMs}ms:")
        report.characters.take(12).forEach {
            println("  #${it.rankOrder} ${it.canonicalName} [${it.gender.symbol}${it.gender.displayLabel}] (${it.dialogueCount}句) - ${it.roleSummary}")
        }

        val named = report.characters.filter { it.rankOrder in 1..30 }
        assertTrue("至少应提取出 15 位主要角色", named.size >= 15)
        // 验证不存在前缀粘连伪词
        assertTrue("不应出现粘连伪词 林渊淡", named.none { it.canonicalName.startsWith("林渊") && it.canonicalName.length > 2 })
        // 验证核心男女主性别识别准确
        val linYuan = named.firstOrNull { it.canonicalName == "林渊" }
        val guShuQin = named.firstOrNull { it.canonicalName == "顾淑琴" }
        assertEquals("林渊应识别为男声", VoiceGender.MALE, linYuan?.gender)
        assertEquals("顾淑琴应识别为女声", VoiceGender.FEMALE, guShuQin?.gender)

        // 验证 Top-X=3 拆解逻辑（旁白 + 最多对话 + 第二多对话 + 其他男/女）
        val ch1Paras = TxtChapterIndexer.readChapterParagraphs(novel, indexed.chapters[0], charset)
        val scriptTop3 = FastCastScanner.parseChapterScript(ch1Paras, report.characters, topX = 3)
        val scriptTop10 = FastCastScanner.parseChapterScript(ch1Paras, report.characters, topX = 10)
        assertTrue("第1章应包含旁白与对话", scriptTop3.any { !it.isDialogue } && scriptTop3.any { it.isDialogue })
        assertTrue("Top-10 剧本应识别出林渊台词", scriptTop10.any { it.isDialogue && it.characterName.contains("林渊") })
        assertTrue("Top-10 剧本应识别出顾淑琴台词", scriptTop10.any { it.isDialogue && it.characterName.contains("顾淑琴") })

        // 验证智能男女配声不会男角配女声
        val mockVoices = listOf(
            VoiceSlotInfo("v_narr", "深夜旁白", VoiceGender.NEUTRAL, isNarratorPreferred = true),
            VoiceSlotInfo("v_m1", "霸气男主音", VoiceGender.MALE),
            VoiceSlotInfo("v_f1", "塑料叉女声", VoiceGender.FEMALE),
            VoiceSlotInfo("v_f2", "温柔师娘音", VoiceGender.FEMALE)
        )
        val assignment = AutoCastMatcher.autoAssignVoices(report.characters, topX = 5, availableVoices = mockVoices)
        assertEquals("v_narr", assignment[FastCastScanner.ID_NARRATOR])
        assertEquals("v_m1", assignment[linYuan!!.id])
        assertTrue(assignment[guShuQin!!.id] in setOf("v_f1", "v_f2"))
    }
}
