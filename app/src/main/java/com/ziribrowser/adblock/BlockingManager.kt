package com.ziribrowser.adblock

import com.ziribrowser.R
import com.ziribrowser.ziriString
import android.content.Context
import android.net.ConnectivityManager
import com.ziribrowser.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request as HttpRequest
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Per-site override. Both false = the site is allow-listed (nothing is blocked there). */
data class SiteBlock(val ads: Boolean = true, val trackers: Boolean = true, val shield: Boolean = true) {
    /** Ads and trackers are both allowed here. (The fingerprint shield has its own switch.) */
    val allowListed get() = !ads && !trackers
}

data class BlockingConfig(val ads: Boolean = true, val trackers: Boolean = true, val sites: Map<String, SiteBlock> = emptyMap())

data class FilterStatus(
    val loaded: Boolean = false, val adRules: Int = 0, val trackerRules: Int = 0,
    val updatedAt: Long = 0, val updating: Boolean = false, val message: String? = null,
)

/**
 * Ad and tracker blocking from EasyList and EasyPrivacy (plus Ziri's own list of analytics endpoints).
 * Lists ship inside the app and can be refreshed over HTTPS. Parsing happens on a background thread a moment
 * after start-up, so launching the app is not slowed down; until then pages simply load unfiltered.
 */
