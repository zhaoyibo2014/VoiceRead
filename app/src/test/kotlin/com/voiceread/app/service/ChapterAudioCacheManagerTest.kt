package com.voiceread.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import kotlin.math.abs

class ChapterAudioCacheManagerTest {

    @Test
    fun preservesNative44100And24000SampleRateRoundTrip() {
        val tmpDir = Files.createTempDirectory("voiceread_cache_test").toFile()
        try {
            val cache = ChapterAudioCacheManager(tmpDir)
            val pcm44k = FloatArray(4410) { i -> ((i % 100) / 100f - 0.5f) * 0.8f }
            val key44k = LineAudioKey(
                bookId = "book_1",
                chapterIndex = 0,
                tierTag = "custom_vits",
                voiceId = "builtin_custom_vits",
                lineOrder = 1,
                text = "夜色渐深，风起青萍。",
                lang = "chinese",
                modelVersion = "cv_v1",
                speedBucket = "1.00"
            )
            cache.writeLinePcm(key44k, pcm44k, sampleRate = 44100)
            assertTrue(cache.isCached(key44k))

            val read44k = cache.readLineAudio(key44k)
            assertNotNull(read44k)
            assertEquals(44100, read44k!!.sampleRate)
            assertEquals(pcm44k.size, read44k.pcm.size)
            assertTrue(abs(pcm44k[100] - read44k.pcm[100]) < 0.001f)

            val pcm24k = FloatArray(2400) { 0.25f }
            val key24k = key44k.copy(tierTag = "fast", modelVersion = "fast_v2")
            cache.writeLinePcm(key24k, pcm24k, sampleRate = 24000)
            val read24k = cache.readLineAudio(key24k)
            assertNotNull(read24k)
            assertEquals(24000, read24k!!.sampleRate)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun isolatesCacheByModelVersionAndSpeedBucket() {
        val tmpDir = Files.createTempDirectory("voiceread_cache_iso").toFile()
        try {
            val cache = ChapterAudioCacheManager(tmpDir)
            val baseKey = LineAudioKey(
                bookId = "book_1",
                chapterIndex = 2,
                tierTag = "custom_vits",
                voiceId = "builtin_custom_vits",
                lineOrder = 5,
                text = "窗外细雨绵绵。",
                lang = "chinese",
                modelVersion = "cv_100_1",
                speedBucket = "1.00"
            )
            val upgradedModelKey = baseKey.copy(modelVersion = "cv_100_2")
            val fasterSpeedKey = baseKey.copy(speedBucket = "1.25")

            cache.writeLinePcm(baseKey, FloatArray(1000) { 0.1f }, sampleRate = 44100)
            assertTrue(cache.isCached(baseKey))
            assertFalse("Upgraded model version must not hit old cache", cache.isCached(upgradedModelKey))
            assertFalse("Different speed bucket must not hit old cache", cache.isCached(fasterSpeedKey))
            assertNotEquals(cache.fileFor(baseKey), cache.fileFor(upgradedModelKey))
            assertNotEquals(cache.fileFor(baseKey), cache.fileFor(fasterSpeedKey))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
