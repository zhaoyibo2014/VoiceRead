package com.voiceread.cast

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DialogueRoutingTest {
    private val people = listOf(
        CharacterProfile("a", 1, "陆川", "", VoiceGender.MALE, 3, 1, ""),
        CharacterProfile("b", 2, "沈若兰", "", VoiceGender.FEMALE, 2, 1, "")
    )

    private fun speakers(vararg paragraphs: String) =
        FastCastScanner.parseChapterScript(paragraphs.toList(), people, 3)
            .filter { it.isDialogue }.map { it.characterId }

    @Test fun recognizesCommonSpeechVerbsAndSameLineAttributions() {
        val text = "陆川说：“早上好。”\n“你好。”沈若兰答道。"
        val report = FastCastScanner.scanChapters(1) { text }
        val named = report.characters.filter { it.rankOrder in 1..30 }.map { it.canonicalName }
        assertEquals(setOf("陆川", "沈若兰"), named.toSet())
    }

    @Test fun usesTheSpeakerOfEachQuoteRatherThanTheWholeParagraph() {
        assertEquals(listOf("a", "b"), speakers("陆川问：“你来吗？”沈若兰答道：“当然。”"))
        assertEquals(listOf("a", "b"), speakers("“天亮了。”陆川说。“出发吧。”沈若兰说。"))
        assertEquals(listOf("a", "a"), speakers("“快走，”陆川说，“雨要来了。”"))
    }

    @Test fun distinguishesTheAddresseeAndAlternatesUntaggedReplies() {
        assertEquals(listOf("a", "b", "a", "b"), speakers(
            "陆川对沈若兰说：“出发吧。”", "沈若兰回答：“等一等。”", "“怎么了？”", "“下雨了。”"
        ))
        assertEquals(listOf("a"), speakers("“你好！”陆川对沈若兰说。"))
        assertEquals(listOf("a"), speakers("陆川对沈若兰说：", "“你好！”"))
        assertEquals(listOf("a"), speakers("“你好！”", "陆川对沈若兰说。"))
        assertEquals(listOf("a"), speakers("沈若兰抬头。“我来了！”陆川喊道。"))
    }

    @Test fun singleVoiceKeepsNarrationAndPunctuationTogether() {
        val text = "陆川说：“好。”"
        val script = FastCastScanner.parseChapterScript(listOf(text), people, 1)
        assertTrue(script.all { !it.isDialogue && it.characterId == FastCastScanner.ID_NARRATOR })
        assertEquals(text, script.joinToString("") { it.text })
    }

    @Test fun avoidsCollisionsAcrossVoicePoolsAndRespectsManualNarrator() {
        val voices = listOf(
            VoiceSlotInfo("v0", "0", VoiceGender.FEMALE, true),
            VoiceSlotInfo("v1", "1", VoiceGender.FEMALE),
            VoiceSlotInfo("v2", "2", VoiceGender.FEMALE)
        )
        val cast = AutoCastMatcher.autoAssignVoices(people, 3, voices)
        assertEquals(3, listOf(cast["narrator"], cast["a"], cast["b"]).distinct().size)
        val manual = mapOf("narrator" to "v1")
        val two = AutoCastMatcher.autoAssignVoices(people, 3, voices.take(2), manual)
        assertEquals("v1", two["narrator"])
        assertNotEquals(two["narrator"], two["a"])
        assertNotEquals(two["a"], two["b"])
        val unknown = AutoCastMatcher.autoAssignVoices(listOf(people[0].copy(gender = VoiceGender.NEUTRAL)), 2, voices)
        assertNotEquals(unknown["narrator"], unknown["a"])
    }
}