class BlockingManager(
    private val context: Context, private val scope: CoroutineScope, private val settings: SettingsRepository,
    /** The app's shared HTTP client (goes through Tor when Tor is on). */
    private val client: () -> OkHttpClient,
) {
    /** Off when the person has turned off automatic list updates (manual update still works). */
    @Volatile var autoUpdate = true
    @Volatile var config = BlockingConfig()
        private set
    @Volatile private var ads: FilterSet? = null
    @Volatile private var trackers: FilterSet? = null

    @Volatile private var loadLatch = java.util.concurrent.CountDownLatch(1)
    @Volatile private var loading = false
    private val _status = MutableStateFlow(FilterStatus())
    val status: StateFlow<FilterStatus> = _status

    private val dir = File(context.filesDir, "filters")
    /** The project's own rules, published between app releases (signed; see RemoteRules.kt). Kept apart from the lists so clearing a damaged list never touches them. */
    private val remoteRules = RemoteRules(File(context.filesDir, "rules"))
    private val prefs = context.getSharedPreferences("filters", Context.MODE_PRIVATE)

    private var unloadJob: kotlinx.coroutines.Job? = null

    fun start() {
        scope.launch {
            settings.blocking.collect { c ->
                config = c
                // With both switches off nothing is checked, so the lists don't need to sit in memory (about 30 MB).
                // Switching back on soon after must not re-parse them (about 2 s on a phone, during which pages wait), so they stay a few minutes.
                unloadJob?.cancel()
                if (!c.ads && !c.trackers) unloadJob = launch { delay(5 * 60_000L); if (!config.ads && !config.trackers) unload() } else ensureLoaded()
            }
        }
        scope.launch(Dispatchers.Default) {
            delay(1000)
            _status.update { it.copy(updatedAt = prefs.getLong("updated", 0)) }
            // Refresh the lists about weekly, only on an unmetered connection.
            delay(20_000)
            if (System.currentTimeMillis() - prefs.getLong("updated", 0) > 7L * 24 * 3600 * 1000 && !isMetered() && autoUpdate && (config.ads || config.trackers)) update()
            else if (System.currentTimeMillis() - prefs.getLong("rulesChecked", 0) > 20L * 3600 * 1000 && !isMetered() && autoUpdate && config.ads) refreshRules()
        }
    }

    /** Checks for newer published rules (a small download, at most about daily) and applies them. */
    suspend fun refreshRules(): Boolean = withContext(Dispatchers.IO) {
        val http = client().newBuilder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        val outcome = remoteRules.refresh(http)
        // Only a reachable server counts as a check; a failed attempt is tried again at the next start.
        if (outcome !is RemoteRules.Outcome.Rejected || outcome.reason == "older than the saved rules") prefs.edit().putLong("rulesChecked", System.currentTimeMillis()).apply()
        if (outcome is RemoteRules.Outcome.Updated) { runCatching { load() }; true } else false
    }

    /** Loads the lists in the background (once). Always releases anyone waiting, even if loading fails. */
    /** When loading last failed outright; until a minute has passed nothing retries (each request would otherwise re-parse and wait). */
    @Volatile private var failedAt = 0L

    private fun ensureLoaded() {
        synchronized(this) {
            if (ads != null || loading || System.currentTimeMillis() - failedAt < 60_000) return
            loading = true
            loadLatch = java.util.concurrent.CountDownLatch(1)
        }
        val latch = loadLatch
        scope.launch(Dispatchers.Default) {
            try {
                try { load() } catch (e: Exception) {
                    // A damaged downloaded list: drop it and use the copy built into the app.
                    runCatching { dir.listFiles()?.forEach { it.delete() } }
                    // Only a load that really failed starts the cool-down. Finding blocking switched off is not a failure, and must not
                    // keep blocking off for a minute after the person turns it back on.
                    if (runCatching { load() }.isFailure) failedAt = System.currentTimeMillis()
                }
            } finally {
                loading = false
                latch.countDown()
            }
        }
    }

    private fun unload() {
        synchronized(this) { ads = null; trackers = null }
        _status.update { it.copy(loaded = false) }
    }

    private fun isMetered() = (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered

    private fun open(name: String) =
        File(dir, name).takeIf { it.isFile }?.inputStream() ?: context.assets.open("filters/$name")

    private fun build(names: List<String>): FilterSet = FilterSet().also { set ->
        for (n in names) open(n).bufferedReader().use(set::addAll)
    }

    private fun load() {
        // Both switches off while this ran (or a manual update with blocking off): don't keep ~30 MB of lists in memory for nothing.
        if (!config.ads && !config.trackers) return
        // Ad blocking goes live as soon as its lists are parsed; the (smaller) tracker lists follow.
        val a = build(AD_LISTS)
        // The published rules go in last: they are the newest word on what to block.
        remoteRules.cached()?.let { a.addAll(java.io.BufferedReader(java.io.StringReader(it))) }
        ads = a
        val t = build(listOf("easyprivacy.txt", "analytics.txt"))
        trackers = t
        _status.update { it.copy(loaded = true, adRules = a.blockCount, trackerRules = t.blockCount) }
    }

    /** Downloads fresh lists over HTTPS. A list is only replaced if it parses into a sensible number of rules. */
    suspend fun update(): Boolean = withContext(Dispatchers.IO) {
        _status.update { it.copy(updating = true, message = null) }
        try {
            dir.mkdirs()
            val http = client().newBuilder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            for (l in REMOTE_LISTS) {
                try { fetch(http, l) } catch (e: Exception) { if (l.core) throw e } // the extra lists are best effort
            }
            runCatching { remoteRules.refresh(http) } // best effort; load() below picks up whatever is saved
            prefs.edit().putLong("rulesChecked", System.currentTimeMillis()).apply()
            load()
            val now = System.currentTimeMillis()
            prefs.edit().putLong("updated", now).apply()
            _status.update { it.copy(updating = false, updatedAt = now, message = ziriString(R.string.filter_lists_updated)) }
            true
        } catch (e: Exception) {
            _status.update { it.copy(updating = false, message = ziriString(R.string.couldn_t_update, e.message ?: ziriString(R.string.network_error))) }
            false
        }
    }

    /** Downloads one list to disk and swaps it in only if it parses into a sensible number of rules. */
    private fun fetch(http: OkHttpClient, l: RemoteList) {
        val tmp = File(dir, "${l.name}.tmp")
        http.newCall(HttpRequest.Builder().url(l.url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            r.body.byteStream().use { input -> tmp.outputStream().use { input.copyTo(it) } } // streamed to disk, never held in memory
        }
        val head = tmp.bufferedReader().use { it.readLine().orEmpty() }
        val probe = FilterSet().also { s -> tmp.bufferedReader().use(s::addAll) }
        val headOk = !l.core || head.startsWith("[Adblock")
        if (!headOk || probe.blockCount + probe.cosmetic.size < l.minRules) { tmp.delete(); throw IOException("Unexpected list contents") }
        if (!tmp.renameTo(File(dir, l.name))) throw IOException("Could not save the list")
    }

    fun clearMessage() { _status.update { it.copy(message = null) } }

    // ---- per-site settings ----------------------------------------------------------------------------
    private fun norm(host: String) = host.lowercase().removePrefix("www.")

    /** The override that applies to [host] (the most specific saved site), or null. */
    fun siteFor(host: String): SiteBlock? {
        val h = norm(host)
        return config.sites.entries.filter { h == it.key || h.endsWith("." + it.key) }.maxByOrNull { it.key.length }?.value
    }

    /** What is actually blocked on [host] right now, combining the global switches with the site's own. */
    fun effectiveFor(host: String): SiteBlock {
        val s = siteFor(host)
        return SiteBlock(config.ads && (s?.ads ?: true), config.trackers && (s?.trackers ?: true))
    }

    fun siteKey(host: String) = norm(host)

    /** True if ads are blocked on [host], so empty ad slots should be hidden there too. */
    fun hidesAdSlots(host: String) = ads != null && effectiveFor(host).ads

    // ---- pop-ups and page cosmetics --------------------------------------------------------------------
    /**
     * True if a new window that is about to open [url] (opened from the page [openerUrl]) should be closed. Pop-up rules from the
     * lists decide, and so does the ordinary ad list: a window that goes straight to an ad network is an ad, whatever the rule says.
     */
    fun blocksPopup(url: String, openerUrl: String): Boolean {
        val cfg = config
        if (!cfg.ads) return false
        val a = ads ?: return false
        val req = Request(url, openerUrl, ResType.POPUP)
        if (req.host.isEmpty() || isSafe(req)) return false
        if (!effectiveFor(req.pageHost).ads) return false
        if (a.blocksPopup(req)) return true
        return a.blocks(Request(url, openerUrl, ResType.SUBDOC))
    }

    /**
     * True if the page [fromUrl] sending the whole tab to [url] on its own (no tap) is an ad redirect: [url] is on the ad lists.
     * Main-frame loads are never checked as requests, so this covers the one way an ad can still take over the tab.
     */
    fun blocksNavigation(url: String, fromUrl: String): Boolean {
        if (!config.ads || fromUrl.isEmpty()) return false
        val a = ads ?: return false
        val req = Request(url, fromUrl, ResType.SUBDOC)
        if (req.host.isEmpty() || isSafe(req) || !effectiveFor(req.pageHost).ads) return false
        return a.blocks(req)
    }

    /**
     * Should a script on the page (on [frameHost], the tab being on [pageHost]) be allowed to open a window to [url]?
     * [explicit] is true when the person's last tap was on a real button or link, not on the page's video, background or an overlay.
     * Ad scripts open their windows from a tap on the player, so a cross-site window needs either an explicit control or a sign-in/share site.
     */
    fun allowScriptPopup(pageHost: String, frameHost: String, url: String, explicit: Boolean): Boolean {
        if (!config.ads || !effectiveFor(pageHost).ads) return true
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return true // blank windows (filled in later), mailto:, blob: …
        val target = hostOf(url.lowercase())
        if (target.isEmpty()) return true
        val site = registrable(target)
        if (site == registrable(pageHost.lowercase()) || site == registrable(frameHost.lowercase())) return true
        if (Safe.safeHosts.any { target == it || target.endsWith(".$it") } || Safe.popupHosts.any { target == it || target.endsWith(".$it") }) return true
        val a = ads
        if (a != null && (a.blocksPopup(Request(url, "https://$pageHost/", ResType.POPUP)) || a.blocks(Request(url, "https://$pageHost/", ResType.SUBDOC)))) return false
        return explicit
    }

    /**
     * CSS that hides ad elements on a page in a frame served from [frameHost], the tab being on [pageHost].
     * Null means the lists are not loaded yet (try again shortly); an empty string means nothing to hide.
     */
    fun cosmeticSite(pageHost: String, frameHost: String): String? {
        if (!config.ads) return ""
        if (Sensitive.host(pageHost) || Sensitive.host(frameHost)) return "" // never alter what a sign-in or payment page shows
        val a = ads ?: return if (System.currentTimeMillis() - failedAt < 60_000) "" else null
        if (!effectiveFor(pageHost).ads) return ""
        return adSlotCss + "\n" + a.cosmetic.forHost(frameHost.lowercase().removePrefix("www."))
    }

    /**
     * Script rules for a page in a frame served from [frameHost], as JSON (see Scriptlets.kt). Empty when ad blocking is off for the site.
     * The built-in YouTube rules are included even before the lists have loaded.
     */
    fun scriptletsFor(pageHost: String, frameHost: String): String {
        if (!config.ads || !effectiveFor(pageHost).ads || Sensitive.host(pageHost)) return "[]"
        return (ads?.scriptlets ?: noScriptlets).forHost(frameHost.lowercase())
    }

    private val noScriptlets = ScriptletSet()

    /** CSS for the classes and ids a page has just added (names separated by newlines). */
    fun cosmeticTokens(pageHost: String, frameHost: String, classes: String, ids: String): String {
        val a = ads ?: return ""
        if (!config.ads || !effectiveFor(pageHost).ads || Sensitive.host(pageHost) || Sensitive.host(frameHost)) return ""
        return a.cosmetic.forTokens(
            frameHost.lowercase().removePrefix("www."),
            classes.split('\n').filter { it.isNotEmpty() }, ids.split('\n').filter { it.isNotEmpty() },
        )
    }

    // ---- the decision ---------------------------------------------------------------------------------
    /** Which list blocks [url] on the page [pageUrl], or null to let it load. Never called for the page itself. */
    fun decide(url: String, pageUrl: String, type: Int): ListKind? {
        val cfg = config
        if (!cfg.ads && !cfg.trackers) return null // blocking is off everywhere: nothing to check, nothing to wait for
        // Right after launch the lists may still be parsing. This runs on WebView's own network thread (not the UI),
        // so waiting briefly keeps the very first page of a session from slipping through unfiltered.
        if (ads == null && System.currentTimeMillis() - failedAt >= 60_000) {
            ensureLoaded()
            runCatching { loadLatch.await(4, TimeUnit.SECONDS) }
        }
        val a = ads ?: return null
        val t = trackers
        val req = Request(url, pageUrl, type)
        if (req.host.isEmpty() || isSafe(req)) return null
        val eff = effectiveFor(req.pageHost)
        if (eff.ads && a.blocks(req)) return ListKind.ADS
        if (eff.ads && req.thirdParty && looksLikeAdNetworkPath(url, type)) return ListKind.ADS
        if (t != null && eff.trackers && t.blocks(req)) return ListKind.TRACKERS
        return null
    }

    /** Sign-in, captcha and payment services are never blocked, so filtering can't lock someone out of a site. */
    private fun isSafe(req: Request): Boolean {
        val h = req.host
        if (Safe.safeHosts.any { h == it || h.endsWith(".$it") }) return true
        return req.lower.contains("/recaptcha/") || req.lower.contains("/turnstile/")
    }

    private class RemoteList(val name: String, val url: String, val core: Boolean, val minRules: Int)

    companion object {
        /**
         * Runs the script rules (Scriptlets.kt) on a page before the page's own scripts. Each rule is one of a few fixed actions:
         * pin a variable to a value, or remove named fields from data the page reads (from JSON.parse, fetch or XHR). On YouTube this takes
         * the ad slots out of the video data so the player never plans an ad, and takes ads out of feeds. It does nothing on a page
         * that has no rules, and it never touches the page's request: only data the page has already received.
         */
        val scriptletScript = """(function(){
if(window.__ziriSl)return;var B=window.ZiriCos;if(!B||!B.scriptlets)return;var host=location.hostname;if(!host)return;
var rules;try{rules=JSON.parse(B.scriptlets(host))}catch(e){return}
if(!rules||!rules.length)return;
var C=window.__ziriSl={pruned:0,stripped:0,rules:rules.length};
var oParse=JSON.parse;
function toMatch(s){if(!s)return function(){return true};if(s.length>2&&s[0]==='/'&&s[s.length-1]==='/'){try{var r=new RegExp(s.slice(1,-1));return function(u){return r.test(u)}}catch(e){}}return function(u){return u.indexOf(s)>=0}}
function val(v){switch(v){case 'undefined':return undefined;case 'false':return false;case 'true':return true;case 'null':return null;case '':return '';case 'noopFunc':return function(){};case 'trueFunc':return function(){return true};case 'falseFunc':return function(){return false};}
var n=Number(v);return isNaN(n)?v:n}
function trap(o,p,i,v){var k=p[i];if(i===p.length-1){try{Object.defineProperty(o,k,{get:function(){return v},set:function(){},configurable:true,enumerable:true})}catch(e){}return}
var d=Object.getOwnPropertyDescriptor(o,k),sub=function(n){trap(n,p,i+1,v)};
if(d&&d.set&&d.set.__zl){d.set.__zl.push(sub);var c0=d.get();if(c0&&typeof c0==='object')sub(c0);return}
var cur=o[k],subs=[sub];if(cur&&typeof cur==='object')sub(cur);
var st=function(n){cur=n;if(n&&typeof n==='object')for(var j=0;j<subs.length;j++)subs[j](n)};st.__zl=subs;
try{Object.defineProperty(o,k,{get:function(){return cur},set:st,configurable:true,enumerable:true})}catch(e){}}
function prune(o,p,i){if(o==null||typeof o!=='object')return false;var k=p[i],last=i===p.length-1,ch=false;
if(k==='[-]'||k==='[]'||k==='*'){var ks=Array.isArray(o)?o.map(function(_,j){return j}):Object.keys(o);for(var j=0;j<ks.length;j++){if(last){delete o[ks[j]];ch=true}else if(prune(o[ks[j]],p,i+1))ch=true}return ch}
if(last){if(Object.prototype.hasOwnProperty.call(o,k)){delete o[k];return true}return false}
return prune(o[k],p,i+1)}
function pruner(spec){var ps=spec.split(/\s+/).filter(function(x){return x&&x!=='important'}).map(function(x){return x.split('.')});
return function(o){var ch=false;for(var i=0;i<ps.length;i++)if(prune(o,ps[i],0))ch=true;if(ch)C.pruned++;return ch}}
var AD={adSlotRenderer:1,promotedSparklesWebRenderer:1,promotedSparklesTextSearchRenderer:1,promotedVideoRenderer:1,compactPromotedVideoRenderer:1,searchPyvRenderer:1,inFeedAdLayoutRenderer:1,displayAdRenderer:1,videoMastheadAdV3Renderer:1};
function hasAd(o,d){if(o==null||typeof o!=='object'||Array.isArray(o))return false;for(var k in o){if(AD[k])return true;if(d<3&&hasAd(o[k],d+1))return true}return false}
function strip(o){var ch=false;if(Array.isArray(o)){for(var i=o.length-1;i>=0;i--){if(hasAd(o[i],0)){o.splice(i,1);ch=true}else if(strip(o[i]))ch=true}}else if(o&&typeof o==='object'){for(var k in o)if(strip(o[k]))ch=true}return ch}
var parseH=[],netH=[];
function hookParse(f){if(!parseH.length){JSON.parse=function(){var r=oParse.apply(this,arguments);try{if(r&&typeof r==='object')for(var i=0;i<parseH.length;i++)parseH[i](r)}catch(e){}return r};try{JSON.parse.toString=function(){return 'function parse() { [native code] }'}}catch(e){}}parseH.push(f)}
function netApply(url,o){var ch=false;for(var i=0;i<netH.length;i++)if(netH[i].m(url)&&netH[i].f(o))ch=true;return ch}
function netAny(u){for(var i=0;i<netH.length;i++)if(netH[i].m(u))return true;return false}
function hookNet(m,f){if(!netH.length){
var of=window.fetch;if(of)window.fetch=function(a){var u=typeof a==='string'?a:(a&&a.url)||String(a);var p=of.apply(this,arguments);if(!netAny(u))return p;
return p.then(function(r){try{return r.clone().text().then(function(t){var o;try{o=oParse(t)}catch(e){return r}if(!o||typeof o!=='object'||!netApply(u,o))return r;return new Response(JSON.stringify(o),{status:r.status,statusText:r.statusText,headers:r.headers})},function(){return r})}catch(e){return r}})};
var X=XMLHttpRequest.prototype,oo=X.open;X.open=function(m2,u){try{this.__zu=String(u)}catch(e){}return oo.apply(this,arguments)};
['responseText','response'].forEach(function(n){var d=Object.getOwnPropertyDescriptor(X,n);if(!d||!d.get)return;Object.defineProperty(X,n,{configurable:true,enumerable:d.enumerable,get:function(){var v=d.get.call(this);if(this.readyState!==4||typeof v!=='string'||!this.__zu||!netAny(this.__zu))return v;
var key='__zc'+n;if(this[key]&&this[key][0]===v)return this[key][1];var out=v;try{var o=oParse(v);if(o&&typeof o==='object'&&netApply(this.__zu,o))out=JSON.stringify(o)}catch(e){}this[key]=[v,out];return out}})})}
netH.push({m:m,f:f})}
function optUrl(a){for(var i=0;i<a.length-1;i++)if(a[i]==='propsToMatch'){var s=a[i+1]||'';if(s.indexOf('url:')===0)return s.slice(4)}return ''}
for(var r=0;r<rules.length;r++){var a=rules[r];try{switch(a[0]){
case 'set':trap(window,(a[1]||'').split('.'),0,val(a[2]));break;
case 'json-prune':hookParse(pruner(a[1]||''));break;
case 'json-prune-fetch':hookNet(toMatch(optUrl(a)),pruner(a[1]||''));break;
case 'ziri-strip-ads':(function(){var f=function(o){var ch=strip(o);if(ch)C.stripped++;return ch};hookNet(toMatch(a[1]),f);hookParse(function(o){if(o.contents||o.onResponseReceivedCommands||o.continuationContents)f(o)});
var d=window.ytInitialData;var cur=d;if(cur&&typeof cur==='object')f(cur);try{Object.defineProperty(window,'ytInitialData',{get:function(){return cur},set:function(n){cur=n;try{if(n&&typeof n==='object')f(n)}catch(e){}},configurable:true,enumerable:true})}catch(e){}})();break}}catch(e){}}
})();"""

        /**
         * Wraps window.open in every page and frame. A window to another site is only let through after a tap on a real control or to a
         * sign-in/share site. A tapped link only counts when the window is that link's own address (ad scripts hook real links and open
         * their ad from the same tap); otherwise a harmless stand-in is returned (so the page's own code carries on) and the app shows "Pop-up blocked".
         * The tap that triggered it is not swallowed, so a video still starts when its player was tapped.
         */
        val popupGuardScript = """(function(){
if(window.__ziriPop)return;var B=window.ZiriCos;if(!B||!B.popup)return;window.__ziriPop=1;
var last=null,lastT=0;
function mark(e){if(e.isTrusted){last=e.target;lastT=Date.now()}}
['pointerdown','touchstart','mousedown','click','keydown'].forEach(function(n){window.addEventListener(n,mark,true)});
function explicit(u){var el=last;if(!el||Date.now()-lastT>3000||!el.closest)return false;
var c=el.closest('a[href],button,input,select,textarea,summary,label,[role=button],[role=link],[role=menuitem],[role=tab]');if(!c)return false;
if(c.tagName==='A'){var h=(c.getAttribute('href')||'').trim();if(h&&h.charAt(0)!=='#'&&!/^javascript:/i.test(h)&&c.href!==u)return false}
try{var r=c.getBoundingClientRect();if(r.width*r.height>0.5*innerWidth*innerHeight)return false;
if(!((c.innerText||c.value||'').trim()||c.getAttribute('aria-label')||c.getAttribute('title')||c.querySelector('img,svg,picture')))return false}catch(x){}
return true}
function ask(u){var ok=true;try{ok=B.popup(location.hostname,u,explicit(u))}catch(x){}return ok}
function stub(){var n=function(){};return{closed:true,close:n,focus:n,blur:n,postMessage:n,location:{href:'',assign:n,replace:n},document:{write:n,writeln:n,open:n,close:n}}}
var orig=window.open;
window.open=function(u,t,f){var a='';try{a=new URL(u==null||u===''?'about:blank':String(u),location.href).href}catch(x){}
if(!ask(a))return stub();return orig.apply(this,arguments)};
document.addEventListener('click',function(e){if(e.isTrusted)return;var a=e.target&&e.target.closest&&e.target.closest('a[href]');if(!a)return;
var t=(a.target||'').toLowerCase();if(!t||t==='_self'||t==='_top'||t==='_parent')return;
if(!ask(a.href)){e.preventDefault();e.stopImmediatePropagation()}},true);
})();"""

        /** Lists that feed the "ads" side. `ziri-ads.txt` is Ziri's own and `adguard-base-delta.txt` is AdGuard Base minus what the other lists already hold; both ship in the app only (refreshed with each release). */
        private val AD_LISTS = listOf("easylist.txt", "ubo-filters.txt", "ubo-badware.txt", "adguard-mobile.txt", "adguard-base-delta.txt", "ziri-ads.txt")
        private val REMOTE_LISTS = listOf(
            RemoteList("easylist.txt", "https://easylist.to/easylist/easylist.txt", core = true, minRules = 5000),
            RemoteList("easyprivacy.txt", "https://easylist.to/easylist/easyprivacy.txt", core = true, minRules = 5000),
            RemoteList("ubo-filters.txt", "https://ublockorigin.github.io/uAssets/filters/filters.txt", core = false, minRules = 1000),
            RemoteList("ubo-badware.txt", "https://ublockorigin.github.io/uAssets/filters/badware.txt", core = false, minRules = 1000),
            RemoteList("adguard-mobile.txt", "https://filters.adtidy.org/extension/ublock/filters/11.txt", core = false, minRules = 1000),
        )

        /**
         * A short, deliberately conservative list of ad containers, hidden so blocked ads don't leave blank gaps.
         * It only names things that are ad slots by their own markup (Google ad tags, ad-network iframes and
         * recommendation widgets), never generic words like "ad" or "banner" that real content might use.
         */
        val adSlotCss = listOf(
            "ins.adsbygoogle", ".adsbygoogle", "[id^='google_ads_iframe']", "[id^='google_ads_']", "[id^='div-gpt-ad']",
            "[data-ad-slot]", "[data-google-query-id]", "amp-ad", "amp-embed[type='taboola']", "[id^='taboola-']", "[id^='outbrain_widget']",
            ".OUTBRAIN", "iframe[src*='doubleclick.net']", "iframe[src*='googlesyndication.com']", "iframe[src*='adservice.google']",
            "iframe[id^='google_ads']", "[aria-label='Advertisement']", "[aria-label='advertisement']",
        ).joinToString(",") + "{display:none!important}"

        /**
         * Runs at the start of every page and frame. It asks the app for the CSS that hides ads on this host (and retries for a moment if
         * the lists are still loading), then watches for new classes and ids and asks for the generic rules that apply to them.
         * Only the app's own list is ever consulted; the page gets back nothing but a stylesheet.
         */
        val cosmeticScript = """(function(){
if(window.__ziriCos)return;var B=window.ZiriCos;if(!B)return;var host=location.hostname;if(!host)return;window.__ziriCos=1;
window.addEventListener('message',function(e){if(e.data!=='__ziri_blocked')return;var f=document.getElementsByTagName('iframe');for(var i=0;i<f.length;i++){if(f[i].contentWindow===e.source)f[i].style.setProperty('display','none','important')}});
var st=null,tries=0;
function root(){return document.head||document.documentElement}
function add(css){if(!css)return;var r=root();if(!r){setTimeout(function(){add(css)},20);return}
if(!st||!st.isConnected){st=document.createElement('style');st.setAttribute('data-ziri','1');r.appendChild(st)}
st.appendChild(document.createTextNode(css+'\n'))}
function site(){var c;try{c=B.site(host)}catch(e){return}if(c==='?'){if(tries++<8)setTimeout(site,700);return}add(c)}
site();
var sc={},si={},pc=[],pi=[],tm=0;
function take(e){if(e.nodeType!==1)return;var i=e.id;if(i&&typeof i==='string'&&!si[i]){si[i]=1;pi.push(i)}var c=e.classList;if(c)for(var k=0;k<c.length;k++){var n=c[k];if(!sc[n]){sc[n]=1;pc.push(n)}}}
function walk(n){take(n);if(n.querySelectorAll){var a=n.querySelectorAll('[class],[id]');for(var k=0;k<a.length;k++)take(a[k])}}
function flush(){tm=0;if(!pc.length&&!pi.length)return;var c=pc.splice(0,2000),i=pi.splice(0,2000);var r;try{r=B.generic(host,c.join('\n'),i.join('\n'))}catch(e){return}add(r);if(pc.length||pi.length)sched()}
function sched(){if(!tm)tm=setTimeout(flush,120)}
var ov=[],ot=0;
function trap(n){try{if(n.nodeType!==1||n===document.documentElement||n===document.body)return;var cs=getComputedStyle(n);
if(cs.position!=='fixed'&&cs.position!=='absolute')return;if((parseInt(cs.zIndex,10)||0)<2147483000)return;
var f=n.tagName==='IFRAME'?n:n.querySelector('iframe');if(!f)return;
var r=n.getBoundingClientRect();var big=r.width>=innerWidth*0.85&&r.height>=innerHeight*0.85;
var anon=!n.id&&!n.className&&!f.id&&!f.title&&!/^https?:/i.test(f.getAttribute('src')||'');
if(!big&&!anon)return;n.style.setProperty('display','none','important')}catch(e){}}
function sweep(){ot=0;var a=ov.splice(0);for(var k=0;k<a.length;k++){trap(a[k]);var c=a[k].children;if(c)for(var j=0;j<c.length&&j<6;j++)trap(c[j])}}
function queue(n){if(n.nodeType!==1)return;ov.push(n);if(!ot)ot=setTimeout(sweep,60)}
function init(){if(document.documentElement){walk(document.documentElement);sched()}}
try{new MutationObserver(function(ms){for(var k=0;k<ms.length;k++){var m=ms[k];if(m.type==='attributes')take(m.target);else for(var j=0;j<m.addedNodes.length;j++){walk(m.addedNodes[j]);queue(m.addedNodes[j])}}sched()}).observe(document,{childList:true,subtree:true,attributes:true,attributeFilter:['class','id']})}catch(e){}
if(document.readyState==='loading')document.addEventListener('DOMContentLoaded',init);else init();
})();"""
    }

    private object Safe {
        val safeHosts = setOf(
            "gstatic.com", "hcaptcha.com", "recaptcha.net", "challenges.cloudflare.com", "accounts.google.com", "appleid.apple.com",
            "paypal.com", "paypalobjects.com", "stripe.com", "stripe.network", "login.microsoftonline.com", "login.live.com",
            "okta.com", "auth0.com", "github.com", "githubassets.com",
        )
        /** Sign-in and share windows that pages open on purpose. */
        val popupHosts = setOf(
            "google.com", "facebook.com", "twitter.com", "x.com", "instagram.com", "apple.com", "microsoft.com", "live.com", "microsoftonline.com",
            "discord.com", "discordapp.com", "linkedin.com", "reddit.com", "pinterest.com", "whatsapp.com", "wa.me", "t.me", "telegram.me",
            "telegram.org", "tumblr.com", "amazon.com", "yahoo.com", "line.me", "vk.com", "ok.ru", "tiktok.com", "kakao.com", "naver.com",
            "patreon.com", "twitch.tv", "steampowered.com", "spotify.com", "dropbox.com", "slack.com", "zoom.us", "mastodon.social", "bsky.app",
        )
    }
}
