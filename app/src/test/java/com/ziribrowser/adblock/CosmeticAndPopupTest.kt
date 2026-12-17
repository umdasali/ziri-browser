package com.ziribrowser.adblock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CosmeticAndPopupTest {
    private fun cosmetic(vararg rules: String) = CosmeticSet().also { s -> rules.forEach { s.add(it) } }
    private fun popup(set: FilterSet, url: String, page: String) = set.blocksPopup(Request(url, page, ResType.POPUP))

    // ---- element hiding ----------------------------------------------------------------------------
    @Test fun siteRuleAppliesToThatSiteAndItsSubdomains() {
        val c = cosmetic("kaa.lt###ad-player-cover", "example.com##.promo")
        assertTrue(c.forHost("kaa.lt").contains("#ad-player-cover{display:none!important}"))
        assertTrue(c.forHost("m.kaa.lt").contains("#ad-player-cover"))
        assertFalse(c.forHost("other.org").contains("ad-player-cover"))
        assertFalse(c.forHost("kaa.lt").contains(".promo"))
    }

    @Test fun excludedSiteAndUnhideExceptionAreHonoured() {
        val c = cosmetic("example.com,~sub.example.com##.promo", "shop.org##.deal", "shop.org#@#.deal")
        assertTrue(c.forHost("example.com").contains(".promo"))
        assertFalse(c.forHost("sub.example.com").contains(".promo"))
        assertFalse(c.forHost("shop.org").contains(".deal"))
    }

    @Test fun wildcardTopLevelDomainMatches() {
        val c = cosmetic("hianimez.*##.pop")
        assertTrue(c.forHost("hianimez.to").contains(".pop"))
        assertTrue(c.forHost("hianimez.co.uk").contains(".pop"))
        assertFalse(c.forHost("hianimez.example.com").contains(".pop"))
    }

    @Test fun genericRulesWithAClassOrIdAreOnlyUsedWhenThePageHasIt() {
        val c = cosmetic("##.ad-banner", "###sponsor-box", "##div.top-ad > a", "##a[href*=\"/go/\"]")
        val page = c.forHost("example.com")
        assertFalse(page.contains(".ad-banner"))
        assertTrue(page.contains("a[href*=\"/go/\"]")) // nothing to key on: always applied
        val seen = c.forTokens("example.com", listOf("ad-banner", "x"), listOf("sponsor-box"))
        assertTrue(seen.contains(".ad-banner{display:none!important}") && seen.contains("#sponsor-box"))
        assertEquals("", c.forTokens("example.com", listOf("article", "main"), listOf("content")))
        assertTrue(c.forTokens("example.com", listOf("top-ad"), emptyList()).contains("div.top-ad > a"))
    }

    @Test fun rulesNeedingAScriptEngineAreSkipped() {
        val c = cosmetic(
            "example.com##.a:has-text(Sponsored)", "example.com##.b:xpath(//div)", "example.com##.c:style(color: red)",
            "example.com##+js(abort-on-property-read, x)", "example.com#?#.d:-abp-has(.e)", "example.com#\$#.f { display:none }",
            "example.com##.good",
        )
        val css = c.forHost("example.com")
        assertTrue(css.contains(".good"))
        assertFalse(css.contains("Sponsored") || css.contains("xpath") || css.contains("style(") || css.contains("abp"))
    }

    @Test fun networkRulesWithAHashAreNotTakenForCosmeticOnes() {
        val c = CosmeticSet()
        assertFalse(c.add("||example.com/page#anchor^"))
        assertFalse(c.add("! comment ## here"))
        assertFalse(c.add("/path/#section"))
    }

    // ---- pop-ups -----------------------------------------------------------------------------------
    @Test fun popupRulesBlockNewWindowsOnly() {
        val s = FilterSet().also { it.add("||adnet.example^\$popup"); it.add("||adnet.example/ok^\$popup") }
        assertTrue(popup(s, "https://adnet.example/x", "https://site.org/"))
        assertFalse(s.blocks(Request("https://adnet.example/x.js", "https://site.org/", ResType.SCRIPT))) // not a block rule for ordinary loads
    }

    @Test fun popupExceptionAndThirdPartyOption() {
        val s = FilterSet().also { it.add("||ads.example^\$popup,third-party"); it.add("@@||ads.example/fine^\$popup") }
        assertTrue(popup(s, "https://ads.example/go", "https://site.org/"))
        assertFalse(popup(s, "https://ads.example/go", "https://ads.example/"))
        assertFalse(popup(s, "https://ads.example/fine", "https://site.org/"))
    }

    @Test fun popupRuleLimitedToDomain() {
        val s = FilterSet().also { it.add("||x.example^\$popup,domain=stream.tv|~safe.stream.tv") }
        assertTrue(popup(s, "https://x.example/", "https://stream.tv/watch"))
        assertFalse(popup(s, "https://x.example/", "https://other.org/"))
        assertFalse(popup(s, "https://x.example/", "https://safe.stream.tv/"))
    }

    // ---- our own list ------------------------------------------------------------------------------
    private val ziri = FilterSet().also { s -> File("src/main/assets/filters/ziri-ads.txt").bufferedReader().use(s::addAll) }

    @Test fun throwawayTopLevelDomainsAreBlockedWhenThirdParty() {
        for (type in listOf(ResType.UNKNOWN, ResType.SCRIPT, ResType.SUBDOC, ResType.XHR)) {
            assertTrue(ziri.blocks(Request("https://ug.acetolgrumps.cfd/mtn/1", "https://9anime.mov/", type)))
            assertTrue(ziri.blocks(Request("https://ys.cloabdat.cyou/sbx/f/1?x=1", "https://9anime.mov/", type)))
        }
        assertTrue(popup(ziri, "https://oc.moondogwhindle.cfd/x", "https://9anime.mov/"))
    }

    @Test fun throwawayDomainRuleDoesNotTouchOrdinarySites() {
        for (u in listOf("https://cfd.example.com/a.js", "https://example.com/cfd", "https://www.cfdtrading.com/a.js", "https://api.example.org/icu/x")) {
            assertFalse(u, ziri.blocks(Request(u, "https://example.org/", ResType.SCRIPT)))
        }
        // the site itself on such a domain is not "third-party" to itself
        assertFalse(ziri.blocks(Request("https://my.site.cfd/app.js", "https://my.site.cfd/", ResType.SCRIPT)))
    }

    @Test fun observedAdFramesAreBlocked() {
        assertTrue(ziri.blocks(Request("https://jpegmafia.xyz/nati?s=home", "https://kaa.lt/", ResType.SUBDOC)))
        // krussdomi.com also serves kaa.lt's real video player: only its ad pages are blocked (by AdGuard's own rules)
        assertFalse(ziri.blocks(Request("https://krussdomi.com/cat-player/player?id=1", "https://kaa.lt/", ResType.SUBDOC)))
    }

    // ---- the real lists ----------------------------------------------------------------------------
    @Test fun bundledListsGiveRealCosmeticAndPopupRules() {
        val set = FilterSet()
        for (n in listOf("easylist.txt", "ubo-filters.txt", "ubo-badware.txt", "adguard-mobile.txt", "adguard-base-delta.txt", "ziri-ads.txt"))
            File("src/main/assets/filters/$n").bufferedReader().use(set::addAll)
        assertTrue("cosmetic rules ${set.cosmetic.size}", set.cosmetic.size > 10_000)
        assertTrue(set.cosmetic.forHost("kaa.lt").contains("#ad-player-cover"))
        assertTrue(set.blocks(Request("https://kaa.lt/csc/nxtraw.js", "https://kaa.lt/", ResType.SCRIPT)))
        println("COSMETIC rules=${set.cosmetic.size} always=${set.cosmetic.forHost("example.com").length} chars")
    }

    // ---- rotating ad-network URL shape ---------------------------------------------------------------
    @Test fun adNetworkUrlShapeIsRecognised() {
        assertTrue(looksLikeAdNetworkPath("https://sw.wrackichs.com/rpn3hoYpLkdnL1/142074", ResType.SCRIPT))
        assertTrue(looksLikeAdNetworkPath("https://ug.acetolgrumps.cfd/r6b218ca531350/152726", ResType.UNKNOWN))
        assertTrue(looksLikeAdNetworkPath("https://m984.x.cfd/sze3bZ9GB81PTXV4c7ClLBX/142075?a=1", ResType.SUBDOC))
        assertTrue(looksLikeAdNetworkPath("https://bancadeltempoidea.org/22/1631b000469cb83859eb7b27d3b4540b", ResType.SCRIPT))
    }

    @Test fun adNetworkUrlShapeLeavesOrdinaryUrlsAlone() {
        for (u in listOf(
            "https://www.youtube.com/embed/dQw4w9WgXcQ", "https://cdn.example.com/assets/12345", "https://example.com/v2/123456",
            "https://example.com/abcdefghijkl/123456", // no digit in the id: a word, not a random id
            "https://example.com/Ab3dEf6hIj9lMn/123456/extra", "https://example.com/Ab3dEf6hIj9lMn/12", "https://example.com/static/app.js",
            "https://www.gravatar.com/avatar/1631b000469cb83859eb7b27d3b4540b",
        )) assertFalse(u, looksLikeAdNetworkPath(u, ResType.SCRIPT))
        // images and styles are never judged by shape
        assertFalse(looksLikeAdNetworkPath("https://sw.wrackichs.com/rpn3hoYpLkdnL1/142074", ResType.IMAGE))
    }

    @Test fun adFrameAttributeIsHidden() {
        val set = FilterSet().also { s -> File("src/main/assets/filters/ziri-ads.txt").bufferedReader().use(s::addAll) }
        assertTrue(set.cosmetic.forHost("yomi.to").contains("[data-shb]{display:none!important}"))
    }

    @Test fun realPopupUrlsFromLogs() {
        val set = FilterSet()
        for (n in listOf("easylist.txt", "ubo-filters.txt", "ubo-badware.txt", "adguard-mobile.txt", "adguard-base-delta.txt", "ziri-ads.txt"))
            File("src/main/assets/filters/$n").bufferedReader().use(set::addAll)
        val u = "https://um.nakulayodeled.cyou/cx/0Z5Kce_H1fJRdHZqp5CDQ7BOGq5pOdK0VLA2NIE0d1noKtzFzvrAJin06n*CYzkly7pjSHvSDzvsx7lYqHe_eNk3JzRDdx_4fhBtSgXaIzT1omDeUa6on*W6l7dyj5Tty9wTU2kOielzJ8DA8PX8d8e2KIgIfVDHoZ_3oZ8fD6"
        assertTrue(popup(set, u, "https://9anime.mov/"))
        assertTrue(popup(ziri, u, "https://9anime.mov/"))
    }

    @Test fun timeEachList() {
        for (n in listOf("easylist.txt", "easyprivacy.txt", "ubo-filters.txt", "ubo-badware.txt", "adguard-mobile.txt", "adguard-base-delta.txt", "ziri-ads.txt")) {
            val f = File("src/main/assets/filters/$n")
            val t = System.nanoTime()
            val set = FilterSet()
            f.bufferedReader().use(set::addAll)
            println("LISTTIME $n lines=${f.readLines().size} ms=${(System.nanoTime() - t) / 1_000_000} net=${set.blockCount} cos=${set.cosmetic.size}")
        }
    }
}
