package com.voiceread.app.data

import com.voiceread.cast.AutoCastMatcher
import com.voiceread.cast.CharacterProfile
import com.voiceread.cast.FastCastScanner
import com.voiceread.cast.VoiceGender
import com.voiceread.cast.VoiceSlotInfo

// Engine changes and missing recordings must not erase the user's saved choices.
internal fun List<BookCharacterEntity>.withPlayableVoices(
    voices: List<VoiceProfileEntity>,
    topX: Int
): List<BookCharacterEntity> {
    if (voices.firstOrNull()?.id == com.voiceread.tts.MiliVoice.LINXI.id) {
        return map { it.copy(assignedVoiceId = it.miliVoice(keepManual = true).id) }
    }
    val saved = associate { it.characterId to it.assignedVoiceId }
    val assigned = AutoCastMatcher.autoAssignVoices(
        map { it.toDomain() }, topX, voices.map { it.toSlotInfo() }, saved
    )
    return map { it.copy(assignedVoiceId = assigned[it.characterId].orEmpty()) }
}

internal fun CharacterProfile.toEntity(bookId: String) = BookCharacterEntity(
    bookId = bookId, characterId = id, rankOrder = rankOrder, canonicalName = canonicalName,
    roleSummary = roleSummary, gender = gender.name, dialogueCount = dialogueCount,
    chaptersAppeared = chaptersAppeared, sampleLine = sampleLine, colorHex = colorHex
)

// Ranks can change between scans. Reuse IDs so line corrections and voice choices
// still point to the same person. Keep unmatched entries outside the active ranks.
internal fun mergeRescan(
    bookId: String,
    previous: List<BookCharacterEntity>,
    detected: List<CharacterProfile>
): List<BookCharacterEntity> {
    val oldById = previous.associateBy { it.characterId }.toMutableMap()
    val named = previous.filter { it.rankOrder in 1..(FastCastScanner.MAX_TOP_NAMED + 1) }
        .associateBy { it.canonicalName }
    val updated = detected.map { cp ->
        val priorId = if (cp.rankOrder in 1..FastCastScanner.MAX_TOP_NAMED) named[cp.canonicalName]?.characterId else cp.id
        val old = priorId?.let { oldById.remove(it) }
        val row = cp.toEntity(bookId)
        if (old == null) row else row.copy(
            characterId = old.characterId, gender = old.gender, assignedVoiceId = old.assignedVoiceId
        )
    }
    return updated + oldById.values.map { it.copy(rankOrder = FastCastScanner.MAX_TOP_NAMED + 1) }
}

internal fun VoiceProfileEntity.toSlotInfo(): VoiceSlotInfo = VoiceSlotInfo(
    voiceId = id,
    customName = customName,
    gender = runCatching { VoiceGender.valueOf(gender) }.getOrDefault(VoiceGender.NEUTRAL),
    isNarratorPreferred = isNarratorPreferred
)

internal fun BookCharacterEntity.toDomain(): CharacterProfile = CharacterProfile(
    id = characterId,
    rankOrder = rankOrder,
    canonicalName = canonicalName,
    roleSummary = roleSummary,
    gender = runCatching { VoiceGender.valueOf(gender) }.getOrDefault(VoiceGender.NEUTRAL),
    dialogueCount = dialogueCount,
    chaptersAppeared = chaptersAppeared,
    sampleLine = sampleLine,
    colorHex = colorHex
)
