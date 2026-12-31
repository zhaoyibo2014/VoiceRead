package com.voiceread.desktop

import com.voiceread.desktop.VoiceMode.*
import java.io.File
import javax.sound.sampled.AudioSystem
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class MiliTest {
    @get:Rule val temp = TemporaryFolder()

    private fun chapter() = temp.newFile("末班船.txt").apply {
        writeText(requireNotNull(MiliTest::class.java.getResource("/ferry.txt")).readText())
    }

    @Test fun defaultsAndOldSelectionsSurviveSwitches() {
        fun library() = Library(temp.root)
        assertEquals(CAST, library().voiceMode())
        library().put("model" to "pack")
        assertEquals(DUAL, library().voiceMode())
        library().put("model" to "")
        assertEquals(WINDOWS, library().voiceMode())
        library().put("model" to "pack", "voiceMode" to CAST.name)
        for (mode in VoiceMode.entries) {
            library().put("voiceMode" to mode.name)
            assertEquals(mode, library().voiceMode())
            assertEquals("pack", library().get("model"))
        }
        assertFalse(LINXI.usesMili("Good morning."))
        assertFalse(WINDOWS.usesMili("早上好。"))
        assertTrue(LUCHUAN.usesMili("早上好。"))
    }

    @Test fun rolesBeforeAndAfterAnalysis() {
        val source = chapter()
        repeat(2) {
            val book = Book.open(source, temp.root)
            val script = book.script(0)
            val voices = script.map { book.voice(it, CAST) }
            assertEquals(listOf(LINXI,LINXI,LINXI,SUQING,LINXI,LUCHUAN,LINXI,LINXI,SUQING,
                LINXI,LUCHUAN,LINXI,LINXI,LINXI,SUQING,LINXI,LUCHUAN,LINXI,LINXI), voices)
            assertEquals(12, voices.zipWithNext().count { (a,b) -> a != b })
            assertTrue(script.all { book.voice(it, LUCHUAN) == LUCHUAN })
            if (it == 0) book.analyze(null, null, {}, {})
        }
    }

    @Test fun localizedVoices() {
        for (language in Language.entries) {
            val messages = Messages(language)
            val labels = listOf(LINXI, SUQING, LUCHUAN).map { messages.template(it.label) }
            assertEquals(3, labels.distinct().size)
            assertTrue(labels.all { it in messages.template(Ui.MILI_HINT) })
            assertTrue(messages.template(Ui.MILI_DEFAULT).contains(messages.template(Ui.PER_CHARACTER)))
        }
    }

    @Test fun nativeChapterAndColdCache() {
        val runtime = System.getenv("VOICEREAD_MILI_DIR")
        assumeTrue(runtime != null)
        val book = Book.open(chapter(), temp.root)
        val lines = book.script(0)
        fun render(voices: Voices) = lines.map { line ->
            voices.wav(line.text, 0, "", book.voice(line, CAST))
        }
        var samples = 0L
        val files = Voices(temp.root, File(runtime!!)).use { voices ->
            verifyMiliAudio(voices)
            render(voices).also { audio ->
                for (wav in audio) AudioSystem.getAudioInputStream(wav).use {
                    assertEquals(24000f, it.format.sampleRate, 0f)
                    assertTrue(it.frameLength > 1000)
                    samples += it.frameLength
                }
            }
        }
        // A missing runtime on replay guarantees that no inference was used.
        Voices(temp.root, File(temp.root,"missing")).use { assertEquals(files, render(it)) }
        println("Mili chapter: " + lines.size + " WAVs, " + samples + " frames, all cached")
    }
}
