package com.voiceread.app

import com.voiceread.app.service.*
import com.voiceread.app.ui.screens.ModelGroup
import org.junit.Assert.*
import org.junit.Test

class VideoLinkTest {
    @Test fun fullShareMessagesAndShortVideoLinks() {
        val links = mapOf(
            "复制这段文字 https://v.douyin.com/ABC-12/ 看视频" to VideoPlatform.DOUYIN,
            "https://www.douyin.com/video/123456" to VideoPlatform.DOUYIN,
            "https://vm.tiktok.com/A234/" to VideoPlatform.TIKTOK,
            "Watch https://www.tiktok.com/@reader/video/456?lang=en" to VideoPlatform.TIKTOK,
            "【示例】https://b23.tv/abC12。" to VideoPlatform.BILIBILI,
            "https://www.bilibili.com/video/BV123456?x=1&p=2" to VideoPlatform.BILIBILI,
            "https://youtu.be/Ab12_xyz?si=123" to VideoPlatform.YOUTUBE,
            "https://m.youtube.com/shorts/aBC" to VideoPlatform.YOUTUBE
        )
        for ((text, platform) in links) assertEquals(text, platform, VideoLink.parse(text)?.platform)
        assertEquals("https://b23.tv/abC12", VideoLink.parse("【示例】https://b23.tv/abC12。")?.url)
        assertEquals("https://youtube.com/watch?v=abc&t=45", VideoLink.parse("http://youtube.com/watch?v=abc&t=45")?.url)
    }

    @Test fun unsupportedOrMisleadingHostsCannotLaunch() {
        listOf("file:///file.mp4", "https://notdouyin.com/abc", "https://youtube.com.invalid/video",
            "https://youtube.com@elsewhere.example/clip", "https://name@youtu.be/abc",
            "https://127.0.0.1/file", "intent://tiktok.com/abc", "https://b23.tv:88/test").forEach {
            assertNull(it, VideoLink.parse(it))
        }
    }

    @Test fun downloadedToolsHaveIndependentVerifiedFilesAndNoTtsRole() {
        val packs = ModelDownloadManager.videoPacks()
        assertEquals(2, packs.size)
        assertTrue(packs.all { !it.isRequired && ModelGroup.of(it.category) == ModelGroup.RECORDING })
        val files = packs.flatMap { it.files }
        assertEquals(3, files.map { it.relativePath }.toSet().size)
        assertTrue(files.all { it.minBytes > 1000000 && it.sha256?.length == 64 && it.primaryUrl.startsWith("https://") })
    }
}
