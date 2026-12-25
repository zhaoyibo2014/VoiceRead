package com.voiceread.cast

import com.voiceread.book.L10n
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 英文对话的角色识别与台词归属 / Character detection and dialogue attribution on English text. */
class EnglishCastScannerTest {
    @Before
    fun useEnglishLabels() {
        L10n.override = "en"
    }

    @After
    fun resetLabels() {
        L10n.override = null
    }

    private val chapterOne = """
The ferry was late again, and Anna Reyes had run out of patience somewhere around the second hour.
“It was supposed to be here at four,” said Anna, checking her watch for the ninth time.
“It is always supposed to be here at four,” Marcus replied. He did not look up from his newspaper.
“That isn't an answer.”
“It's the only one I have.”
Mrs. Whitlow came down the pier with a basket on her arm. “You two will catch your death out here,” she said. “Come up to the house.”
“We're waiting for the ferry,” Marcus said, turning a page.
“The ferry,” said Mrs. Whitlow, “left from the other dock an hour ago.”
Anna stared at her. “The other dock?”
“There are two, dear.”
Marcus folded the newspaper very carefully. “Nobody thought to mention this?” he asked Anna.
“Don't look at me,” she snapped. “You bought the tickets.”
“Tickets, please,” said the old man.
""".trim()

    private val chapterTwo = """
By morning the wind had dropped. Anna found Marcus in the kitchen, arguing with the stove.
“It won't light,” Marcus muttered.
“Have you tried the gas?” asked Anna.
Mrs. Whitlow laughed from the doorway. “Thirty years I've had that stove,” she said, “and it has never once listened to a man.”
“Is the ferry running?” Anna asked.
“At four,” said Mrs. Whitlow. “From the other dock.”
Later Marcus said, “I am never buying tickets again.”
""".trim()

    private fun scan(): CastScanReport {
        val chapters = listOf(chapterOne, chapterTwo)
        return FastCastScanner.scanChapters(chapters.size) { chapters[it] }
    }

    @Test
    fun findsNamedSpeakersAndTheirGender() {
        val named = scan().characters.filter { it.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED }
        val byName = named.associateBy { it.canonicalName }
        assertTrue("found: ${byName.keys}", byName.keys.containsAll(listOf("Anna", "Marcus", "Mrs. Whitlow")))
        assertEquals(VoiceGender.FEMALE, byName.getValue("Anna").gender)
        assertEquals(VoiceGender.MALE, byName.getValue("Marcus").gender)
        assertEquals(VoiceGender.FEMALE, byName.getValue("Mrs. Whitlow").gender)
    }

    @Test
    fun attributesDialogueToTheRightSpeaker() {
        // the app stores characters without aliases, so the script parser must cope without them
        val cast = scan().characters.map { it.copy(aliases = emptyList()) }
        val script = FastCastScanner.parseChapterScript(chapterOne.split("\n"), cast, topX = 10)
        fun speakerOf(fragment: String): String =
            script.first { it.isDialogue && it.text.contains(fragment) }.characterName

        assertEquals("Anna", speakerOf("supposed to be here at four,"))
        assertEquals("Marcus", speakerOf("always supposed"))
        assertEquals("Anna", speakerOf("That isn't an answer"))          // unattributed, alternating
        assertEquals("Marcus", speakerOf("the only one I have"))
        assertEquals("Mrs. Whitlow", speakerOf("catch your death"))      // "she said" after a named lead-in
        assertEquals("Mrs. Whitlow", speakerOf("left from the other dock")) // split quotation
        assertEquals("Anna", speakerOf("The other dock?"))
        assertEquals("Marcus", speakerOf("Nobody thought"))              // "he asked Anna" is not Anna
        assertEquals("Anna", speakerOf("You bought the tickets"))
        assertEquals("Other male (the old man)", speakerOf("Tickets, please"))
        assertTrue(script.any { !it.isDialogue && it.characterId == FastCastScanner.ID_NARRATOR })
    }

    @Test
    fun singleVoiceModeKeepsParagraphsWhole() {
        val cast = scan().characters
        val script = FastCastScanner.parseChapterScript(chapterOne.split("\n"), cast, topX = 1)
        assertTrue(script.all { it.characterId == FastCastScanner.ID_NARRATOR && !it.isDialogue })
        // the quotation and its attribution stay in one line, quotation marks included
        assertTrue(script.any { it.text.contains("“It was supposed to be here at four,” said Anna") })
    }

    @Test
    fun autoCastingMatchesVoicesByGender() {
        val report = scan()
        val voices = listOf(
            VoiceSlotInfo("v_narr", "Narrator", VoiceGender.NEUTRAL, isNarratorPreferred = true),
            VoiceSlotInfo("v_m1", "Male lead", VoiceGender.MALE),
            VoiceSlotInfo("v_f1", "Female one", VoiceGender.FEMALE),
            VoiceSlotInfo("v_f2", "Female two", VoiceGender.FEMALE)
        )
        val assignment = AutoCastMatcher.autoAssignVoices(report.characters, topX = 5, availableVoices = voices)
        val byName = report.characters.associateBy { it.canonicalName }
        assertEquals("v_narr", assignment[FastCastScanner.ID_NARRATOR])
        assertEquals("v_m1", assignment[byName.getValue("Marcus").id])
        assertTrue(assignment[byName.getValue("Anna").id] in setOf("v_f1", "v_f2"))
        // with no voices saved yet, nothing is assigned and nothing crashes
        assertTrue(AutoCastMatcher.autoAssignVoices(report.characters, 5, emptyList()).isEmpty())
    }

    @Test
    fun chineseBooksStillUseTheChineseScanner() {
        L10n.override = "zh"
        val chapter = listOf(
            "少年名叫林渊。他今年十六岁，是青云宗的外门弟子。",
            "她名为顾淑琴，是林渊的师娘。顾淑琴柔声道：“渊儿，随我来。”",
            "“师娘，我明白。”林渊点头道。"
        )
        val report = FastCastScanner.scanChapters(1) { chapter.joinToString("\n") }
        val names = report.characters.map { it.canonicalName }
        assertEquals("旁白", names.first())
        assertTrue("found: $names", names.containsAll(listOf("林渊", "顾淑琴")))
        assertEquals(VoiceGender.FEMALE, report.characters.first { it.canonicalName == "顾淑琴" }.gender)
        val script = FastCastScanner.parseChapterScript(chapter, report.characters, topX = 5)
        assertTrue(script.any { it.isDialogue && it.characterName == "顾淑琴" && it.text.contains("随我来") })
    }

    @Test
    fun labelsFollowTheUiLanguage() {
        val english = scan().characters.first().canonicalName
        L10n.override = "zh"
        val chinese = scan().characters.first().canonicalName
        assertEquals("Narrator", english)
        assertEquals("旁白", chinese)
    }
}
