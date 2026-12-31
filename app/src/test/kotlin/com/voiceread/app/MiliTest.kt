package com.voiceread.app

import com.voiceread.app.data.BookCharacterEntity
import com.voiceread.app.data.VoiceProfileEntity
import com.voiceread.app.data.withPlayableVoices
import com.voiceread.app.service.ChapterAudioCacheManager
import com.voiceread.app.service.LineAudioKey
import com.voiceread.app.service.ModelDownloadManager
import com.voiceread.app.service.PlaybackUiState
import com.voiceread.app.service.TtsPlaybackController
import com.voiceread.tts.MiliVoice
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class MiliTest {
    private val voices = MiliVoice.entries.map {
        VoiceProfileEntity(it.id, it.key, if (it.sid == 2) "MALE" else "FEMALE", 0f, true,
            it.sid == 0, "BUILTIN", "", "", "")
    }

    @Test fun defaultsAndManualOverridesDoNotRewriteRecordings() {
        val narrator = BookCharacterEntity("b", "narrator", 0, "", "", "NEUTRAL", 0, 1, "", "recording")
        val cast = listOf(narrator, narrator.copy(characterId = "a", rankOrder = 1, gender = "MALE"),
            narrator.copy(characterId = "b", rankOrder = 2, gender = "FEMALE"),
            narrator.copy(characterId = "other_male", rankOrder = 998),
            narrator.copy(characterId = "other_female", rankOrder = 999),
            narrator.copy(characterId = "c", rankOrder = 3, gender = "FEMALE", assignedVoiceId = "mili_luchuan"))
        val mapped = cast.withPlayableVoices(voices, 4)
        assertEquals(listOf("mili_linxi", "mili_luchuan", "mili_suqing", "mili_luchuan",
            "mili_suqing", "mili_luchuan"), mapped.map { it.assignedVoiceId })
        assertEquals("recording", cast.first().assignedVoiceId)
    }

    @Test fun voiceModesAreIndependentAndOldSidStillWorks() {
        val state = PlaybackUiState(customVoiceMode = 1, miliVoiceMode = 2)
        assertEquals(2, state.voiceMode(ModelDownloadManager.PACK_TTS_MILI))
        assertEquals(1, state.voiceMode(ModelDownloadManager.PACK_TTS_CUSTOM_VITS))
        assertEquals(1, TtsPlaybackController.speakerIdForVoiceId(TtsPlaybackController.BUILTIN_CUSTOM_VOICE_SID1_ID))
        assertEquals(listOf(0, 1, 2), voices.map { TtsPlaybackController.speakerIdForVoiceId(it.id) })
    }

    @Test fun allThreeVoicesSpeedAndEngineHaveDistinctCacheKeys() {
        val root = Files.createTempDirectory("mili-cache").toFile()
        try {
            val cache = ChapterAudioCacheManager(root)
            val base = LineAudioKey("book", 0, "mili", "mili_linxi", 0, "同一句话", "chinese", MiliVoice.VERSION)
            val keys = MiliVoice.entries.map { base.copy(voiceId = it.id, speakerId = it.sid) } +
                listOf(base.copy(speedBucket = "1.50"), base.copy(tierTag = "17b"), base.copy(tierTag = "custom_vits"))
            assertEquals(keys.size, keys.map(cache::fileFor).toSet().size)
            keys.take(3).forEach { cache.writeLinePcm(it, FloatArray(1200) { 0.1f }, 24000) }
            assertEquals(3, cache.countCached(keys))
        } finally {
            root.deleteRecursively()
        }
    }
}
