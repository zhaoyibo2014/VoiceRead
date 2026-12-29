package com.voiceread.app

import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.applyCast
import com.voiceread.app.service.ModelPackCategory
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.cast.DirectorModel
import com.voiceread.app.ui.screens.ModelGroup
import com.voiceread.cast.ScriptLine
import org.junit.Assert.*
import org.junit.Test

class ModelGroupsTest {
    @Test fun speechIsSeparateFromDirectorAndRecordingTools() {
        val categories = ModelPackCategory.entries.groupBy(ModelGroup::of)
        assertEquals(listOf(ModelPackCategory.TTS_CORE), categories[ModelGroup.SPEECH])
        assertEquals(listOf(ModelPackCategory.AI_DIRECTOR), categories[ModelGroup.DIRECTOR])
        assertEquals(setOf(ModelPackCategory.AUDIO_PURIFY, ModelPackCategory.ASR_ICL),
            categories.getValue(ModelGroup.RECORDING).toSet())
    }

    @Test fun directorDownloadsAreOptionalAndIndependentOfSpeech() {
        val packs = ModelDownloadManager.directorPacks()
        assertEquals(DirectorModel.entries.map { it.id }, packs.map { it.id })
        for ((model, pack) in DirectorModel.entries.zip(packs)) {
            assertEquals(ModelGroup.DIRECTOR, ModelGroup.of(pack.category))
            assertFalse(pack.isRequired)
            val file = pack.files.single()
            assertEquals("director/${model.fileName}", file.relativePath)
            assertEquals(model.url, file.primaryUrl)
            assertEquals(model.size, file.minBytes)
            assertEquals(model.sha256, file.sha256)
        }
    }

    @Test fun savedSpeakersFollowCurrentCastSizeAndNeverChangeTheText() {
        val cast = listOf(
            BookCharacterEntity("book", "narrator", 0, "Narrator", "", "NEUTRAL", 0, 1, ""),
            BookCharacterEntity("book", "a", 1, "Alice", "", "FEMALE", 4, 1, ""),
            BookCharacterEntity("book", "b", 2, "Bob", "", "MALE", 3, 1, ""),
            BookCharacterEntity("book", "other_male", 998, "Others", "", "MALE", 0, 1, "")
        )
        val saved = listOf("narrator", "a", "b", "unknown").mapIndexed { i, id ->
            ScriptLine(i, i, "Line $i", i > 0, id, "", "en")
        }
        val solo = saved.applyCast(cast, 1)
        assertTrue(solo.all { it.characterId == "narrator" && !it.isDialogue })
        assertEquals(saved.map { it.text }, solo.map { it.text })
        assertEquals(listOf("narrator", "a", "other_male", "narrator"), saved.applyCast(cast, 2).map { it.characterId })
        assertEquals("Bob", saved.applyCast(cast, 3)[2].characterName)
    }
}
