package com.ziribrowser.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HlsVariantsTest {
    private val master = """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=800000,AVERAGE-BANDWIDTH=700000,RESOLUTION=640x360
        360/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=2800000,AVERAGE-BANDWIDTH=2500000,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2"
        720/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080
        https://cdn.example.com/1080/index.m3u8?t=1
    """.trimIndent()

    @Test fun listsQualitiesBestFirstWithSizes() {
        val v = HlsParser.variants(master, "https://host.example/path/master.m3u8")
        assertEquals(listOf("1080p", "720p", "360p"), v.map { it.label })
        assertEquals("https://cdn.example.com/1080/index.m3u8?t=1", v[0].url)
        assertEquals("https://host.example/path/720/index.m3u8", v[1].url) // relative address resolved against the master
        assertEquals(2_500_000L, v[1].bandwidth) // the average is preferred: it is what a file really takes
        assertEquals(1280, v[1].width)
        // 10 minutes of 720p at an average 2.5 Mbit/s is about 187 MB
        assertEquals(187_500_000L, v[1].estimatedBytes(600.0))
        assertTrue(v[2].estimatedBytes(600.0) < v[1].estimatedBytes(600.0))
    }

    @Test fun orderIgnoresTheOrderInTheFile() {
        val shuffled = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=320x180\na.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=900,RESOLUTION=1920x1080\nb.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=500,RESOLUTION=1280x720\nc.m3u8\n"
        assertEquals(listOf("1080p", "720p", "180p"), HlsParser.variants(shuffled, "https://h/x.m3u8").map { it.label })
    }

    @Test fun withoutAPictureSizeTheBitRateIsTheLabel() {
        val v = HlsParser.variants("#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1500000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=4000000\nhigh.m3u8\n", "https://h/m.m3u8")
        assertEquals(listOf("4.0 Mbps", "1.5 Mbps"), v.map { it.label })
        assertEquals(listOf(4_000_000L, 1_500_000L), v.map { it.bandwidth })
    }

    @Test fun repeatedAddressesAreListedOnce() {
        val twice = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\na.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=1280x720\na.m3u8\n"
        assertEquals(1, HlsParser.variants(twice, "https://h/m.m3u8").size)
    }

    @Test fun anUnknownSizeIsNotInvented() {
        val v = HlsVariant("u", 0, 0, 0)
        assertEquals("", v.label)
        assertEquals(-1L, v.estimatedBytes(600.0))
        assertEquals(-1L, HlsVariant("u", 1000, 0, 0).estimatedBytes(0.0))
    }

    @Test fun aSingleQualityPlaylistHasNoVariants() {
        val media = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\na.ts\n#EXT-X-ENDLIST\n"
        assertTrue(!HlsParser.isMaster(media))
        assertTrue(HlsParser.variants(media, "https://h/x.m3u8").isEmpty())
    }
}
