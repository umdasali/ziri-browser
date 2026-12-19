package com.ziribrowser.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptletsTest {
    @Test fun parsesSupportedRulesAndSkipsOthers() {
        val s = ScriptletSet()
        assertTrue(s.add("example.com##+js(json-prune, ads.list, , propsToMatch, url:/api)"))
        assertTrue(s.add("example.com##+js(set-constant, foo.bar, false)"))
        assertTrue(s.add("example.com##+js(abort-on-property-read, foo)")) // handled (ignored): not a cosmetic rule
        assertTrue(s.add("example.*##+js(set, a, 1)")) // entity form: ignored
        assertTrue(s.add("##+js(set, a, 1)")) // every site: ignored
        assertFalse(s.add("example.com##.banner"))
        assertFalse(s.add("||example.com^"))
        assertEquals(2, s.size)
        val rules = s.forHost("www.example.com")
        assertTrue(rules, rules.contains("\"json-prune\",\"ads.list\""))
        assertTrue(rules, rules.contains("\"set\",\"foo.bar\",\"false\""))
        assertEquals("[]", s.forHost("other.org"))
    }

    @Test fun youtubeAlwaysHasBuiltInRules() {
        val s = ScriptletSet()
        for (h in listOf("m.youtube.com", "www.youtube.com", "youtube.com", "music.youtube.com", "youtube-nocookie.com")) {
            val r = s.forHost(h)
            assertTrue("$h: $r", r.contains("ytInitialPlayerResponse.adPlacements") && r.contains("ziri-strip-ads"))
        }
        assertEquals("[]", s.forHost("notyoutube.com"))
        assertEquals("[]", s.forHost("youtube.com.evil.org"))
    }

    @Test fun argumentSplitting() {
        assertEquals(listOf("json-prune", "a b", "", "x,y"), ScriptletSet.splitArgs("json-prune, 'a b', , x\\,y"))
    }

    @Test fun realListsGiveYoutubeRulesButNoUnsupportedNames() {
        val s = FilterSet()
        java.io.File("src/main/assets/filters/ubo-filters.txt").bufferedReader().use { s.addAll(it) }
        val rules = s.scriptlets.forHost("m.youtube.com")
        assertTrue(rules, rules.contains("json-prune-fetch"))
        assertFalse(rules, rules.contains("trusted-"))
        assertTrue(s.scriptlets.size > 0)
    }
}
