package com.ziribrowser.adblock

/**
 * Script rules (`youtube.com##+js(json-prune, adPlacements)`) from the filter lists.
 *
 * Some ads can't be stopped by blocking a request or hiding an element: YouTube, for one, lists its ads inside the same data
 * that describes the video. A script rule names a small, fixed action to run on the page before its own scripts run (remove
 * a field from data the page reads, pin a variable to a value). Only the actions the app itself contains can be named: a list
 * can choose between them and give them arguments, but can never bring code of its own.
 */
class ScriptletSet {
    private val bySite = HashMap<String, ArrayList<List<String>>>()
    var size = 0
        private set

    /** Handles [line] if it is a script rule (even one that is then ignored). False means: not a script rule. */
    fun add(line: String): Boolean {
        val hide = line.indexOf("##+js(")
        val unhide = line.indexOf("#@#+js(")
        if (hide < 0 && unhide < 0) return false
        if (unhide >= 0 || !line.endsWith(")")) return true
        val domains = line.substring(0, hide)
        if (domains.isEmpty() || domains.contains('*') || domains.contains('/')) return true // every site, or entity/regex forms: not supported
        val args = splitArgs(line.substring(hide + 6, line.length - 1))
        val name = args.firstOrNull() ?: return true
        val canonical = ALIASES[name] ?: return true
        val rule = listOf(canonical) + args.drop(1)
        if (!valid(rule)) return true // a rule that asks for more than the engine allows is dropped, not trimmed
        val sites = domains.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() && !it.startsWith("~") }
        if (sites.isEmpty()) return true
        size++
        for (s in sites) bySite.getOrPut(s) { ArrayList(2) }.add(rule)
        return true
    }

    /** The rules for [host], as JSON: a list of `[name, arg, arg …]`. Includes the built-in YouTube rules, so it works before the lists have loaded. */
    fun forHost(host: String): String = rulesFor(host, bySite)

    companion object {
        /** Names a list may use, mapped to the one action each stands for. */
        private val ALIASES = mapOf(
            "set" to "set", "set-constant" to "set",
            "json-prune" to "json-prune",
            "json-prune-fetch-response" to "json-prune-fetch", "json-prune-xhr-response" to "json-prune-fetch",
        )

        /** Names that real YouTube ads live under in the data the site reads. */
        private val YT_PATHS = "playerResponse.adPlacements playerResponse.playerAds playerResponse.adSlots adPlacements playerAds adSlots"

        /** Rules that always apply on YouTube, whether or not the lists have loaded. */
        private val BUILTIN_YT = listOf(
            listOf("set", "ytInitialPlayerResponse.playerAds", "undefined"),
            listOf("set", "ytInitialPlayerResponse.adPlacements", "undefined"),
            listOf("set", "ytInitialPlayerResponse.adSlots", "undefined"),
            listOf("set", "playerResponse.adPlacements", "undefined"),
            listOf("json-prune", YT_PATHS),
            listOf("json-prune-fetch", YT_PATHS, "", "", "propsToMatch", "url:/youtubei/v1/player"),
            listOf("json-prune-fetch", "entries.[-].command.reelWatchEndpoint.adClientParams.isAd", "", "", "propsToMatch", "url:/reel_watch_sequence"),
            // Ads that sit among the videos in feeds and search results (home, Shorts, related): removed from the lists the page reads.
            listOf("ziri-strip-ads", "youtubei/v1/"),
        )

        private val SAFE_VALUES = setOf("undefined", "false", "true", "null", "", "0", "1", "noopFunc", "trueFunc", "falseFunc")
        private val NAME = Regex("[A-Za-z_][A-Za-z0-9_]*")
        private val FORBIDDEN = setOf("__proto__", "prototype", "constructor")
        private const val MAX_ARG = 800

        private fun pathOk(path: String, wildcards: Boolean): Boolean {
            if (path.isEmpty() || path.length > 200) return false
            val parts = path.split('.')
            return parts.all { it !in FORBIDDEN && (NAME.matches(it) || (wildcards && (it == "[-]" || it == "[]" || it == "*"))) }
        }

        /** Rules from a list can only ask for what the page script can do safely: named fields, plain values, plain-text address matches. */
        internal fun valid(rule: List<String>): Boolean {
            if (rule.size > 8 || rule.any { it.length > MAX_ARG }) return false
            val a = rule.drop(1)
            return when (rule[0]) {
                "set" -> a.size in 2..3 && pathOk(a[0], false) && a[1] in SAFE_VALUES
                "json-prune" -> pruneOk(a.getOrNull(0))
                "json-prune-fetch" -> pruneOk(a.getOrNull(0)) && urlMatchOk(a)
                "ziri-strip-ads" -> a.size == 1 && plainMatch(a[0])
                else -> false
            }
        }

        private fun pruneOk(spec: String?): Boolean {
            val tokens = spec.orEmpty().split(Regex("\\s+")).filter { it.isNotEmpty() && it != "important" }
            return tokens.isNotEmpty() && tokens.size <= 20 && tokens.all { pathOk(it, true) }
        }

        /** A text to look for in the address. Never a regular expression (`/.../`): a pattern from a list could be made to hang the page. */
        private fun plainMatch(s: String) = s.isNotEmpty() && s.length <= 200 && s.none { it <= ' ' || it > '~' } && !(s.length > 2 && s.startsWith("/") && s.endsWith("/"))

        private fun urlMatchOk(a: List<String>): Boolean {
            val i = a.indexOf("propsToMatch")
            if (i < 0) return true
            val v = a.getOrNull(i + 1) ?: return false
            return v.startsWith("url:") && plainMatch(v.removePrefix("url:"))
        }

        private fun isYouTube(host: String) =
            host == "youtube.com" || host.endsWith(".youtube.com") || host == "youtube-nocookie.com" || host.endsWith(".youtube-nocookie.com") ||
                host == "youtubekids.com" || host.endsWith(".youtubekids.com")

        private fun rulesFor(host: String, bySite: Map<String, List<List<String>>>): String {
            val h = host.lowercase().removePrefix("www.")
            if (Sensitive.host(h)) return "[]"
            val out = ArrayList<List<String>>()
            var d = h
            while (true) {
                bySite[d]?.let { out += it }
                val dot = d.indexOf('.')
                if (dot < 0 || d.indexOf('.', dot + 1) < 0) break // stop at the registrable pair
                d = d.substring(dot + 1)
            }
            if (isYouTube(h)) out += BUILTIN_YT
            return toJson(out.distinct())
        }

        /** Splits `a, b\, c, 'd e'` into arguments (a backslash keeps a comma inside an argument; surrounding quotes are dropped). */
        internal fun splitArgs(s: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var quote = '\u0000'
            var i = 0
            while (i < s.length) {
                val c = s[i]
                when {
                    c == '\\' && i + 1 < s.length && s[i + 1] == ',' -> { cur.append(','); i++ }
                    quote != '\u0000' -> if (c == quote) quote = '\u0000' else cur.append(c)
                    (c == '\'' || c == '"') && cur.isBlank() -> quote = c
                    c == ',' -> { out += cur.toString().trim(); cur.setLength(0) }
                    else -> cur.append(c)
                }
                i++
            }
            out += cur.toString().trim()
            return out
        }

        internal fun toJson(rules: List<List<String>>): String {
            val sb = StringBuilder("[")
            rules.forEachIndexed { i, r ->
                if (i > 0) sb.append(',')
                sb.append('[')
                r.forEachIndexed { j, a ->
                    if (j > 0) sb.append(',')
                    sb.append('"')
                    for (c in a) when {
                        c == '"' -> sb.append("\\\"")
                        c == '\\' -> sb.append("\\\\")
                        c == '\n' -> sb.append("\\n")
                        c < ' ' -> sb.append(' ')
                        else -> sb.append(c)
                    }
                    sb.append('"')
                }
                sb.append(']')
            }
            return sb.append(']').toString()
        }
    }
}
