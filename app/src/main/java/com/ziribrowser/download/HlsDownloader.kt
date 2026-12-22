package com.ziribrowser.download

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Network side of HLS downloads: reads playlists and fetches (and decrypts) segments. */
object HlsDownloader {
    private const val MAX_PLAYLIST_BYTES = 4L * 1024 * 1024
    private const val MAX_KEY_BYTES = 1024L

    /** Reads the playlist at [url] (choosing the best stream if it is a master playlist) and returns the segments to fetch. */
    suspend fun prepare(client: OkHttpClient, url: String, headers: Headers): HlsPlan {
        var text = fetchText(client, url, headers)
        var playlistUrl = url
        var audioUrl: String? = null
        if (HlsParser.isMaster(text)) {
            audioUrl = HlsParser.bestAudio(text, url)
            playlistUrl = HlsParser.bestVariant(text, url)
            text = fetchText(client, playlistUrl, headersFor(playlistUrl, headers, url))
        } else {
            audioUrl = pinterestAudioUrl(client, url, headers)
        }
        val plan = HlsParser.parseMedia(text, playlistUrl)
        if (audioUrl == null || !plan.fragmentedMp4) return plan
        // Sound that lives in its own playlist is fetched too and joined to the picture afterwards. If it can't be read the video is still saved, without sound.
        val audio = runCatching { HlsParser.parseMedia(fetchText(client, audioUrl, headersFor(audioUrl, headers, url)), audioUrl) }.getOrNull()
        return if (audio != null && audio.fragmentedMp4) plan.copy(audio = audio) else plan
    }

    /**
     * Pinterest hands the player one quality's playlist ("<id>_540w.m3u8") whose sound is in a separate one. The master playlist
     * ("<id>.m3u8", same folder) names it, so look there. Null for any other site or when it can't be found.
     */
    private suspend fun pinterestAudioUrl(client: OkHttpClient, url: String, headers: Headers): String? {
        val u = url.toHttpUrlOrNull() ?: return null
        if (!(u.host == "pinimg.com" || u.host.endsWith(".pinimg.com"))) return null
        val master = url.substringBefore('?').replace(Regex("_\\d+w\\.m3u8$"), ".m3u8")
        if (master == url.substringBefore('?')) return null
        return runCatching {
            val text = fetchText(client, master, headersFor(master, headers, url))
            if (HlsParser.isMaster(text)) HlsParser.bestAudio(text, master) else null
        }.getOrNull()
    }

    /** What the stream at [url] offers: its qualities (if it is a master playlist) and its length, which also proves it can be saved. */
    suspend fun inspect(client: OkHttpClient, url: String, headers: Headers): StreamInfo {
        val text = fetchText(client, url, headers)
        if (!HlsParser.isMaster(text)) return StreamInfo(emptyList(), HlsParser.parseMedia(text, url).totalSeconds)
        val variants = HlsParser.variants(text, url)
        val first = variants.firstOrNull() ?: throw HlsException("This video has no playable streams.")
        // Every quality is the same length, so reading one playlist is enough.
        val media = fetchText(client, first.url, headersFor(first.url, headers, url))
        return StreamInfo(variants, HlsParser.parseMedia(media, first.url).totalSeconds)
    }

    private suspend fun fetchText(client: OkHttpClient, url: String, headers: Headers): String =
        client.newCall(Request.Builder().url(url).headers(headers).build()).await().use { resp ->
            if (!resp.isSuccessful) throw HlsException("The video's playlist couldn't be loaded (HTTP ${resp.code}).")
            val body = resp.body
            if (body.contentLength() > MAX_PLAYLIST_BYTES) throw HlsException("This playlist is too large.")
            // A chunked answer has no declared length: read at most the limit (+1 to notice an overrun) instead of everything.
            val src = body.source()
            src.request(MAX_PLAYLIST_BYTES + 1)
            if (src.buffer.size > MAX_PLAYLIST_BYTES) throw HlsException("This playlist is too large.")
            src.readString(Charsets.UTF_8)
        }

    /** The headers for a request to [url] that was named by a playlist at [origin]: the login cookie only goes to the same site. */
    fun headersFor(url: String, headers: Headers, origin: String): Headers {
        val a = url.toHttpUrlOrNull()?.host ?: return headers.newBuilder().removeAll("Cookie").build()
        val b = origin.toHttpUrlOrNull()?.host
        return if (b != null && sameSite(a, b)) headers else headers.newBuilder().removeAll("Cookie").build()
    }

    private const val MAX_SEGMENT = 64L * 1024 * 1024 // far above real segments (a few MB), still a limit: four are held in memory at once, twice while decrypting

    /** Downloads one segment, decrypting it if the playlist says it is AES-128 encrypted. */
    suspend fun fetchSegment(client: OkHttpClient, seg: HlsSegment, headers: Headers, keys: MutableMap<String, ByteArray>): ByteArray {
        val ranged = seg.byteLength > 0
        val rq = Request.Builder().url(seg.url).headers(headers).apply {
            if (ranged) header("Range", "bytes=${seg.byteStart}-${seg.byteStart + seg.byteLength - 1}")
        }.build()
        val bytes = client.newCall(rq).await().use { resp ->
            if (!resp.isSuccessful) throw IOException("A video segment failed (HTTP ${resp.code}).")
            // A hostile or broken server must not be able to fill memory with one "segment" (four are in flight at a time).
            val src = resp.body.source()
            src.request(MAX_SEGMENT + 1)
            if (src.buffer.size > MAX_SEGMENT) throw IOException("A video segment is too large.")
            val all = src.readByteArray()
            // A server that ignores "Range" answers 200 with the whole file: cut out the slice that was asked for.
            if (ranged && resp.code == 200) {
                val from = seg.byteStart.toInt(); val to = (seg.byteStart + seg.byteLength).toInt()
                if (to > all.size) throw IOException("A video segment is shorter than the playlist says.")
                all.copyOfRange(from, to)
            } else all
        }
        val key = seg.key ?: return bytes
        val keyBytes = synchronized(keys) { keys[key.keyUrl] }
            ?: client.newCall(Request.Builder().url(key.keyUrl).headers(headersFor(key.keyUrl, headers, seg.url)).build()).await().use { resp ->
                if (!resp.isSuccessful) throw HlsException("The video's decryption key couldn't be loaded.")
                val ks = resp.body.source()
                ks.request(MAX_KEY_BYTES + 1)
                if (ks.buffer.size > MAX_KEY_BYTES) throw HlsException("The video's decryption key couldn't be loaded.") // a key is 16 bytes
                ks.readByteArray().also { synchronized(keys) { keys[key.keyUrl] = it } }
            }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(key.iv ?: HlsParser.sequenceIv(seg.sequence)))
        // Running out of memory on a huge segment is a failed segment, not a crash of the whole app.
        return try { cipher.doFinal(bytes) } catch (e: OutOfMemoryError) { throw IOException("A video segment is too large to process.") }
    }
}

/** Suspends until the response arrives; cancelling the coroutine cancels the HTTP call. */
suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) { cont.resume(response) }
    })
}
