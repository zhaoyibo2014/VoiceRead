package com.voiceread.purify

import com.voiceread.book.CoreText
import kotlin.math.sqrt

enum class DetectedVoiceGender(private val labelText: CoreText, val code: String) {
    MALE(CoreText.MALE, "MALE"),
    FEMALE(CoreText.FEMALE, "FEMALE"),
    NEUTRAL(CoreText.NEUTRAL, "NEUTRAL");

    val label: String get() = labelText.text()
}

data class PitchGenderResult(
    val gender: DetectedVoiceGender,
    val medianF0Hz: Float,
    val voicedFrameRatio: Float
)

/**
 * 纯本地零模型基频（F0）自动男女声判别器（归一化自相关算法，耗时 < 5ms，0 MB 模型开销）：
 *  - 成人男声典型 F0 中位数：85 ~ 165 Hz
 *  - 成人女声典型 F0 中位数：175 ~ 295 Hz
 */
object PitchGenderEstimator {
    fun estimate(samples: FloatArray, sampleRate: Int): PitchGenderResult {
        if (samples.size < sampleRate / 4) {
            return PitchGenderResult(DetectedVoiceGender.NEUTRAL, 0f, 0f)
        }
        val frameSize = (sampleRate * 0.04f).toInt().coerceAtLeast(256) // 40ms 窗
        val hopSize = frameSize / 2
        val minLag = (sampleRate / 320.0).toInt().coerceAtLeast(16) // 最高 320Hz
        val maxLag = (sampleRate / 70.0).toInt().coerceAtMost(frameSize / 2) // 最低 70Hz

        val f0List = ArrayList<Float>(128)
        var totalFrames = 0

        var start = 0
        while (start + frameSize <= samples.size) {
            totalFrames++
            var energy = 0.0
            for (i in 0 until frameSize) {
                val s = samples[start + i].toDouble()
                energy += s * s
            }
            val rms = sqrt(energy / frameSize)
            if (rms > 0.015) {
                var bestLag = -1
                var bestCorr = 0.0
                for (lag in minLag..maxLag) {
                    var num = 0.0
                    var den1 = 0.0
                    var den2 = 0.0
                    val limit = frameSize - lag
                    for (i in 0 until limit) {
                        val a = samples[start + i].toDouble()
                        val b = samples[start + i + lag].toDouble()
                        num += a * b
                        den1 += a * a
                        den2 += b * b
                    }
                    val denom = sqrt(den1 * den2) + 1e-12
                    val corr = num / denom
                    if (corr > bestCorr) {
                        bestCorr = corr
                        bestLag = lag
                    }
                }
                if (bestLag > 0 && bestCorr > 0.55) {
                    val f0 = sampleRate.toFloat() / bestLag.toFloat()
                    if (f0 in 75f..310f) {
                        f0List.add(f0)
                    }
                }
            }
            start += hopSize
        }

        if (f0List.size < 3) {
            return PitchGenderResult(DetectedVoiceGender.NEUTRAL, 0f, 0f)
        }
        f0List.sort()
        val medianF0 = f0List[f0List.size / 2]
        val voicedRatio = f0List.size.toFloat() / totalFrames.coerceAtLeast(1)
        val gender = when {
            medianF0 >= 170f -> DetectedVoiceGender.FEMALE
            medianF0 <= 160f -> DetectedVoiceGender.MALE
            else -> DetectedVoiceGender.NEUTRAL
        }
        return PitchGenderResult(gender, medianF0, voicedRatio)
    }
}
