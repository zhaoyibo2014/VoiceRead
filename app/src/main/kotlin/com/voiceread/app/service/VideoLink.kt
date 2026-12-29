package com.voiceread.app.service

import androidx.annotation.StringRes
import com.voiceread.app.R
import java.net.URI

enum class VideoPlatform(@StringRes val labelRes: Int, vararg val domains: String) {
    DOUYIN(R.string.video_douyin, "douyin.com", "iesdouyin.com"),
    TIKTOK(R.string.video_tiktok, "tiktok.com"),
    BILIBILI(R.string.video_bilibili, "bilibili.com", "b23.tv", "bili2233.cn"),
    YOUTUBE(R.string.video_youtube, "youtube.com", "youtu.be")
}

/** Accept pasted share messages, but never load a user-supplied URL in a privileged WebView. */
data class VideoLink(val url: String, val platform: VideoPlatform) {
    companion object {
        private val urls = Regex("""https?://[a-zA-Z0-9./_~:%?&=#@+!$*'(),;-]+""", RegexOption.IGNORE_CASE)
        fun parse(text: String): VideoLink? {
            for (match in urls.findAll(text.take(8192))) {
                val value = match.value.trimEnd('.', ',', ';', ')', '!', '\'')
                val uri = runCatching { URI(value) }.getOrNull() ?: continue
                val host = uri.host?.lowercase() ?: continue
                if (uri.userInfo != null || uri.port != -1 || uri.rawPath.length < 2) continue
                val platform = VideoPlatform.entries.firstOrNull { site ->
                    site.domains.any { host == it || host.endsWith(".$it") }
                } ?: continue
                return VideoLink("https://" + value.substringAfter("://"), platform)
            }
            return null
        }
    }
}
