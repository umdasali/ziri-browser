package com.ziribrowser.adblock

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

class RemoteRulesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val pub = Base64.getEncoder().encodeToString(pair.public.encoded)
    private fun sign(data: ByteArray, key: java.security.PrivateKey = pair.private): String =
        Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(key); update(data); sign() })
    private fun rules(version: Int, extra: String = "||ads.example^") = "! Title: t\n! Version: $version\n$extra\n"
    private fun rr(dir: File = tmp.newFolder(), base: String = "http://x", https: Boolean = false) = RemoteRules(dir, base, pub, https)

    // ---- signature ----------------------------------------------------------------------------
    @Test fun goodSignatureVerifiesAndAnyChangeFails() {
        val data = rules(1).toByteArray()
        val sig = sign(data)
        assertTrue(RulesSignature.verify(data, sig, pub))
        assertFalse(RulesSignature.verify((rules(1) + "x").toByteArray(), sig, pub)) // content changed
        // (signing is randomised, so the damaged signature must be made from this very one, not from a new signature of the same data)
        for (i in listOf(4, 10, 20, 40, 60)) {
            val damaged = sig.substring(0, i) + (if (sig[i] == 'A') 'B' else 'A') + sig.substring(i + 1)
            assertFalse("signature changed at $i", RulesSignature.verify(data, damaged, pub))
        }
        val other = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        assertFalse(RulesSignature.verify(data, sign(data, other.private), pub)) // signed by someone else
    }

    @Test fun garbageIsJustFalse() {
        val data = rules(1).toByteArray()
        assertFalse(RulesSignature.verify(data, "", pub))
        assertFalse(RulesSignature.verify(data, "not base64 !!!", pub))
        assertFalse(RulesSignature.verify(data, sign(data), "not a key"))
        assertFalse(RulesSignature.verify(data, sign(data), ""))
    }

    @Test fun theRulesFileInTheRepoIsSignedWithTheKeyInTheApp() {
        val body = File("../rules/ziri-rules.txt").readBytes()
        val sig = File("../rules/ziri-rules.txt.sig").readText()
        assertTrue("rules/ziri-rules.txt has changed since it was signed: run tools/sign-rules.sh", RulesSignature.verify(body, sig))
        assertNull(RemoteRules.problem(String(body)))
    }

    // ---- accepting a file -----------------------------------------------------------------------
    @Test fun acceptsAValidFileAndKeepsIt() {
        val r = rr(); val body = rules(3).toByteArray()
        assertEquals(RemoteRules.Outcome.Updated(3), r.accept(body, sign(body)))
        assertEquals(3, r.cachedVersion())
        assertTrue(r.cached()!!.contains("||ads.example^"))
    }

    @Test fun rejectsBadSignatureAndKeepsWhatItHad() {
        val r = rr(); val good = rules(2).toByteArray()
        r.accept(good, sign(good))
        val evil = rules(9, "||example.com^").toByteArray()
        assertEquals(RemoteRules.Outcome.Rejected("bad signature"), r.accept(evil, sign(good)))
        assertEquals(2, r.cachedVersion())
        assertFalse(r.cached()!!.contains("example.com^"))
    }

    @Test fun rejectsAnOlderSignedFile() {
        val r = rr(); val v5 = rules(5).toByteArray(); val v4 = rules(4).toByteArray()
        r.accept(v5, sign(v5))
        assertTrue(r.accept(v4, sign(v4)) is RemoteRules.Outcome.Rejected)
        assertEquals(5, r.cachedVersion())
        assertEquals(RemoteRules.Outcome.Unchanged, r.accept(v5, sign(v5)))
    }

    @Test fun rejectsMalformedFilesEvenWhenSigned() {
        val r = rr()
        fun rejected(text: String) { val b = text.toByteArray(); assertTrue(text.take(30), r.accept(b, sign(b)) is RemoteRules.Outcome.Rejected) }
        rejected("||ads.example^\n") // no version
        rejected("! Version: 0\n")
        rejected("! Version: abc\n")
        rejected(rules(1) + "a".repeat(1001)) // line too long
        rejected("! Version: 1\n" + "||a.example^\n".repeat(5001)) // too many lines
        rejected(rules(1) + "x".repeat(RemoteRules.MAX_BYTES)) // too large
        rejected(rules(1) + "\u0000")
        assertEquals(0, r.cachedVersion())
    }

    @Test fun aTamperedSavedFileIsNotUsed() {
        val dir = tmp.newFolder(); val r = rr(dir); val b = rules(2).toByteArray()
        r.accept(b, sign(b))
        val f = File(dir, "ziri-rules.bundle")
        f.writeText(f.readText().replace("ads.example", "bank.example"))
        assertNull(r.cached())
        assertEquals(0, r.cachedVersion())
    }

    @Test fun refusesPlainHttpInProduction() {
        val r = RemoteRules(tmp.newFolder(), "http://example.com/rules", pub, requireHttps = true)
        assertEquals(RemoteRules.Outcome.Rejected("not https"), r.refresh(OkHttpClient()))
    }

    // ---- the whole download, against a local server -----------------------------------------------
    private fun serve(files: Map<String, ByteArray>, status: Map<String, Int> = emptyMap(), block: (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        files.forEach { (path, bytes) ->
            server.createContext(path) { ex ->
                val code = status[path] ?: 200
                ex.sendResponseHeaders(code, if (code == 200) bytes.size.toLong() else -1); if (code == 200) ex.responseBody.write(bytes); ex.close()
            }
        }
        server.start()
        try { block("http://127.0.0.1:${server.address.port}") } finally { server.stop(0) }
    }

    @Test fun downloadsVerifiesAndSaves() {
        val body = rules(7).toByteArray()
        serve(mapOf("/ziri-rules.txt" to body, "/ziri-rules.txt.sig" to sign(body).toByteArray())) { base ->
            val r = rr(base = base)
            assertEquals(RemoteRules.Outcome.Updated(7), r.refresh(OkHttpClient()))
            assertEquals(RemoteRules.Outcome.Unchanged, r.refresh(OkHttpClient()))
            assertEquals(7, r.cachedVersion())
        }
    }

    @Test fun aServerThatSendsTheWrongSignatureChangesNothing() {
        val body = rules(7).toByteArray(); val other = rules(8).toByteArray()
        serve(mapOf("/ziri-rules.txt" to body, "/ziri-rules.txt.sig" to sign(other).toByteArray())) { base ->
            val r = rr(base = base)
            assertEquals(RemoteRules.Outcome.Rejected("bad signature"), r.refresh(OkHttpClient()))
            assertNull(r.cached())
        }
    }

    @Test fun oversizedAndMissingDownloadsAreRejected() {
        val big = ByteArray(RemoteRules.MAX_BYTES + 10) { 'a'.code.toByte() }
        serve(mapOf("/ziri-rules.txt" to big, "/ziri-rules.txt.sig" to "x".toByteArray())) { base ->
            assertTrue(rr(base = base).refresh(OkHttpClient()) is RemoteRules.Outcome.Rejected)
        }
        serve(mapOf("/ziri-rules.txt" to ByteArray(1), "/ziri-rules.txt.sig" to ByteArray(1)), mapOf("/ziri-rules.txt" to 404)) { base ->
            assertTrue(rr(base = base).refresh(OkHttpClient()) is RemoteRules.Outcome.Rejected)
        }
        assertNotNull(tmp)
    }

    // ---- what a rule may do ---------------------------------------------------------------------
    @Test fun sensitiveSitesAreRecognised() {
        for (h in listOf("accounts.google.com", "www.paypal.com", "hdfcbank.com", "netbanking.hdfcbank.com", "login.example.com", "pay.example.org", "incometax.gov.in", "nic.gov", "secure.shop.com", "mybank.co.uk", "checkout.shop.io", "id.paytm.com"))
            assertTrue(h, Sensitive.host(h))
        for (h in listOf("m.youtube.com", "www.youtube.com", "youtube.com", "kaa.lt", "9anime.mov", "yomi.to", "example.com", "en.wikipedia.org", "bbc.co.uk", "news.ycombinator.com"))
            assertFalse(h, Sensitive.host(h))
    }

    @Test fun scriptRulesOnSensitiveSitesAreIgnored() {
        val s = ScriptletSet()
        assertTrue(s.add("hdfcbank.com##+js(set, isAdmin, true)"))
        assertEquals("[]", s.forHost("www.hdfcbank.com"))
        assertEquals("[]", ScriptletSet().forHost("accounts.youtube.com")) // even the built-in YouTube rules
    }

    @Test fun scriptRuleLimits() {
        fun ok(rule: String): Boolean { val s = ScriptletSet(); s.add("example.com##+js($rule)"); return s.size == 1 }
        assertTrue(ok("set, a.b.c, false"))
        assertTrue(ok("json-prune, adPlacements playerAds"))
        assertTrue(ok("json-prune-fetch-response, entries.[-].x.isAd, , , propsToMatch, url:/reel_watch_sequence?"))
        assertFalse(ok("set, a.b, 'evil text'"))          // value not on the short list
        assertFalse(ok("set, a.b, 12345"))
        assertFalse(ok("set, __proto__.x, true"))          // would change every object
        assertFalse(ok("set, a.constructor.b, true"))
        assertFalse(ok("set, a.b(), true"))                // not a plain name
        assertFalse(ok("set, a['b'], true"))
        assertFalse(ok("json-prune, a.__proto__.b"))
        assertFalse(ok("json-prune, "))
        assertFalse(ok("json-prune-fetch-response, a.b, , , propsToMatch, url:/(a+)+\$/")) // a pattern, not plain text
        assertFalse(ok("set, ${"a".repeat(300)}, true"))
        assertFalse(ok("abort-on-property-read, foo"))     // not an action the app has
        assertFalse(ok("trusted-replace-xhr-response, x, y"))
    }

    @Test fun theBuiltInYouTubeRulesPassTheSameLimits() {
        val rules = ScriptletSet().forHost("m.youtube.com")
        assertTrue(rules.contains("ziri-strip-ads"))
        // Re-feed every built-in rule through the validator by rebuilding it as a list line.
        val s = ScriptletSet()
        val parsed = Regex("\\[(\"(?:[^\"\\\\]|\\\\.)*\"(?:,\"(?:[^\"\\\\]|\\\\.)*\")*)\\]").findAll(rules.drop(1).dropLast(1)).map { m ->
            Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(m.groupValues[1]).map { it.groupValues[1] }.toList()
        }.toList()
        assertEquals(8, parsed.size)
        for (r in parsed) assertTrue(r.toString(), ScriptletSet.valid(r))
        assertEquals(0, s.size)
    }
}
