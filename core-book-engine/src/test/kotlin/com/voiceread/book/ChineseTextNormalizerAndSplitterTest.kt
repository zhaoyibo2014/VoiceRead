package com.voiceread.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChineseTextNormalizerAndSplitterTest {

    @Test
    fun normalizesNumbersChaptersPercentTimeAndStripsOovPunctuation() {
        assertEquals("第两千零三十四章，风起青萍", ChineseTextNormalizer.normalizeForTts("第2034章：风起青萍"))
        assertEquals("二零二六年十二点三十分，准确率达到百分之九十八点五！", ChineseTextNormalizer.normalizeForTts("2026年12:30，准确率达到98.5%！"))
        assertEquals("速度提升了三点五倍，她说，真的吗？", ChineseTextNormalizer.normalizeForTts("速度提升了3.5倍——她说：“真的吗？”"))
        assertEquals("", ChineseTextNormalizer.normalizeForTts("******"))
        assertEquals("", ChineseTextNormalizer.normalizeForTts("======"))
        assertEquals("记得明天早起", ChineseTextNormalizer.normalizeForTts("PS: 【记得明天早起】"))
    }

    @Test
    fun removesSherpaMeloOovCharacters() {
        val sample = "“夜色渐深……”他低声道——『98.5%』的概率：《青莲记》第12章！"
        val norm = ChineseTextNormalizer.normalizeForTts(sample)
        val forbidden = listOf('“', '”', '—', '…', '%', '：', '『', '』', '《', '》')
        for (ch in forbidden) {
            assertFalse("Normalized text should not contain OOV char '$ch': $norm", ch in norm)
        }
        assertTrue(norm.contains("百分之九十八点五"))
        assertTrue(norm.contains("第十二章"))
    }

    @Test
    fun splitsLongLineUnder58CharsAndKeepsMediumSentenceIntact() {
        // 36 字完整长句不再被腰斩
        val medium = "家族大堂内挂满了白绫，一众族人们穿着孝服，低头哀悼，气氛悲伤而又沉重。"
        val mediumChunks = SentenceSplitter.splitForCustomVitsWithPauses(
            text = medium,
            maxChars = SentenceSplitter.MAX_CHARS_CUSTOM_VITS,
            isParagraphEnd = true
        )
        assertEquals(1, mediumChunks.size)
        assertEquals(SentenceSplitter.PAUSE_PARAGRAPH_OR_QUOTE_MS, mediumChunks[0].pauseAfterMs)

        // 超过 58 字的极长句仍安全切分
        val veryLong = "窗外的风轻轻吹过树梢，细雨顺着青瓦缓缓滑落，屋里的灯火微微摇曳，他在案前停笔沉思片刻，回想起这些年在山中修炼的点点滴滴，终于长叹一声下定了决心。"
        val chunks = SentenceSplitter.splitForCustomVitsWithPauses(
            text = veryLong,
            maxChars = SentenceSplitter.MAX_CHARS_CUSTOM_VITS,
            isParagraphEnd = true,
            isDialogueEnd = false
        )
        assertTrue("Expected multiple chunks for very long sentence", chunks.size >= 2)
        for (c in chunks) {
            assertTrue("Chunk length ${c.text.length} exceeded 58: ${c.text}", c.text.length <= 58)
        }
        assertEquals(SentenceSplitter.PAUSE_COMMA_MS, chunks.first().pauseAfterMs)
        assertEquals(SentenceSplitter.PAUSE_PARAGRAPH_OR_QUOTE_MS, chunks.last().pauseAfterMs)

        // 极短独立段采用柔和停顿而非 480ms 重停顿
        val shortPara = SentenceSplitter.splitForCustomVitsWithPauses("青山镇。", isParagraphEnd = true)
        assertEquals(SentenceSplitter.PAUSE_SHORT_PARAGRAPH_MS, shortPara[0].pauseAfterMs)
    }

    @Test
    fun detectsChapterHeadingAndEllipsisPause() {
        val headingChunks = SentenceSplitter.splitForCustomVitsWithPauses("第108章 破晓时分")
        assertEquals(1, headingChunks.size)
        assertEquals(SentenceSplitter.PAUSE_CHAPTER_TITLE_MS, headingChunks[0].pauseAfterMs)

        val ellipsisChunks = SentenceSplitter.splitForCustomVitsWithPauses("他张了张嘴，却什么也没说……")
        assertEquals(1, ellipsisChunks.size)
        assertEquals(SentenceSplitter.PAUSE_ELLIPSIS_OR_DASH_MS, ellipsisChunks[0].pauseAfterMs)
    }
}
