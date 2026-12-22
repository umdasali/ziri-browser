package com.ziribrowser.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PinterestPinTest {
    @Test fun pinIdIsReadFromPinAddressesOnly() {
        assertEquals("1030902171266323963", PinterestPin.pinId("https://in.pinterest.com/pin/1030902171266323963/"))
        assertEquals("55", PinterestPin.pinId("https://www.pinterest.com/pin/55/?x=1"))
        assertNull(PinterestPin.pinId("https://www.pinterest.com/ideas/"))
        assertNull(PinterestPin.pinId("https://example.com/pin/55/"))
    }

    @Test fun aPageWithOneVideoGivesItsMasterAndTitle() {
        val html = """<meta content="Disegni simpatici | Samurai &amp; Art" data-app="true" name="og:title" property="og:title"/>
            <script>{"pins":{"42":{"videos":"https://v1.pinimg.com/videos/iht/hls/e2/20/ed/e220edc0a80762693f912dcaf7f29f63.m3u8"}}}</script>"""
        val v = PinterestPin.parse(html, "42")!!
        assertEquals("https://v1.pinimg.com/videos/iht/hls/e2/20/ed/e220edc0a80762693f912dcaf7f29f63.m3u8", v.masterUrl)
        assertEquals("Disegni simpatici", v.title)
    }

    @Test fun withSeveralVideosTheOneAfterThePinsNumberWins() {
        val a = "videos/iht/hls/aa/aa/aa/" + "a".repeat(32) + ".m3u8"
        val b = "videos/iht/hls/bb/bb/bb/" + "b".repeat(32) + ".m3u8"
        val html = """{"related":"$a"} {"pins":{"42":{"v":"$b"}}}"""
        assertEquals("https://v1.pinimg.com/$b", PinterestPin.parse(html, "42")!!.masterUrl)
    }

    @Test fun aPageWithoutVideoGivesNothing() {
        assertNull(PinterestPin.parse("<html>just an image</html>", "42"))
    }
}
