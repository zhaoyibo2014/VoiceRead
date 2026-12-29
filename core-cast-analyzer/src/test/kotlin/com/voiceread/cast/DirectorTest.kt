package com.voiceread.cast

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DirectorTest {
    @get:Rule val temp = TemporaryFolder()
    private val people = listOf(
        CharacterProfile("a", 1, "陆川", "", VoiceGender.MALE, 3, 1, ""),
        CharacterProfile("b", 2, "沈若兰", "", VoiceGender.FEMALE, 2, 1, "")
    )

    @Test fun allDirectorModelsHaveUniqueFilesAndExactByteCounts() {
        assertEquals(3, DirectorModel.entries.map { it.installedAt(temp.root) }.distinct().size)
        assertTrue(DirectorModel.DETAILED.size > Int.MAX_VALUE)
        assertEquals("director_qwen3_06b", DirectorModel.LIGHT.id)
        for (model in DirectorModel.entries) {
            assertEquals(64, model.sha256.length)
            assertThrows(IllegalArgumentException::class.java) { model.verify(temp.newFile()) }
        }
    }

    @Test fun onlyChangesSpeakerAndHonorsUnknownAndExplicitTags() {
        val script = FastCastScanner.parseChapterScript(listOf("陆川问：“你来吗？”", "“当然。”"), people, 3)
        var calls = 0
        val result = DialogueDirector.refine(script, people) { prompt, n ->
            calls++
            assertEquals(2, n)
            assertTrue(prompt.contains("★“当然。”"))
            if (prompt.contains("A 沈若兰")) 0 else 1
        }
        assertEquals(1, calls)
        assertEquals(listOf("a","b"), result.filter { it.isDialogue }.map { it.characterId })
        assertEquals(script.map { it.text }, result.map { it.text })
        assertEquals(script, DialogueDirector.refine(script, people) { _, _ -> -1 })
    }

    @Test fun explicitSpeakersAndAddressedQuestionsNeverNeedInference() {
        val lines = FastCastScanner.parseChapterScript(listOf(
            "陆川问：“沈若兰，你想吃什么？”", "“面条。”", "“我也想吃。”陆川说。"
        ), people, 3)
        val result = DialogueDirector.refine(lines, people) { _, _ -> error("explicit attribution") }
        assertEquals(listOf("a", "b", "a"), result.filter { it.isDialogue }.map { it.characterId })
    }

    @Test fun interruptedBooksResumeWithoutOverwritingPublishedScriptOrRescanning() {
        val store = BookScriptStore(temp.root)
        val source = { i: Int -> listOf("陆川说：“第${i}章。”") }
        store.prepare(people, 3, source)
        assertEquals(BookScriptStore.RULES, store.activeMode)
        val old = store.read(1)
        assertEquals("a", old!!.last().characterId)
        val changed = people.map { it.copy(id = "new_" + it.id) }
        assertThrows(IllegalStateException::class.java) {
            store.prepare(changed, 3, { if (it == 1) error("paused") else source(it) })
        }
        assertEquals(1, store.savedProgress(BookScriptStore.RULES))
        assertEquals(old, store.read(1))
        val visited = mutableListOf<Int>()
        store.prepare(changed, 3, { visited.add(it); source(it) })
        assertEquals(listOf(1, 2), visited)
        assertEquals("new_a", BookScriptStore(temp.root).read(1)!!.last().characterId)
        store.prepare(changed, 3, { error("already prepared") })
    }
}
