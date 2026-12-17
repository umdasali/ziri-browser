package com.ziribrowser.adblock

/**
 * Element-hiding rules (`example.com##.ad-box`, `###banner`, `example.com#@#.ad-box`) from the filter lists.
 *
 * Network blocking can only stop requests; ads that come from the site's own address, empty ad frames and the
 * placeholders around blocked ads need to be hidden on the page. Only plain CSS selectors are used. Rules that need
 * a scripting engine (`:has-text()`, `:xpath()`, `:style()`, scriptlets …) are skipped rather than guessed.
 *
 * The rules come in three kinds:
 *  - site rules, found by the page's host;
 *  - generic rules keyed by a class or id (`.ad-banner`): used only when the page really has such an element, so a
 *    page never gets thousands of selectors it can't match;
 *  - generic rules with no class or id to key on (`a[href*="/go/"]`): a short list used on every page.
 */
class CosmeticSet {
    private class Sel(val css: String, val exclude: Array<String>?)

    private val always = ArrayList<Sel>()
    private val byKey = HashMap<String, ArrayList<Sel>>()
    private val bySite = HashMap<String, ArrayList<Sel>>()
    private val unhideSite = HashMap<String, HashSet<String>>()
    private val unhideAll = HashSet<String>()
    var size = 0
        private set

    /** Handles [line] if it is an element-hiding rule (even one that is then ignored). False means: not a cosmetic rule. */
    fun add(line: String): Boolean {
        val i = line.indexOf('#')
        if (i < 0 || line[0] == '!' || line[0] == '[') return false
        val exception: Boolean
        val sel: String
        when {
            line.startsWith("##", i) -> { exception = false; sel = line.substring(i + 2) }
            line.startsWith("#@#", i) -> { exception = true; sel = line.substring(i + 3) }
            // `#?#`, `#$#`, `#%#`, `#@?#` …: extended syntax. Recognised so it isn't mistaken for a network rule, then ignored.
            i + 2 < line.length && (line[i + 1] in "?$%" || (line[i + 1] == '@' && line[i + 2] in "?$%")) && domainsOk(line.substring(0, i)) -> return true
            else -> return false
        }
        val domains = line.substring(0, i)
        if (!domainsOk(domains)) return false
        val css = sel.trim()
        if (!selectorOk(css)) return true
        val include = ArrayList<String>()
        val exclude = ArrayList<String>()
        if (domains.isNotEmpty()) for (d in domains.split(',')) {
            val x = d.trim().lowercase()
            if (x.isEmpty()) continue
            if (x.startsWith("~")) exclude += x.substring(1) else include += x
        }
        if (exception) {
            if (include.isEmpty()) unhideAll += css else include.forEach { unhideSite.getOrPut(it) { HashSet() } += css }
            return true
        }
        size++
        val ex = exclude.takeIf { it.isNotEmpty() }?.toTypedArray()
        val rule = Sel(css, ex)
        if (include.isNotEmpty()) { include.forEach { bySite.getOrPut(it) { ArrayList(2) }.add(rule) }; return true }
        val key = keyOf(css)
        if (key == null) always.add(rule) else byKey.getOrPut(key) { ArrayList(2) }.add(rule)
        return true
    }

    private fun domainsOk(d: String) = d.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == ',' || it == '~' || it == '*' || it == '_' }

    private fun selectorOk(s: String): Boolean {
        if (s.isEmpty() || s.length > 400 || s[0] == '+' || s[0] == '^') return false
        if (s.indexOf('{') >= 0 || s.indexOf('}') >= 0) return false
        return procedural.none { s.contains(it) }
    }

    /** `.ad-box`, `#banner`, `div.ad-box > a` → the first class or id it needs; null when there isn't one to key on (or it has a comma list). */
    private fun keyOf(s: String): String? {
        if (s.indexOf(',') >= 0 || s.indexOf('\\') >= 0) return null
        var i = 0
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '-')) i++ // optional tag name
        if (i >= s.length || (s[i] != '.' && s[i] != '#')) return null
        var j = i + 1
        while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '-' || s[j] == '_')) j++
        if (j == i + 1) return null
        // `.a:not(.b)`-style rules still need `.a`, so the first token is a valid key. A rule that continues with another
        // class on the same element (`.a.b`) is keyed by the first one as well.
        return s.substring(i, j)
    }

    /** Host and its parent domains, plus the wildcard forms (`example.*`) some rules use. */
    private fun candidates(host: String): List<String> {
        val out = ArrayList<String>(8)
        var h = host
        while (true) {
            out += h
            val last = h.lastIndexOf('.')
            if (last > 0) {
                out += h.substring(0, last) + ".*"
                val second = h.lastIndexOf('.', last - 1)
                // example.co.uk: `example.*` stands for the whole co.uk ending too.
                if (second > 0 && h.length - last - 1 == 2 && h.substring(second + 1, last) in secondLevel) out += h.substring(0, second) + ".*"
            }
            val dot = h.indexOf('.')
            if (dot < 0 || h.indexOf('.', dot + 1) < 0) break
            h = h.substring(dot + 1)
        }
        return out
    }

    private fun hidden(rule: Sel, host: String, unhide: List<Set<String>>): Boolean {
        if (rule.css in unhideAll) return true
        if (unhide.any { rule.css in it }) return true
        val ex = rule.exclude ?: return false
        return ex.any { host == it || host.endsWith(".$it") }
    }

    private fun css(rules: List<Sel>, host: String, unhide: List<Set<String>>, out: StringBuilder) {
        for (r in rules) if (!hidden(r, host, unhide)) out.append(r.css).append("{display:none!important}\n")
    }

    /** Stylesheet for a page on [host]: the site's own rules and the generic ones that apply to every page. */
    fun forHost(host: String): String {
        val cand = candidates(host)
        val unhide = cand.mapNotNull { unhideSite[it] }
        val sb = StringBuilder()
        for (c in cand) bySite[c]?.let { css(it, host, unhide, sb) }
        css(always, host, unhide, sb)
        return sb.toString()
    }

    /** Stylesheet for the classes and ids a page on [host] has just shown (each a list of names). */
    fun forTokens(host: String, classes: List<String>, ids: List<String>): String {
        if (byKey.isEmpty()) return ""
        val unhide = candidates(host).mapNotNull { unhideSite[it] }
        val sb = StringBuilder()
        for (c in classes) byKey[".$c"]?.let { css(it, host, unhide, sb) }
        for (d in ids) byKey["#$d"]?.let { css(it, host, unhide, sb) }
        return sb.toString()
    }

    private companion object {
        /** Selector syntax that only a scripted filter engine understands; a browser would drop the whole rule. */
        val secondLevel = setOf("co", "com", "org", "net", "gov", "edu", "ac", "or", "ne", "go")
        val procedural = listOf(
            ":has-text(", ":-abp-", ":xpath(", ":matches-", ":upward(", ":remove(", ":remove-", ":style(", ":contains(", ":min-text-length(",
            ":others(", ":watch-attr(", ":nth-ancestor(", ":if(", ":if-not(", ":not-has", ":has-attr", "+js(",
        )
    }
}
