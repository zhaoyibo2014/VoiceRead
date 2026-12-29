package com.voiceread.purify

import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

internal const val SPEECH_HZ = 16000

/** Decode in whole seconds so resampling does not accumulate codec packet rounding errors.
 * Keep three seconds of context at both edges. Every input sample is owned by one window. */
internal class SpeechWindows(
    private val seconds: Int = 90,
    private val process: (FloatArray, Int, Int) -> Unit
) {
    private var source = FloatArray(0)
    private var filled = 0
    private val margin = 3 * SPEECH_HZ
    private val buffer = FloatArray(seconds * SPEECH_HZ + margin * 2)
    private var first = 0
    private var end = 0
    var consumed = 0L
        private set

    fun add(samples: FloatArray, rate: Int) {
        require(rate in 8000..384000)
        if (source.size != rate) {
            flushSecond()
            source = FloatArray(rate)
        }
        var offset = 0
        while (offset < samples.size) {
            val n = minOf(source.size - filled, samples.size - offset)
            samples.copyInto(source, filled, offset, offset + n)
            filled += n
            offset += n
            if (filled == rate) flushSecond()
        }
    }

    private fun flushSecond() {
        if (filled == 0) return
        val pcm = WavCodec.resampleMono(source.copyOf(filled), source.size, SPEECH_HZ)
        filled = 0
        // A rate change can flush a partial second, so the next packet may
        // straddle a window boundary. Keep its remainder in the next window.
        var offset = 0
        while (offset < pcm.size) {
            val limit = first + seconds * SPEECH_HZ
            val n = minOf(pcm.size - offset, limit + margin - end)
            pcm.copyInto(buffer, end, offset, offset + n)
            end += n
            offset += n
            if (end < limit + margin) break
            process(buffer.copyOf(end), first, limit)
            consumed += limit - first
            buffer.copyInto(buffer, 0, limit - margin, end)
            end -= limit - margin
            first = margin
        }
    }

    fun finish() {
        flushSecond()
        if (end > first) {
            process(buffer.copyOf(end), first, end)
            consumed += end - first
        }
    }
}

internal data class SpeechTurn(val start: Int, val end: Int, val speaker: Int)
internal data class SpeakerSample(val file: File, val totalSamples: Long)

/** Diarizer labels are local to each window. Match speakers by voice, never by label.
 * Only one short reference per person is kept on disk, regardless of video length. */
internal class SpeakerBank(private val dir: File) {
    private class Person(val voice: FloatArray, val file: File, var total: Long = 0, var quality: Float = 0f)
    private val people = mutableListOf<Person>()
    private val limit = 12 * SPEECH_HZ

    fun samples() = people.filter { it.total >= SPEECH_HZ }.map { SpeakerSample(it.file, it.total) }

    fun accept(
        audio: FloatArray, first: Int, end: Int, turns: List<SpeechTurn>,
        embed: (FloatArray) -> FloatArray?
    ) {
        val clean = singleSpeakerTurns(turns, first, end)
        val assigned = mutableSetOf<Person>()
        // Longest evidence first, so an isolated short utterance cannot claim a better match.
        val groups = clean.groupBy { it.speaker }.values.sortedByDescending { group -> group.sumOf { it.end - it.start } }
        for (group in groups) {
            val usable = group.filter { turn ->
                var peak = 0f
                var clipped = 0
                for (i in turn.start until turn.end) {
                    peak = maxOf(peak, abs(audio[i]))
                    if (abs(audio[i]) >= .995f) clipped++
                }
                peak > .005f && clipped < (turn.end - turn.start) / 10
            }
            if (usable.isEmpty()) continue
            val frames = usable.sumOf { it.end - it.start }
            val ref = FloatArray(minOf(limit, frames + (usable.size - 1) * 1280))
            var count = 0
            val picks = usable.sortedByDescending { it.end - it.start }.takeWhileBudget(limit).sortedBy { it.start }
            for (turn in picks) {
                if (count > 0) count = (count + 1280).coerceAtMost(ref.size)
                val n = minOf(turn.end - turn.start, ref.size - count)
                if (n < SPEECH_HZ / 4) break
                audio.copyInto(ref, count, turn.start, turn.start + n)
                // Fade splice boundaries so they don't click in preview or training audio.
                for (i in 0 until 128) {
                    val gain = i / 128f
                    ref[count + i] *= gain
                    ref[count + n - 1 - i] *= gain
                }
                count += n
            }
            if (count < SPEECH_HZ / 2) continue
            val clip = ref.copyOf(count)
            val vector = embed(clip) ?: continue
            if (!normalize(vector)) continue
            var match: Person? = null
            var best = .50f
            for (person in people) {
                if (person.voice.size != vector.size) continue
                var cosine = 0f
                for (i in vector.indices) cosine += person.voice[i] * vector[i]
                // A single speaker can fragment into multiple local labels.
                // Require stronger evidence to override a within-window split.
                if (person in assigned && cosine < .78f) continue
                if (cosine > best) {
                    best = cosine
                    match = person
                }
            }
            val person = match ?: Person(vector, File(dir, "speaker-${people.size}.wav")).also { people.add(it) }
            assigned += person
            val quality = count.toFloat() / (1f + .06f * (picks.size - 1))
            if (match != null && count >= 2 * SPEECH_HZ) {
                for (i in vector.indices) person.voice[i] = person.voice[i] * .8f + vector[i] * .2f
                normalize(person.voice)
            }
            person.total += frames
            if (person.quality < quality) {
                WavCodec.writeMonoWav16(person.file, clip, SPEECH_HZ)
                person.quality = quality
            }
        }
    }

    private fun List<SpeechTurn>.takeWhileBudget(max: Int): List<SpeechTurn> {
        var left = max
        return takeWhile {
            val include = left > SPEECH_HZ / 4
            left -= it.end - it.start + 1280
            include
        }
    }

    private fun normalize(a: FloatArray): Boolean {
        val norm = sqrt(a.sumOf { (it * it).toDouble() }).toFloat()
        if (!norm.isFinite() || norm < 1e-8f) return false
        for (i in a.indices) a[i] /= norm
        return true
    }

    // Sweep all endpoints. Discard intervals containing two or more distinct speakers.
    private fun singleSpeakerTurns(turns: List<SpeechTurn>, first: Int, end: Int): List<SpeechTurn> {
        val valid = turns.filter { it.end > first && it.start < end && it.end > it.start }
        val boundaries = valid.flatMap { listOf(maxOf(first, it.start), minOf(end, it.end)) }.distinct().sorted()
        return boundaries.zipWithNext().mapNotNull { (from, to) ->
            if (to - from < SPEECH_HZ * .40) return@mapNotNull null
            val id = valid.filter { it.start < to && it.end > from }.map { it.speaker }.distinct().singleOrNull()
                ?: return@mapNotNull null
            SpeechTurn(from + 480, to - 480, id)
        }
    }
}
