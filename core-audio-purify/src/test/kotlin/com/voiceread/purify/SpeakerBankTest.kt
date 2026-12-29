package com.voiceread.purify

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeakerBankTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun irregularPacketsIncludeTheLastPartialSecondAndNeverDuplicateOverlap() {
        var seen = 0
        var windows = 0
        val decoder = SpeechWindows { pcm, from, to ->
            windows++
            assertTrue(pcm.size <= 96 * SPEECH_HZ)
            assertEquals(seen.toFloat(), pcm[from], 0f)
            seen += to - from
            assertEquals((seen - 1).toFloat(), pcm[to - 1], 0f)
        }
        val frames = 217 * SPEECH_HZ + 517
        for (i in 0 until frames step 1021) {
            decoder.add(FloatArray(minOf(1021, frames - i)) { (it + i).toFloat() }, SPEECH_HZ)
        }
        decoder.finish()
        assertEquals(frames, seen)
        assertEquals(3, windows)
        assertEquals(frames.toLong(), decoder.consumed)
    }

    @Test fun sampleRateConversionKeepsDurationAndTail() {
        val sizes = mutableListOf<Int>()
        val bank = SpeechWindows { pcm, start, end ->
            assertTrue(pcm.size <= 96 * SPEECH_HZ)
            sizes += end - start
        }
        repeat(100) { bank.add(FloatArray(44100), 44100) }
        bank.add(FloatArray(24000), 48000)
        repeat(100) { bank.add(FloatArray(SPEECH_HZ), SPEECH_HZ) }
        bank.finish()
        assertEquals(listOf(1440000, 1440000, 328000), sizes)
        assertEquals(3208000L, bank.consumed)
    }

    @Test fun recurringSpeakersFollowEmbeddingsAcrossRenumberedWindows() {
        val bank = SpeakerBank(temp.root)
        val sr = SPEECH_HZ
        val pcm = FloatArray(10 * sr) { if (it < 5 * sr) .3f else -.4f }
        val embed = { x: FloatArray -> if (x.average() > 0) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f) }
        repeat(3) { i ->
            bank.accept(pcm, 0, pcm.size,
                listOf(SpeechTurn(0, sr * 6, i), SpeechTurn(4 * sr, 10 * sr, 7 - i)), embed)
        }
        val results = bank.samples()
        assertEquals(2, results.size)
        for (sample in results) {
            assertEquals(3L * (4 * sr - 960), sample.totalSamples)
            val clip = WavCodec.readWav(sample.file).samples
            assertTrue(clip.all { it >= 0 } || clip.all { it <= 0 })
        }
        assertTrue(WavCodec.readWav(results[0].file).samples.average() > 0)
        assertTrue(WavCodec.readWav(results[1].file).samples.average() < 0)
    }

    @Test fun highlySimilarFragmentsCanRejoinWithoutMergingDistinctSpeakers() {
        val bank = SpeakerBank(temp.root)
        val sr = SPEECH_HZ
        val audio = FloatArray(9 * sr) { .2f }
        val turns = List(3) { SpeechTurn(it * 3 * sr, (it + 1) * 3 * sr, it) }
        val vectors = listOf(floatArrayOf(1f, 0f), floatArrayOf(.94f, .34f), floatArrayOf(.55f, .84f)).iterator()
        bank.accept(audio, 0, audio.size, turns) { vectors.next() }
        assertEquals(2, bank.samples().size)
        assertEquals(2L * (3 * sr - 960), bank.samples()[0].totalSamples)
    }

    @Test fun silenceOverlapInvalidAndVeryBriefSegmentsDoNotCreateVoices() {
        val bank = SpeakerBank(temp.root)
        val sr = SPEECH_HZ
        val speech = SpeechTurn(0, 6 * sr, 0)
        val pcm = FloatArray(sr * 6) { .3f }
        bank.accept(FloatArray(pcm.size), 0, pcm.size, listOf(speech)) { error("silence") }
        bank.accept(pcm, 0, pcm.size, listOf(speech, speech.copy(speaker = 1))) { error("overlap") }
        bank.accept(pcm, 0, pcm.size, listOf(speech.copy(end = 4000))) { error("too short") }
        bank.accept(pcm, 0, pcm.size, listOf(speech)) { floatArrayOf(Float.NaN) }
        assertTrue(bank.samples().isEmpty())
    }
}
