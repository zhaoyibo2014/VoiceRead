package com.voiceread.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 拉丁字母文本的整句切分与语种检测 / Sentence splitting and language detection for Latin-script text. */
class EnglishSplitterTest {
    @Test
    fun abbreviationsInitialsAndDecimalsDoNotEndASentence() {
        val text = "Mr. Harlan P. Whitcombe walked 3.5 miles to see Dr. Okafor at 9 a.m. on Tuesday. He was late."
        assertEquals(
            listOf("Mr. Harlan P. Whitcombe walked 3.5 miles to see Dr. Okafor at 9 a.m. on Tuesday.", "He was late."),
            SentenceSplitter.latinSentences(text)
        )
    }

    @Test
    fun longParagraphsBreakBetweenSentencesAndNeverInsideWords() {
        val sentence = "The lamps were lit along the whole length of the quay, and the last of the boats had come in."
        val paragraph = List(6) { sentence }.joinToString(" ")
        val segments = SentenceSplitter.splitForTts(paragraph)
        assertTrue(segments.size >= 3)
        assertTrue(segments.all { it.length <= 72 * SentenceSplitter.LATIN_LENGTH_FACTOR })
        assertTrue(segments.all { it.endsWith(".") })
        assertEquals(paragraph, segments.joinToString(" "))
    }

    @Test
    fun aSentenceLongerThanTheLimitBreaksAtClausesThenWords() {
        val clause = "and still the rain came down on the grey slate roofs of the town"
        val sentence = List(8) { clause }.joinToString(", ") + "."
        val segments = SentenceSplitter.splitForTts(sentence)
        assertTrue(segments.size > 1)
        assertTrue(segments.all { it.length <= 72 * SentenceSplitter.LATIN_LENGTH_FACTOR })
        assertEquals(sentence, segments.joinToString(" "))
    }

    @Test
    fun englishIsNotMistakenForOtherLanguages() {
        assertEquals("english", SentenceSplitter.detectLanguageCode("She would rather die than let them die alone in the Las Vegas heat, per the agreement."))
        assertEquals("english", SentenceSplitter.detectLanguageCode("Yes."))
        assertEquals("french", SentenceSplitter.detectLanguageCode("Bonjour, je suis avec vous pour une semaine dans les montagnes."))
        assertEquals("german", SentenceSplitter.detectLanguageCode("Ich bin nicht mit der Antwort zufrieden und das ist ein Problem."))
        assertEquals("chinese", SentenceSplitter.detectLanguageCode("这是一个中文句子。"))
    }

    @Test
    fun chineseTextStillUsesTheOriginalSplitter() {
        assertFalse(SentenceSplitter.isMostlyLatin("这是一个中文句子。它应该保持原来的切分方式。"))
        assertTrue(SentenceSplitter.isMostlyLatin("A plain English sentence."))
    }
}
