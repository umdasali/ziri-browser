package com.ziribrowser.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaScopeTest {
    private fun m(url: String, at: Long) = DetectedMedia(url, MediaKind.STREAM, "m3u8", foundAt = at)

    @Test fun anEpisodeChangeKeepsOnlyWhatTheNewEpisodeAskedFor() {
        val items = listOf(m("old1", 1_000), m("old2", 5_000), m("new", 9_600))
        // the address changed at 10 000: only what was requested within the last 1.5 s belongs to the new page
        assertEquals(listOf("new"), MediaScope.afterNavigation(items, 10_000).map { it.url })
        assertEquals(emptyList<String>(), MediaScope.afterNavigation(items, 60_000).map { it.url })
        assertEquals(listOf("old2", "new"), MediaScope.afterNavigation(listOf(m("old2", 5_000), m("new", 6_000)), 6_000).map { it.url })
    }

    @Test fun onlyTheFragmentDoesNotCountAsANewPage() {
        assertTrue(MediaScope.samePage("https://a.com/watch/x/ep-1#t=3", "https://a.com/watch/x/ep-1#t=9"))
        assertFalse(MediaScope.samePage("https://a.com/watch/x/ep-1", "https://a.com/watch/x/ep-2"))
        assertFalse(MediaScope.samePage("https://a.com/w?ep=1", "https://a.com/w?ep=2"))
        assertFalse(MediaScope.samePage(null, "https://a.com/"))
    }

    @Test fun episodeNumbersAreFoundInCommonAddressShapes() {
        assertEquals("2", MediaScope.episodeOf("https://anikoto.cz/watch/sakamoto-days-sfdxz/ep-2"))
        assertEquals("12", MediaScope.episodeOf("https://x.com/watch/show/ep-012"))
        assertEquals("7", MediaScope.episodeOf("https://x.com/watch?v=abc&ep=7"))
        assertEquals("3", MediaScope.episodeOf("https://x.com/anime/show/episode-3"))
        assertEquals("5", MediaScope.episodeOf("https://x.com/anime/show/episode/5#top"))
        assertNull(MediaScope.episodeOf("https://x.com/watch/sakamoto-days-sfdxz"))
        assertNull(MediaScope.episodeOf("https://x.com/watch/deep-episodes"))
        assertNull(MediaScope.episodeOf("https://x.com/report?step=3"))
    }

    @Test fun aTitleThatAlreadySaysTheEpisodeIsLeftAlone() {
        assertTrue(MediaScope.titleHasEpisode("Sakamoto Days Episode 2 English Sub", "2"))
        assertTrue(MediaScope.titleHasEpisode("Sakamoto Days - Ep 2", "2"))
        assertTrue(MediaScope.titleHasEpisode("Sakamoto Days EP02", "2"))
        assertTrue(MediaScope.titleHasEpisode("Watch 2nd episode of X", "2"))
        assertFalse(MediaScope.titleHasEpisode("Sakamoto Days Episode 12", "2"))
        assertFalse(MediaScope.titleHasEpisode("Sakamoto Days", "2"))
        assertFalse(MediaScope.titleHasEpisode("Sakamoto Days Season 2", "2"))
    }

    @Test fun theTitleNamesTheEpisodeTheAddressIsOn() {
        val add = { n: String -> "Episode $n" }
        // the site leaves the title on episode 1 while the address moves on
        assertEquals("Watch Free! Sakamoto Days Episode 3 Online in HD - Anikoto", MediaScope.titleFor("Watch Free! Sakamoto Days Episode 1 Online in HD - Anikoto", "3", add))
        assertEquals("Show Ep 12 - Site", MediaScope.titleFor("Show Ep 1 - Site", "12", add))
        assertEquals("Show Ep. 7", MediaScope.titleFor("Show Ep. 2", "7", add))
        // already right, or no episode in the address: unchanged
        assertEquals("Show Episode 3 - Site", MediaScope.titleFor("Show Episode 3 - Site", "3", add))
        assertEquals("Show - Site", MediaScope.titleFor("Show - Site", null, add))
        // no episode in the title: the number is added
        assertEquals("Show - Site \u00b7 Episode 4", MediaScope.titleFor("Show - Site", "4", add))
        // a number that is not an episode number is left alone
        assertEquals("Show Season 2 \u00b7 Episode 5", MediaScope.titleFor("Show Season 2", "5", add))
    }
}
