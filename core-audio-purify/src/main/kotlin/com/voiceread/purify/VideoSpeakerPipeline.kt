package com.voiceread.purify

import com.k2fsa.sherpa.onnx.*
import java.io.File
import kotlin.math.abs

data class SpeakerModels(
    val segmentation: File, val embedding: File, val vocals: File?, val cleanup: PurifyPaths
)

object VideoSpeakerPipeline {
    /** Feed a bounded decoder, then release both speaker networks before enhancing any clips. */
    fun extract(
        folder: File, models: SpeakerModels,
        decode: (consume: (FloatArray, Int, Long) -> Unit) -> Unit,
        progress: (seconds: Long, duration: Long, preparing: Boolean) -> Unit,
        result: (PurifyResult, Float) -> Unit
    ) {
        val bank = SpeakerBank(folder)
        val embedding = SpeakerEmbeddingExtractorConfig(model = models.embedding.path, numThreads = 2)
        val config = OfflineSpeakerDiarizationConfig(
            segmentation = OfflineSpeakerSegmentationModelConfig(
                pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = models.segmentation.path),
                numThreads = 2
            ),
            embedding = embedding,
            clustering = FastClusteringConfig(numClusters = -1, threshold = .5f),
            minDurationOn = .35f, minDurationOff = .25f
        )
        var duration = 0L
        val diarizer = OfflineSpeakerDiarization(null, config)
        try {
            check(diarizer.sampleRate() == SPEECH_HZ)
            val extractor = SpeakerEmbeddingExtractor(null, embedding)
            try {
                val windows = SpeechWindows { pcm, first, end ->
                    if (pcm.none { abs(it) > .005f }) return@SpeechWindows
                    val padded = if (pcm.size < 10 * SPEECH_HZ) pcm.copyOf(10 * SPEECH_HZ) else pcm
                    val turns = diarizer.process(padded).map {
                        SpeechTurn((it.start * SPEECH_HZ).toInt(), (it.end * SPEECH_HZ).toInt(), it.speaker)
                    }
                    bank.accept(pcm, first, end, turns) { clip ->
                        val stream = extractor.createStream()
                        try {
                            stream.acceptWaveform(clip, SPEECH_HZ)
                            stream.inputFinished()
                            if (extractor.isReady(stream)) extractor.compute(stream) else null
                        } finally {
                            stream.release()
                        }
                    }
                }
                var last = -1L
                var decoded = 0.0
                decode { samples, rate, durationUs ->
                    duration = durationUs / 1000000L
                    decoded += samples.size.toDouble() / rate
                    if (decoded.toLong() > last) {
                        last = decoded.toLong()
                        progress(last, duration, false)
                    }
                    windows.add(samples, rate)
                }
                windows.finish()
            } finally {
                extractor.release()
            }
        } finally {
            diarizer.release()
        }
        val samples = bank.samples()
        if (samples.isEmpty()) return
        progress(0L, samples.size.toLong(), true)
        models.vocals?.let { model ->
            VocalFilter(model).use { filter ->
                for (sample in samples) {
                    val clip = filter.vocals(WavCodec.readWav(sample.file).samples)
                    if (clip.any { abs(it) > .005f }) WavCodec.writeMonoWav16(sample.file, clip, SPEECH_HZ)
                }
            }
        }
        samples.forEachIndexed { index, sample ->
            val dir = File(folder, "voice-$index")
            val clip = PurifyPipeline.process(sample.file, dir, models.cleanup)
            sample.file.delete()
            result(clip, sample.totalSamples.toFloat() / SPEECH_HZ)
            progress(index + 1L, samples.size.toLong(), true)
        }
    }
}
