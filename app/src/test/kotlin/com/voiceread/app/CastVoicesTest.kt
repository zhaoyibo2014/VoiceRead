package com.voiceread.app

import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.data.mergeRescan
import com.voiceread.app.data.toDomain
import com.voiceread.app.data.withPlayableVoices
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CastVoicesTest {
    private val stored = listOf(
        BookCharacterEntity("book", "narrator", 0, "Narrator", "", "NEUTRAL", 0, 1, "", "v0"),
        BookCharacterEntity("book", "a", 1, "Alice", "", "FEMALE", 4, 1, "", "v1"),
        BookCharacterEntity("book", "b", 2, "Bob", "", "MALE", 3, 1, "", "v0")
    )

    private fun voices(vararg ids: String) = ids.map {
        VoiceProfileEntity(it, it, "FEMALE", 0f, sourceType = "MIC", dirPath = "", cleanWavPath = "", rawWavPath = "")
    }

    @Test fun switchingEnginesResolvesIncompatibleAssignmentsWithoutOverwritingThem() {
        val remapped = stored.withPlayableVoices(voices("x", "y", "z"), 3)
        assertEquals(setOf("x", "y", "z"), remapped.map { it.assignedVoiceId }.toSet())
        assertEquals(stored, stored.withPlayableVoices(voices("v0", "v1"), 3))
        assertTrue(stored.withPlayableVoices(emptyList(), 3).all { it.assignedVoiceId.isEmpty() })
        assertTrue(stored.withPlayableVoices(voices("only"), 3).all { it.assignedVoiceId == "only" })
    }

    @Test fun addingRolesKeepsManualAssignmentsAndFillsMissingOnes() {
        val missing = stored.map { if (it.characterId == "b") it.copy(assignedVoiceId = "deleted") else it }
        val choices = voices("v0", "v1", "v2")
        val small = missing.withPlayableVoices(choices, 2)
        assertEquals("v1", small[1].assignedVoiceId)
        assertEquals(listOf("v0", "v1", "v2"), missing.withPlayableVoices(choices, 3).map { it.assignedVoiceId })
    }

    @Test fun rescanningPreservesStableIdsForLineOverridesWhenRanksChange() {
        val refreshed = listOf(
            stored[0].toDomain().copy(canonicalName = "旁白"),
            stored[2].toDomain().copy(id = "new_b", rankOrder = 1),
            stored[1].toDomain().copy(id = "new_a", rankOrder = 2)
        )
        val merged = mergeRescan("book", stored, refreshed)
        assertEquals(listOf("narrator", "b", "a"), merged.map { it.characterId })
        assertEquals(listOf("v0", "v0", "v1"), merged.map { it.assignedVoiceId })
        assertEquals(listOf(0, 1, 2), merged.map { it.rankOrder })
        val unmatched = mergeRescan("book", stored, refreshed.dropLast(1)).single { it.characterId == "a" }
        assertTrue(unmatched.rankOrder !in 1..30)
        assertEquals("v1", unmatched.assignedVoiceId)
    }
}
