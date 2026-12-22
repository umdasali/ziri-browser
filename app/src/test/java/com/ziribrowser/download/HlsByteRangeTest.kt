package com.ziribrowser.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HlsByteRangeTest {
    private val base = "https://v1.pinimg.com/videos/iht/hls/aa/bb/cc/x_540w.m3u8"

    @Test fun byteRangeSegmentsKeepTheirSliceOfTheSharedFile() {
        val text = """
            #EXTM3U
            #EXT-X-VERSION:6
            #EXT-X-PLAYLIST-TYPE:VOD
            #EXT-X-MAP:URI="x_540w.cmfv",BYTERANGE="975@0"
            #EXTINF:2
            #EXT-X-BYTERANGE:621867@1111
            x_540w.cmfv
            #EXTINF:2
            #EXT-X-BYTERANGE:455698@622978
            x_540w.cmfv
            #EXT-X-ENDLIST
        """.trimIndent()
        val plan = HlsParser.parseMedia(text, base)
        assertEquals(0L..974L, plan.initRange)
        assertEquals(2, plan.segments.size)
        assertEquals(1111L, plan.segments[0].byteStart); assertEquals(621867L, plan.segments[0].byteLength)
        assertEquals(622978L, plan.segments[1].byteStart); assertEquals(455698L, plan.segments[1].byteLength)
        assertEquals(true, plan.fragmentedMp4)
    }

    @Test fun anOffsetLeftOutContinuesFromTheEndOfThePreviousRange() {
        val text = "#EXTM3U\n#EXTINF:2\n#EXT-X-BYTERANGE:100@50\na.ts\n#EXTINF:2\n#EXT-X-BYTERANGE:40\na.ts\n#EXT-X-ENDLIST"
        val s = HlsParser.parseMedia(text, "https://e.com/p.m3u8").segments
        assertEquals(50L, s[0].byteStart)
        assertEquals(150L, s[1].byteStart); assertEquals(40L, s[1].byteLength)
    }

    @Test fun plainSegmentsAreWholeFiles() {
        val s = HlsParser.parseMedia("#EXTM3U\n#EXTINF:2\na.ts\n#EXT-X-ENDLIST", "https://e.com/p.m3u8").segments
        assertEquals(-1L, s[0].byteLength)
    }

    @Test fun masterAudioRenditionIsFoundForTheBestStream() {
        val master = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio1",NAME="1",AUTOSELECT=YES,URI="x_audio.m3u8",CHANNELS="2"
            #EXT-X-STREAM-INF:BANDWIDTH=628992,RESOLUTION=234x416,AUDIO="audio1"
            x_240w.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4641504,RESOLUTION=720x1280,AUDIO="audio1"
            x_720w.m3u8
        """.trimIndent()
        assertEquals("https://v1.pinimg.com/videos/iht/hls/aa/bb/cc/x_audio.m3u8", HlsParser.bestAudio(master, "https://v1.pinimg.com/videos/iht/hls/aa/bb/cc/x.m3u8"))
    }

    @Test fun noAudioRenditionMeansTheVideoCarriesItsOwnSound() {
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000,RESOLUTION=640x360\nlow.m3u8"
        assertNull(HlsParser.bestAudio(master, "https://e.com/m.m3u8"))
    }
}
