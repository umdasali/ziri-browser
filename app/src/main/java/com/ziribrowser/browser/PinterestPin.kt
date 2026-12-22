package com.ziribrowser.browser

import okhttp3.OkHttpClient
import okhttp3.Request

/** The video of one Pinterest pin: its stream (a master playlist, so every quality and the sound come with it) and the pin's own title. */
data class PinVideo(val masterUrl: String, val title: String?)

/**
 * Finds the video that belongs to the pin the person is looking at. A pin page keeps loading other pins' videos in the background
 * (related pins, the feed), so picking from what the page requested saves the wrong clip. The pin's own page names exactly one.
 */
object PinterestPin {
    private val pinPath = Regex("^https?://(?:[a-z0-9-]+\\.)?pinterest\\.[a-z.]+/pin/(\\d+)", RegexOption.IGNORE_CASE)
    private val video = Regex("videos/iht/hls/[0-9a-f/]+/[0-9a-f]{32}\\.m3u8")
    private val ogTitleA = Regex("<meta[^>]*?content=\"([^\"]*)\"[^>]*?property=\"og:title\"", RegexOption.IGNORE_CASE)
    private val ogTitleB = Regex("<meta[^>]*?property=\"og:title\"[^>]*?content=\"([^\"]*)\"", RegexOption.IGNORE_CASE)

    /** The pin number in a pin address, or null for any other page. */
    fun pinId(url: String): String? = pinPath.find(url)?.groupValues?.get(1)

    fun isPinUrl(url: String) = pinId(url) != null

    /** Reads a pin page's HTML. Null when the page names no video (a picture pin) or the video can't be told apart. */
    fun parse(html: String, pinId: String): PinVideo? {
        val found = video.findAll(html).map { it.range.first to it.value }.toList()
        val paths = found.map { it.second }.distinct()
        if (paths.isEmpty()) return null
        val path = if (paths.size == 1) paths[0] else {
            // Several videos in one page: the one named right after the pin's own number belongs to it.
            val at = html.indexOf("\"$pinId\"").takeIf { it >= 0 } ?: return null
            found.filter { it.first >= at }.minByOrNull { it.first }?.second ?: return null
        }
        val title = (ogTitleA.find(html) ?: ogTitleB.find(html))?.groupValues?.get(1)?.let(::unescape)?.substringBefore(" | ")?.trim()?.takeIf { it.isNotEmpty() }
        return PinVideo("https://v1.pinimg.com/$path", title)
    }

    private fun unescape(s: String) = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").replace("&#x27;", "'").replace("&lt;", "<").replace("&gt;", ">")

    /** Looks up the pin at [url]; null on any problem, so the caller falls back to the videos the page loaded. */
    fun lookup(client: OkHttpClient, url: String, userAgent: String, cookie: String): PinVideo? {
        val id = pinId(url) ?: return null
        return runCatching {
            val rq = Request.Builder().url(url).header("User-Agent", userAgent).apply { if (cookie.isNotEmpty()) header("Cookie", cookie) }.build()
            client.newCall(rq).execute().use { r ->
                if (!r.isSuccessful) return null
                val src = r.body.source()
                src.request(4L * 1024 * 1024)
                parse(src.buffer.readUtf8(), id)
            }
        }.getOrNull()
    }
}
