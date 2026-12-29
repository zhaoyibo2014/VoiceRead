package com.voiceread.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChineseSpeechTest {
    private val people = listOf("陈路", "苏若兰", "江明", "欧阳晴川").mapIndexed { i, n ->
        CharacterProfile(n, i + 1, n, "", VoiceGender.NEUTRAL, 2, 1, "")
    }

    private fun speakers(vararg paragraphs: String) =
        FastCastScanner.parseChapterScript(paragraphs.toList(), people, 5)
            .filter { it.isDialogue }.map { it.characterId }

    @Test fun actorIsNotThePersonBeingWatchedOrAddressed() {
        assertEquals(listOf("陈路"), speakers("陈路望着苏若兰，语气坚定：“我自己去。”"))
        assertEquals(listOf("苏若兰"), speakers("苏若兰交代江明：“记得关门。”"))
        assertEquals(listOf("江明"), speakers("江明微微皱眉，目光落在陈路和苏若兰身上，转头对陈路说：", "“先等等！”"))
        assertEquals(listOf("苏若兰"), speakers("陈路点点头，苏若兰看向江明，问道：“你呢？”"))
        assertEquals(listOf("苏若兰"), speakers("陈路的朋友苏若兰笑道：“行。”"))
        assertEquals(listOf("江明"), speakers("“还早。”江明看着陈路说道。"))
    }

    @Test fun extractsShortNamesAndCompoundSurnamesWithoutActionSuffixes() {
        val sample = listOf("陈路平静地说：“再见。”", "陈路停顿了下，说：“我先走。”",
            "欧阳晴川：“明天见。”", "苏若兰看向陈路：“一路平安！”", "林初一交代江明：“去接他。”")
        val names = FastCastScanner.scanChapters(1) { sample.joinToString("\n") }
            .characters.filter { it.rankOrder in 1..30 }.map { it.canonicalName }
        assertEquals(setOf("陈路", "欧阳晴川", "苏若兰", "林初一"), names.toSet())
    }

    @Test fun nextReactionDoesNotStealThePreviousSpeakersLine() {
        assertEquals(listOf("苏若兰"), speakers("苏若兰看着陈路，轻轻点头。", "“我同意。”", "江明皱了皱眉。"))
        assertEquals(listOf("江明"), speakers("苏若兰望着陈路，忽然开口。", "“我来吧。”", "江明抢先说道。"))
    }

    @Test fun boundedScanKeepsAdjacentQuotesAndNewlinesSeparate() {
        val text = "陈路说：\n「再见。」苏若兰问：“几时回？”\n“明天。”\n江明答道。"
        val cast = FastCastScanner.scanChapters(1) { text }.characters.filter { it.rankOrder in 1..30 }
        assertEquals(mapOf("陈路" to 1, "苏若兰" to 1, "江明" to 1),
            cast.associate { it.canonicalName to it.dialogueCount })
    }

    @Test fun quotedTermsAreNarrationAndDoNotAdvanceTheDialogue() {
        val para = "陈路把名为“漫游”的船票放下，苏若兰问：“在哪里登船？”"
        val lines = FastCastScanner.parseChapterScript(listOf(para), people, 5)
        assertTrue(lines.any { !it.isDialogue && it.text.contains("“漫游”") })
        assertEquals(listOf("苏若兰"), lines.filter { it.isDialogue }.map { it.characterId })
        assertTrue(speakers("他望着“春天”两个字发呆。").isEmpty())
    }
}
