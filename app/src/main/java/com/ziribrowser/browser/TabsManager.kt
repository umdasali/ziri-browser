package com.ziribrowser.browser

import com.ziribrowser.R
import com.ziribrowser.ziriString
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.net.http.SslError
import android.os.Message
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebStorage
import com.ziribrowser.data.SettingsRepository
import kotlinx.coroutines.Dispatchers
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.Uri
import com.ziribrowser.data.HistoryDao
import com.ziribrowser.data.HistoryEntity
import com.ziribrowser.data.TabDao
import com.ziribrowser.data.TabEntity
import com.ziribrowser.download.DownloadRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.UUID

/** What the UI needs to know about a tab. The WebView itself is held separately. */
data class TabState(
    val id: String,
    val url: String = "",
    val title: String = "",
    val isPrivate: Boolean = false,
    /** Opened as a Tor tab: private as well, and all traffic goes through Tor. */
    val isTor: Boolean = false,
    val desktop: Boolean = false,
    val loading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    /** Private tab on a WebView that supports profiles, i.e. cookies really are separate. */
    val isolated: Boolean = false,
    val error: String? = null,
    /** A certificate problem waiting for the user's decision. The page is not loaded until they choose. */
    val sslProblem: SslProblem? = null,
    /** Host the user explicitly chose to open despite a certificate error (the lock shows a warning). */
    val certOverrideHost: String? = null,
    /** One-line note shown under the address bar, e.g. when Ziri had to fall back to http. */
    val notice: String? = null,
    /** A plain-http page waiting for the person's decision (HTTPS-only mode). Nothing is loaded until they choose. */
    val insecure: InsecurePrompt? = null,
    /** The tab whose link opened this one. Back from this tab's first page closes it and returns there. */
    val openerId: String? = null,
    /** Bumped to make the screen build a fresh WebView for this tab (after its renderer crashed and the old one was dropped). */
    val webViewEpoch: Int = 0,
)

/** The site that doesn't offer HTTPS and the address that would be opened. */
data class InsecurePrompt(val host: String, val url: String)

/** Why a certificate was refused, in plain words. */
data class SslProblem(val host: String, val reason: String, val details: List<String>)

/** What the "connection details" dialog shows about the current page's certificate. */
data class ConnectionInfo(val issuedTo: String, val issuedBy: String, val validFrom: String, val validTo: String)

/** Result of the latest find-in-page search: 1-based [active] match out of [total]. */
data class FindState(val active: Int = 0, val total: Int = 0)

/** Things a page can ask permission for. */
enum class SiteKind(val label: String, val osPermission: String) {
    CAMERA("camera", android.Manifest.permission.CAMERA),
    MICROPHONE("microphone", android.Manifest.permission.RECORD_AUDIO),
    LOCATION("location", android.Manifest.permission.ACCESS_FINE_LOCATION),
}

/** A page is asking for [kinds]; the UI answers through [resolve]. */
data class PermissionPrompt(
    val origin: String,
    val kinds: List<SiteKind>,
    /** False in private tabs, which never store site decisions. */
    val canRemember: Boolean,
    val resolve: (allow: Boolean, remember: Boolean) -> Unit,
)

enum class MediaKind { VIDEO, AUDIO, STREAM }

/** A video, audio file or stream the page loaded, which Ziri can offer to download. */
data class DetectedMedia(
    val url: String, val kind: MediaKind, val ext: String,
    /** The Referer and User-Agent the page's own player used to ask for this file. Many hosts answer 403 unless the same ones come back. */
    val referer: String = "", val userAgent: String = "",
    /** When it was found (SystemClock.elapsedRealtime), so videos from an earlier episode of a page that never reloads can be told apart. */
    val foundAt: Long = 0,
)

/** A long-pressed link or image. */
data class HitTarget(val linkUrl: String?, val imageUrl: String?)

private const val THUMB_WIDTH = 360

private const val DESKTOP_UA =
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"

@OptIn(FlowPreview::class)
private const val MAX_PAGE_FILE = 300L * 1024 * 1024

class TabsManager(
    private val appContext: Context,
    private val tabDao: TabDao,
    private val historyDao: HistoryDao,
    private val settings: SettingsRepository,
    private val scope: CoroutineScope,
    private val blocker: com.ziribrowser.adblock.BlockingManager,
    private val tor: com.ziribrowser.tor.TorManager,
    private val onDownload: (DownloadRequest) -> Unit,
    private val passwords: com.ziribrowser.passwords.PasswordBridge,
) {
    private val _tabs = MutableStateFlow<List<TabState>>(emptyList())
    val tabs: StateFlow<List<TabState>> = _tabs

    private val _activeId = MutableStateFlow<String?>(null)
    val activeId: StateFlow<String?> = _activeId

    private val _customView = MutableStateFlow<View?>(null)
    /** Fullscreen video (or other custom view) supplied by the page. */
    val customView: StateFlow<View?> = _customView
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private val _hitTarget = MutableStateFlow<HitTarget?>(null)
    val hitTarget: StateFlow<HitTarget?> = _hitTarget
    fun clearHitTarget() { _hitTarget.value = null }

    // ---- video & audio sniffing -----------------------------------------------------------------
    private val _media = MutableStateFlow<Map<String, List<DetectedMedia>>>(emptyMap())
    /** Media each tab's page has loaded so far, by tab id. Cleared when the tab loads a new page. */
    val detectedMedia: StateFlow<Map<String, List<DetectedMedia>>> = _media

    private val mediaTypes = mapOf(
        "mp4" to MediaKind.VIDEO, "m4v" to MediaKind.VIDEO, "webm" to MediaKind.VIDEO, "mov" to MediaKind.VIDEO,
        "mkv" to MediaKind.VIDEO, "3gp" to MediaKind.VIDEO, "m3u8" to MediaKind.STREAM,
        "mp3" to MediaKind.AUDIO, "m4a" to MediaKind.AUDIO, "aac" to MediaKind.AUDIO, "ogg" to MediaKind.AUDIO, "opus" to MediaKind.AUDIO,
    )

    /** Remembers a request if its address looks like video or audio. Safe to call from WebView's background thread. */
    /** Tor connection state, shown on Tor tabs while connecting. */
    val torState: StateFlow<com.ziribrowser.tor.TorState> get() = tor.state
    val torWanted: Boolean get() = tor.wanted
    /** Called when the last Tor tab has closed, so downloads started from it stop rather than go direct. */
    @Volatile var onTorStopped: (() -> Unit)? = null

    /** Keeps Tor up without a Tor tab: while a download that came from one is being confirmed or is running. */
    private val _torKeep = MutableStateFlow(false)
    fun setTorKeepAlive(on: Boolean) { _torKeep.value = on }
    fun retryTor() = tor.retry()

    // ---- privacy shield -----------------------------------------------------------------------------
    @Volatile private var privacy = com.ziribrowser.privacy.PrivacyConfig()
    /** A new random value each time Ziri starts, so fingerprints can't be matched from one session to the next. */
    private val sessionSeed = java.security.SecureRandom().let { r -> ByteArray(12).also(r::nextBytes).joinToString("") { "%02x".format(it) } }
    private val shieldScripts = HashMap<String, androidx.webkit.ScriptHandler>()

    /** Applies new privacy settings to every open tab. Call on the main thread. */
    fun setPrivacy(c: com.ziribrowser.privacy.PrivacyConfig) {
        privacy = c
        webViews.forEach { (id, wv) -> applyPrivacy(id, wv); applyDesktop(wv, tab(id)?.desktop == true, tab(id)?.isTor == true) }
    }

    private fun applyPrivacy(id: String, wv: WebView) {
        val isTor = tab(id)?.isTor == true
        val c = if (isTor) privacy.copy(fingerprintShield = true, blockThirdPartyCookies = true, safeBrowsing = false, exemptHosts = emptySet()) else privacy
        android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, !c.blockThirdPartyCookies)
        wv.settings.safeBrowsingEnabled = c.safeBrowsing
        runCatching { shieldScripts.remove(id)?.remove() }
        var installed = false
        if (c.fingerprintShield && androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Private tabs get their own seed, so they can't be linked to the normal session either.
            val seed = if (tab(id)?.isPrivate == true) sessionSeed + id else sessionSeed
            installed = runCatching {
                shieldScripts[id] = androidx.webkit.WebViewCompat.addDocumentStartJavaScript(wv, com.ziribrowser.privacy.FingerprintShield.script(seed, c.exemptHosts, torMode = isTor), setOf("*"))
            }.isSuccess
        }
        // The script is what switches WebRTC off in Tor tabs (its UDP traffic would bypass Tor and reveal the real address).
        // Without it a Tor tab must not load anything. The same goes for a Tor tab that couldn't get its own cookie profile:
        // on the shared jar a Tor visit could be tied to the normal browsing identity.
        if (isTor) {
            if (installed && tab(id)?.isolated == true) torUnsafe.remove(wv) else {
                torUnsafe.add(wv)
                update(id) { it.copy(error = com.ziribrowser.ziriString(com.ziribrowser.R.string.tor_shield_unavailable)) }
            }
        }
    }

    /** Tor tabs whose WebRTC protection could not be installed; nothing is loaded in them. */
    private val torUnsafe: MutableSet<WebView> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())

    private fun privacyHeaders(): Map<String, String> =
        if (privacy.sendGpc) mapOf("Sec-GPC" to "1", "DNT" to "1") else emptyMap()

    private fun isPlayAppPage(uri: android.net.Uri): Boolean =
        uri.scheme == "https" && uri.host.equals("play.google.com", true) && uri.path.orEmpty().startsWith("/store/apps/details") && !uri.getQueryParameter("id").isNullOrBlank()

    /** Opens a Play Store app page in the Play Store app; false (page loads normally) if it isn't installed. */
    private fun openPlayApp(uri: android.net.Uri): Boolean = runCatching {
        val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=" + android.net.Uri.encode(uri.getQueryParameter("id"))))
            .setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(i); true
    }.getOrDefault(false)

    /** Starts the app behind an intent: or market: link. Anything that could aim at one specific component of another app is cleared first. */
    private fun openExternal(view: WebView, u: String) {
        runCatching {
            if (u.startsWith("market:", true)) {
                appContext.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(u)).setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            }
            if (!u.startsWith("intent:", true)) return
            val i = Intent.parseUri(u, Intent.URI_INTENT_SCHEME)
            val fallback = i.getStringExtra("browser_fallback_url")
            i.component = null; i.selector = null
            i.addCategory(Intent.CATEGORY_BROWSABLE)
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (i.data?.scheme.let { it == "file" || it == "content" }) return
            try { appContext.startActivity(i) }
            catch (_: android.content.ActivityNotFoundException) {
                if (fallback != null && UrlUtils.isHttp(fallback)) view.post { load(view, fallback) }
                else if (i.`package` != null) runCatching {
                    appContext.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=" + i.`package`)).setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        }
    }

    private fun load(wv: WebView, url: String) { if (wv !in torUnsafe) wv.loadUrl(url, privacyHeaders()) }

    /**
     * Starts a load from inside a WebView callback (shouldOverrideUrlLoading, onReceivedError). Loading right there re-enters
     * Chromium's navigation code while it is still working on the request that called us, which crashed the app (SIGTRAP inside
     * WebView) on link taps. The load is queued instead and starts once the callback has returned.
     */
    private fun loadSoon(wv: WebView, url: String) { wv.post { load(wv, url) } }

    // ---- immersive browsing: bars hide when scrolling down and return when scrolling up ----------------
    private val scrollTracker = ChromeScrollTracker()
    private val _chromeHidden = MutableStateFlow(false)
    val chromeHidden: StateFlow<Boolean> = _chromeHidden

    fun showChrome() { setChromeHidden(false) }

    private fun setChromeHidden(hidden: Boolean) {
        if (_chromeHidden.value == hidden) return
        _chromeHidden.value = hidden
        scrollTracker.reset(hidden)
    }

    private fun onPageScrolled(id: String, y: Int, dy: Int) {
        if (id != _activeId.value) return
        scrollTracker.onScroll(y, dy)?.let { _chromeHidden.value = it }
    }

    // ---- ad / tracker blocking bookkeeping ---------------------------------------------------------
    private val blockCounter = BlockCounter(scope)
    /** Requests blocked on each tab's current page. Published at most every 400 ms to avoid redrawing for every blocked request. */
    val blocked: StateFlow<Map<String, Int>> get() = blockCounter.counts

    private fun countBlocked(id: String) = blockCounter.count(id)
    private fun resetBlocked(id: String) = blockCounter.reset(id)

    private fun blockedResponse() = android.webkit.WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
        .apply { setStatusCodeAndReasonPhrase(403, "Blocked") }

    private fun blockedFrameResponse() = android.webkit.WebResourceResponse(
        "text/html", "utf-8",
        java.io.ByteArrayInputStream("<!doctype html><body><script>try{parent.postMessage('__ziri_blocked','*')}catch(e){}</script>".toByteArray()),
    )

    private fun guessType(r: WebResourceRequest): Int = RequestType.guess(r.url.path.orEmpty(), r.requestHeaders["Accept"].orEmpty())

    /** The address each tab was last on (without reloading), to notice a change of page that never fires a page load. */
    private val lastNavUrl = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun sniff(id: String, url: String, requestHeaders: Map<String, String> = emptyMap()) {
        if (!UrlUtils.isHttp(url)) return
        val host = UrlUtils.rawHost(url).lowercase()
        // YouTube serves video in separate, protected chunks that can't be saved as one file.
        if (host.endsWith("googlevideo.com")) return
        val ext = url.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
        val kind = mediaTypes[ext] ?: return
        addMedia(id, DetectedMedia(url, kind, ext, requestHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty(), requestHeaders.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value.orEmpty()))
    }

    private fun addMedia(id: String, m: DetectedMedia) {
        _media.update { map ->
            val list = map[id].orEmpty()
            if (list.any { it.url == m.url } || list.size >= 25) map else map + (id to list + m.copy(foundAt = android.os.SystemClock.elapsedRealtime()))
        }
    }

    /** Also asks the page itself which media it is showing (catches files that were cached or loaded early). */
    fun scanPageMedia(id: String, done: () -> Unit) {
        val wv = webViews[id] ?: return done()
        val js = "(function(){var o=[];function a(u){if(u&&/^https?:/i.test(u))o.push(u)}" +
            "document.querySelectorAll('video,audio').forEach(function(v){a(v.currentSrc||v.src);" +
            "v.querySelectorAll('source').forEach(function(s){a(s.src)})});return JSON.stringify(o)})()"
        wv.evaluateJavascript(js) { raw ->
            runCatching {
                val text = org.json.JSONTokener(raw).nextValue() as? String ?: return@runCatching
                val arr = org.json.JSONArray(text)
                for (i in 0 until arr.length()) {
                    val u = arr.getString(i)
                    val ext = u.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase()
                    addMedia(id, DetectedMedia(u, mediaTypes[ext] ?: MediaKind.VIDEO, ext))
                }
            }
            done()
        }
    }

    // ---- find in page ----------------------------------------------------------------------
    private val _find = MutableStateFlow(FindState())
    val find: StateFlow<FindState> = _find

    fun findInPage(id: String, query: String) {
        val wv = webViews[id] ?: return
        if (query.isEmpty()) { wv.clearMatches(); _find.value = FindState() } else wv.findAllAsync(query)
    }
    fun findNext(id: String, forward: Boolean) { webViews[id]?.findNext(forward) }
    fun stopFind(id: String) { webViews[id]?.clearMatches(); _find.value = FindState() }

    // ---- tab thumbnails (kept in memory only, never for private tabs) -------------------------
    private val _thumbs = MutableStateFlow<Map<String, Bitmap>>(emptyMap())
    val thumbnails: StateFlow<Map<String, Bitmap>> = _thumbs

    fun captureThumbnail(id: String) {
        val wv = webViews[id] ?: return
        val t = tab(id) ?: return
        if (t.isPrivate || t.url.isEmpty() || wv.width <= 0 || wv.height <= 0) return
        runCatching {
            val scale = THUMB_WIDTH.toFloat() / wv.width
            val bmp = Bitmap.createBitmap(THUMB_WIDTH, (wv.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.RGB_565)
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(scale, scale)
            wv.draw(canvas)
            _thumbs.update { it + (id to bmp) }
        }
    }

    // ---- browsing data -----------------------------------------------------------------------
    /** Deletes cookies and site storage (local storage, IndexedDB). Call on the main thread. */
    fun clearCookiesAndSiteData() {
        CookieManager.getInstance().apply { removeAllCookies(null); flush() }
        WebStorage.getInstance().deleteAllData()
    }

    /** Opens Android's print dialog for the page, which also offers "Save as PDF". [context] must be an Activity. */
    fun printPage(id: String, context: Context, name: String) {
        val wv = webViews[id] ?: return
        val pm = context.getSystemService(Context.PRINT_SERVICE) as? android.print.PrintManager ?: return
        val job = name.ifBlank { "Ziri page" }
        runCatching { pm.print(job, wv.createPrintDocumentAdapter(job), android.print.PrintAttributes.Builder().build()) }
    }

    /** Writes the tab's page, with its images and styles, to one MHTML file at [path]. [done] runs on the main thread. Call on the main thread. */
    fun writeArchive(id: String, path: String, done: (Boolean) -> Unit) {
        val wv = webViews[id] ?: return done(false)
        runCatching { wv.saveWebArchive(path, false) { saved -> done(saved != null) } }.onFailure { done(false) }
    }

    /** Empties the WebView HTTP cache. Call on the main thread. */
    fun clearCache() {
        // A normal tab's WebView: a private or Tor one belongs to another profile, so clearing through it would miss the normal cache.
        val existing = webViews.entries.firstOrNull { tab(it.key)?.isPrivate == false }?.value
        val wv = existing ?: WebView(MutableContextWrapper(webContext(appContext)))
        wv.clearCache(true)
        if (existing == null) wv.destroy()
    }

    // ---- site permissions ----------------------------------------------------------------------
    private val _permissionPrompt = MutableStateFlow<PermissionPrompt?>(null)
    val permissionPrompt: StateFlow<PermissionPrompt?> = _permissionPrompt

    /** Set by MainActivity: asks Android for runtime permissions and reports whether all were granted. */
    var osPermissionRequester: ((Array<String>, (Boolean) -> Unit) -> Unit)? = null

    /** Whether the phone already lets Ziri use what [kind] needs. Approximate location is enough for location: pages work fine with it. */
    private fun osGranted(kind: SiteKind): Boolean {
        fun has(p: String) = androidx.core.content.ContextCompat.checkSelfPermission(appContext, p) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return when (kind) {
            SiteKind.LOCATION -> has(android.Manifest.permission.ACCESS_FINE_LOCATION) || has(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            else -> has(kind.osPermission)
        }
    }

    private fun ensureOsPermissions(kinds: List<SiteKind>, done: (Boolean) -> Unit) {
        val missing = kinds.filter { !osGranted(it) }
        if (missing.isEmpty()) { done(true); return }
        // Android 12+ wants precise and approximate asked together, and lets the person pick Approximate: that leaves "precise"
        // denied but the request fine, so the answer is read back from the phone, not from the dialog's all-or-nothing result.
        val ask = missing.flatMap { if (it == SiteKind.LOCATION) listOf(android.Manifest.permission.ACCESS_FINE_LOCATION, android.Manifest.permission.ACCESS_COARSE_LOCATION) else listOf(it.osPermission) }
            .distinct().toTypedArray()
        val requester = osPermissionRequester
        if (requester == null) done(false) else requester(ask) { done(kinds.all { osGranted(it) }) }
    }

    /** Applies the saved decision for [origin], or asks the user. [grant] is always called exactly once, on the main thread. */
    private fun handleSiteRequest(tabId: String, origin: String, kinds: List<SiteKind>, grant: (Boolean) -> Unit) {
        if (tab(tabId)?.isTor == true) { grant(false); return } // Tor tabs never reveal location, camera or microphone
        scope.launch(Dispatchers.Main) {
            val isPrivate = tab(tabId)?.isPrivate == true
            val saved = if (isPrivate) kinds.map { null } else kinds.map { settings.sitePermission(origin, it.label) }
            when {
                saved.any { it == false } -> grant(false)
                saved.all { it == true } -> ensureOsPermissions(kinds, grant)
                else -> {
                    _permissionPrompt.value?.resolve?.invoke(false, false) // an unanswered older prompt is denied
                    _permissionPrompt.value = PermissionPrompt(origin, kinds, canRemember = !isPrivate) { allow, remember ->
                        _permissionPrompt.value = null
                        if (remember && !isPrivate) scope.launch { kinds.forEach { settings.setSitePermission(origin, it.label, allow) } }
                        if (allow) ensureOsPermissions(kinds, grant) else grant(false)
                    }
                }
            }
        }
    }

    /** Set by MainActivity: launches the system file picker and reports the result back. */
    var fileChooser: ((ValueCallback<Array<Uri>>, android.content.Intent) -> Boolean)? = null

    private val webViews = HashMap<String, WebView>()

    /** Play/pause, seek, speed and resume for the active tab's video. */
    val video = VideoController(scope, settings) { _activeId.value?.let { id -> webViews[id]?.let { wv -> tab(id)?.let { wv to it } } } }
    private val lastLogged = HashMap<String, String>()
    private val defaultUa: String by lazy { WebSettings.getDefaultUserAgent(appContext) }

    private var darkWeb = false
    /** Darken web pages (algorithmic darkening + the page's own dark styles). Set by the UI only while the app is in dark mode. */
    fun setDarkWeb(on: Boolean) {
        darkWeb = on
        webViews.values.forEach { applyDarkWeb(it) }
    }
    private fun applyDarkWeb(wv: WebView) {
        // The context theme is what decides whether a page is told "prefers-color-scheme: dark", so it follows the switch.
        ((wv.context as? MutableContextWrapper)?.baseContext as? android.view.ContextThemeWrapper)?.setTheme(webTheme())
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.ALGORITHMIC_DARKENING)) {
            androidx.webkit.WebSettingsCompat.setAlgorithmicDarkeningAllowed(wv.settings, darkWeb)
        }
    }
    // WebView reads the page colour scheme (prefers-color-scheme, algorithmic darkening) from its context theme, and the activity
    // theme follows the phone rather than the app's own choice. So each WebView gets a dark or light overlay theme to match setDarkWeb.
    private fun webTheme() = if (darkWeb) com.ziribrowser.R.style.Theme_Ziri_Web else com.ziribrowser.R.style.Theme_Ziri_WebLight
    private fun webContext(base: Context): Context = android.view.ContextThemeWrapper(base, webTheme())

    private var textZoom = 100
    /** Page text zoom (percent) from Settings; applied to open tabs now and to tabs created later. */
    fun setTextZoom(percent: Int) {
        textZoom = percent
        webViews.values.forEach { it.settings.textZoom = percent }
    }

    init {
        scope.launch { runCatching { historyDao.prune(System.currentTimeMillis() - 180L * 24 * 3600 * 1000) } } // keep six months
        // Tor runs only while at least one Tor tab is open.
        scope.launch {
            kotlinx.coroutines.flow.combine(_tabs.map { list -> list.any { it.isTor } }, _torKeep) { tab, keep -> tab || keep }.distinctUntilChanged().collect { want ->
                withContext(Dispatchers.Main) { tor.setWanted(want) }
                if (!want) onTorStopped?.invoke()
            }
        }
        // A private session never survives the process: wipe leftovers if the app was killed with private tabs open.
        PrivateProfile.clear()
        // Persist open (non-private) tabs a moment after they change.
        scope.launch {
            _tabs.debounce(600).collect { _ ->
                // Until the saved tabs are loaded, an empty or partial list must not overwrite them.
                restoredGate.await()
                val list = _tabs.value
                val rows = list.filter { !it.isPrivate }.mapIndexed { i, t ->
                    TabEntity(t.id, t.url, t.title, i, t.desktop)
                }
                runCatching { tabDao.replaceAll(rows) } // a full disk must not take the app down
            }
        }
        // Remember which normal tab was in front, so a restart opens the same one.
        scope.launch {
            _activeId.debounce(600).collect { id ->
                restoredGate.await()
                val t = _tabs.value.firstOrNull { it.id == id }
                if (t != null && !t.isPrivate) runCatching { settings.setLastActiveTab(t.id) }
            }
        }
    }

    private val restoredGate = kotlinx.coroutines.CompletableDeferred<Unit>()

    suspend fun restore() {
        try {
            val saved = tabDao.all()
            if (saved.isEmpty()) return
            val old = saved.map { TabState(it.id, it.url, it.title, desktop = it.desktop) }
            // A link may have opened a tab during start-up already: keep it, in front of the saved ones, instead of dropping either.
            val hadOpened = _tabs.value.isNotEmpty()
            _tabs.update { opened -> old + opened }
            if (!hadOpened) _activeId.value = settings.lastActiveTab()?.takeIf { id -> old.any { it.id == id } } ?: old.first().id
        } finally {
            restoredGate.complete(Unit)
        }
    }

    // ---- tab list operations -------------------------------------------------------------

    /** The page every new normal tab starts on (Settings → Search & browsing → Home page); empty for a blank tab. */
    @Volatile var homePage: String = ""

    /**
     * A tab the person asked for ("New tab"): it starts on their home page when they set one. Private and Tor tabs always start blank,
     * so the first thing in them is the address bar. Tabs a page opens itself (links, pop-ups) use [openTab] and are never redirected.
     */
    val hasHomePage: Boolean get() = UrlUtils.isHttp(homePage)

    fun openNewTab(isPrivate: Boolean = false, isTor: Boolean = false): String =
        openTab(homePage.takeIf { !isPrivate && !isTor && UrlUtils.isHttp(it) }, isPrivate = isPrivate, isTor = isTor)

    fun openTab(url: String?, isPrivate: Boolean = false, activate: Boolean = true, isTor: Boolean = false, openerId: String? = null): String {
        val id = UUID.randomUUID().toString()
        _tabs.update { it + TabState(id, url.orEmpty(), isPrivate = isPrivate || isTor, isTor = isTor, openerId = openerId) }
        if (activate) _activeId.value = id
        return id
    }

    fun setActive(id: String) { if (_tabs.value.any { it.id == id }) { _activeId.value = id; setChromeHidden(false) } }

    fun closeTab(id: String) {
        val list = _tabs.value
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return
        val closed = list[idx]
        val rest = list.filterNot { it.id == id }
        _tabs.value = rest
        if (_activeId.value == id) {
            // A tab opened from a link returns to the tab it came from; any other tab hands over to its neighbour.
            // Closing a normal tab must never land on a private one (that would show private pages without being asked).
            val pool = if (closed.isPrivate) rest else rest.filter { !it.isPrivate }
            _activeId.value = pool.firstOrNull { it.id == closed.openerId }?.id
                ?: pool.firstOrNull { rest.indexOf(it) >= idx }?.id ?: pool.lastOrNull()?.id
        }
        destroy(id, wipe = closed.isPrivate)
        // Last private tab gone: drop the whole private session.
        if (closed.isTor && rest.none { it.isTor }) PrivateProfile.clear(tor = true)
        if (closed.isPrivate && !closed.isTor && rest.none { it.isPrivate && !it.isTor }) PrivateProfile.clear(tor = false)
    }

    /** Closes every normal tab, or every private tab, leaving the other kind alone. */
    fun closeAll(isPrivate: Boolean) {
        _tabs.value.filter { it.isPrivate == isPrivate }.map { it.id }.forEach { closeTab(it) }
    }

    /** Closes every tab of the same kind (normal, private or Tor) as [keepId] except that one. */
    fun closeOthers(keepId: String) {
        val keep = _tabs.value.firstOrNull { it.id == keepId } ?: return
        _tabs.value.filter { it.id != keepId && it.isPrivate == keep.isPrivate && it.isTor == keep.isTor }.map { it.id }.forEach { closeTab(it) }
        // Only take over as the current tab if the current one was among those closed (or is this kind); looking at the Private list
        // while a normal tab is current must not quietly make a private tab current.
        val now = tab(_activeId.value ?: "")
        if (now == null || (now.isPrivate == keep.isPrivate && now.isTor == keep.isTor)) setActive(keepId)
    }

    fun closeAll() {
        _tabs.value.forEach { destroy(it.id, wipe = it.isPrivate) }
        _tabs.value = emptyList()
        _activeId.value = null
        PrivateProfile.clear()
    }

    private fun destroy(id: String, wipe: Boolean = false) {
        sslRefused.remove(id)
        lastPopup.remove(id)
        popupWatch.remove(id); popupHidden.remove(id); cosmeticReady.remove(id); lastTap.remove(id); pageStartedAt.remove(id); prevPage.remove(id)
        passwords.forget(id)
        runCatching { shieldScripts.remove(id)?.remove() }
        webViews.remove(id)?.apply {
            passwords.detach(id, this)
            (parent as? android.view.ViewGroup)?.removeView(this)
            stopLoading()
            if (wipe) { clearHistory(); clearCache(true); clearFormData() } // private tab: leave nothing behind
            destroy()
        }
        if (customViewOwner == id) hideCustomView() // a tab closed while its video was fullscreen must not leave a black overlay
        lastLogged.remove(id)
        blockCounter.remove(id)
        shieldScripts.remove(id)
        cancelSsl(id)
        upgrades.remove(id)
        _media.update { it - id }; lastNavUrl.remove(id)
        _thumbs.update { it - id }
    }

    /** The internal blank page is not an address the person visited: keep the tab "empty" instead of showing about:blank. */
    private fun shown(url: String) = if (url == "about:blank") "" else url

    private fun update(id: String, f: (TabState) -> TabState) =
        _tabs.update { list -> list.map { if (it.id == id) f(it) else it } }

    fun tab(id: String?): TabState? = _tabs.value.firstOrNull { it.id == id }

    // ---- navigation ------------------------------------------------------------------------

    // ---- HTTPS protection ----------------------------------------------------------------------
    /** Try https:// first for http:// addresses (Settings → HTTPS-first). */
    @Volatile var httpsFirst = true
    /** HTTPS-only mode: sites without HTTPS show a warning page first. */
    @Volatile var httpsOnly = true
    private val httpFallbackHosts = HashSet<String>()
    /** tab id -> (original http url, the https url we tried instead) while an upgrade is in flight. */
    private val upgrades = HashMap<String, Pair<String, String>>()
    private val sslHandlers = HashMap<String, SslErrorHandler>()

    /** Returns the address to actually load: the https version when HTTPS-first applies, else [url]. */
    private fun maybeUpgrade(id: String, url: String): String {
        if (!httpsFirst && !httpsOnly) return url
        val https = UrlUtils.upgradeToHttps(url) ?: return url
        val host = UrlUtils.rawHost(url)
        if (host in httpFallbackHosts) return url
        // The site bounced us from https back to http: stop upgrading it rather than loop forever.
        // In HTTPS-only mode the host is NOT allowed silently: the plain-http page then meets the warning like any other.
        if (upgrades[id]?.second == https) { if (!httpsOnly) httpFallbackHosts += host; upgrades.remove(id); return url }
        upgrades[id] = url to https
        return https
    }

    /** In HTTPS-only mode, stops a plain-http page and asks first. Returns true if the page was held back. */
    private fun gateInsecure(id: String, url: String): Boolean {
        if (!HttpsPolicy.holdsBack(url, httpsOnly, httpFallbackHosts)) return false
        webViews[id]?.let { wv -> wv.post { wv.stopLoading() } } // often called from inside a WebView callback: stop once it has returned
        update(id) { it.copy(url = url, loading = false, error = null, insecure = InsecurePrompt(UrlUtils.rawHost(url), url)) } // show the http address, so the lock says "not secure"
        return true
    }

    /** "Continue anyway": opens the http version of the held-back page and remembers the choice for this site. */
    fun proceedInsecure(id: String) {
        val p = tab(id)?.insecure ?: return
        httpFallbackHosts += p.host.lowercase()
        update(id) { it.copy(insecure = null, url = p.url, notice = ziriString(R.string.no_https_notice, p.host)) }
        webViews[id]?.let { load(it, p.url) }
    }

    /** "Back to safety": drops the held-back page. */
    fun leaveInsecure(id: String) {
        val bad = tab(id)?.url
        update(id) { it.copy(insecure = null, loading = false) }
        settleOnCurrentPage(id, bad)
    }

    /**
     * After a warning page is dismissed: the WebView never left the page it was on (the risky navigation was cancelled or hadn't
     * committed), so show that page again. Going "back" here would skip it and land one page too far.
     */
    private fun settleOnCurrentPage(id: String, badUrl: String?) {
        val wv = webViews[id]
        val cur = wv?.url
        when {
            wv != null && cur != null && UrlUtils.isHttp(cur) && cur != badUrl ->
                update(id) { it.copy(url = cur, title = wv.title.orEmpty(), canGoBack = wv.canGoBack(), canGoForward = wv.canGoForward()) }
            wv != null && wv.canGoBack() -> wv.goBack()
            else -> { update(id) { it.copy(url = "", title = "") }; wv?.loadUrl("about:blank") }
        }
    }

    private fun cancelSsl(id: String) { sslHandlers.remove(id)?.cancel() }

    /** "Back to safety": refuse the certificate and leave the page. */
    /** Tabs where the person just refused a certificate: the failed load that follows is their choice, not "this site has no HTTPS" or an error. */
    private val sslRefused: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    fun sslBack(id: String) {
        upgrades.remove(id)
        sslRefused.add(id)
        cancelSsl(id)
        val bad = tab(id)?.url
        update(id) { it.copy(sslProblem = null, loading = false) }
        settleOnCurrentPage(id, bad)
    }

    /** "Proceed anyway": only reachable after the user opens Advanced and confirms. */
    fun sslProceed(id: String) {
        val problem = tab(id)?.sslProblem ?: return
        upgrades.remove(id)
        sslHandlers.remove(id)?.proceed()
        update(id) { it.copy(sslProblem = null, certOverrideHost = problem.host) }
    }

    @Suppress("DEPRECATION")
    fun connectionInfo(id: String): ConnectionInfo? {
        val c = webViews[id]?.certificate ?: return null
        val fmt = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
        return ConnectionInfo(
            issuedTo = c.issuedTo?.cName.orEmpty(),
            issuedBy = c.issuedBy?.let { it.oName.orEmpty().ifEmpty { it.cName.orEmpty() } }.orEmpty(),
            validFrom = c.validNotBeforeDate?.let { fmt.format(it) }.orEmpty(),
            validTo = c.validNotAfterDate?.let { fmt.format(it) }.orEmpty(),
        )
    }

    private fun describe(error: SslError): SslProblem {
        val host = UrlUtils.rawHost(error.url)
        val reasons = ArrayList<String>()
        if (error.hasError(SslError.SSL_EXPIRED)) reasons += ziriString(R.string.the_site_s_certificate_has_expired)
        if (error.hasError(SslError.SSL_NOTYETVALID)) reasons += ziriString(R.string.the_site_s_certificate_is_not_valid_yet)
        if (error.hasError(SslError.SSL_IDMISMATCH)) reasons += ziriString(R.string.the_certificate_was_issued_for_a_differe)
        if (error.hasError(SslError.SSL_UNTRUSTED)) reasons += ziriString(R.string.the_certificate_was_not_issued_by_a_trus)
        if (error.hasError(SslError.SSL_DATE_INVALID)) reasons += ziriString(R.string.the_certificate_s_dates_are_invalid)
        if (error.hasError(SslError.SSL_INVALID)) reasons += ziriString(R.string.the_certificate_is_invalid)
        if (reasons.isEmpty()) reasons += ziriString(R.string.the_certificate_could_not_be_verified)
        val c = error.certificate
        val details = buildList {
            add(ziriString(R.string.site, host))
            c?.issuedTo?.cName?.takeIf { it.isNotEmpty() }?.let { add(ziriString(R.string.issued_to_2, it)) }
            c?.issuedBy?.cName?.takeIf { it.isNotEmpty() }?.let { add(ziriString(R.string.issued_by_2, it)) }
        }
        return SslProblem(host, reasons.first(), reasons.drop(1) + details)
    }

    fun navigate(id: String, url: String) {
        cancelSsl(id)
        val target = maybeUpgrade(id, url)
        update(id) { it.copy(url = target, error = null, sslProblem = null, notice = null, insecure = null) }
        if (gateInsecure(id, target)) return
        webViews[id]?.let { load(it, target) }
    }

    fun toggleDesktop(id: String) {
        val t = tab(id) ?: return
        update(id) { it.copy(desktop = !t.desktop) }
        webViews[id]?.let { applyDesktop(it, !t.desktop, t.isTor); it.reload() }
    }

    private fun applyDesktop(wv: WebView, desktop: Boolean, tor: Boolean = false) = wv.settings.run {
        // Tor tabs always hide the phone model, whatever the shield setting says.
        userAgentString = if (desktop) DESKTOP_UA else if (privacy.fingerprintShield || tor) com.ziribrowser.privacy.FingerprintShield.reduceUserAgent(defaultUa) else defaultUa
        useWideViewPort = true
        loadWithOverviewMode = desktop
    }

    fun goBack(id: String) { webViews[id]?.goBack() }
    fun goForward(id: String) { webViews[id]?.goForward() }
    /** Finds the pictures and downloadable files linked or shown on the current page (up to 200). */
    fun pageFiles(id: String, onResult: (List<String>) -> Unit) {
        val wv = webViews[id] ?: return onResult(emptyList())
        val js = "(function(){var o=[],s={};function add(u){if(!u||u.indexOf('data:')==0)return;try{u=new URL(u,location.href).href}catch(e){return}if(s[u])return;s[u]=1;o.push(u)}" +
            "var im=document.images;for(var i=0;i<im.length;i++){var m=im[i];if(m.naturalWidth>=150||m.width>=150)add(m.currentSrc||m.src)}" +
            "var a=document.querySelectorAll('a[href]');for(var j=0;j<a.length;j++){var h=a[j].href;if(/\\.(jpe?g|png|gif|webp|pdf|zip|mp4|mp3|apk)([?#]|\$)/i.test(h))add(h)}" +
            "return JSON.stringify(o.slice(0,200))})()"
        wv.evaluateJavascript(js) { raw ->
            val list = runCatching {
                val inner = org.json.JSONTokener(raw).nextValue() as String
                val arr = org.json.JSONArray(inner)
                (0 until arr.length()).map { arr.getString(it) }.filter { UrlUtils.isHttp(it) }
            }.getOrDefault(emptyList())
            onResult(list)
        }
    }

    /** "New Tor identity": fresh Tor circuits, Tor tabs' cookies and storage wiped, and every Tor tab reloaded. [done] gets true on success. */
    fun newTorIdentity(done: (Boolean) -> Unit) {
        scope.launch {
            val ok = tor.newIdentity()
            withContext(Dispatchers.Main) {
                if (ok) {
                    PrivateProfile.clearTorData()
                    _tabs.value.filter { it.isTor }.forEach { t -> webViews[t.id]?.let { wv -> wv.clearCache(true); wv.clearFormData(); wv.reload() } }
                }
                done(ok)
            }
        }
    }

    fun reload(id: String) { if (webViews[id] == null) rebuildWebView(id) else webViews[id]?.reload() }

    /** The tab's WebView is gone (renderer crash): have the screen create a new one, which loads the tab's address again. */
    private fun rebuildWebView(id: String) = update(id) { it.copy(webViewEpoch = it.webViewEpoch + 1, error = null) }

    fun reloadOrStop(id: String) {
        val wv = webViews[id] ?: return rebuildWebView(id)
        if (tab(id)?.loading == true) wv.stopLoading() else wv.reload()
    }

    private var customViewOwner: String? = null

    fun hideCustomView() {
        customViewOwner = null
        video.fullscreen = false
        video.refresh()
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        _customView.value = null
    }

    // ---- WebView lifecycle -----------------------------------------------------------------

    /** The Activity last shown, so a WebView created while it is up starts life with an Activity context (needed for the keyboard's saved-login suggestions). */
    private var hostActivity: java.lang.ref.WeakReference<Context>? = null

    /** Returns the tab's WebView, creating it on first use. [activity] becomes its context while attached. */
    fun attach(id: String, activity: Context): WebView? {
        val state = tab(id) ?: return null
        hostActivity = java.lang.ref.WeakReference(activity)
        val wv = webViews[id] ?: createWebView(state, null)
        (wv.context as? MutableContextWrapper)?.baseContext = webContext(activity)
        (wv.parent as? android.view.ViewGroup)?.removeView(wv)
        // Compose's AndroidView gives a view with no LayoutParams wrap-content ones, and WebView then sizes the page to its
        // content: every `100vh` / `100dvh` computes to 0, so full-screen layouts (most modern sites) collapse and show blank.
        wv.layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
        wv.onResume()
        return wv
    }

    /** Called when the WebView leaves the screen, so it never keeps the Activity alive. */
    fun detach(id: String) {
        captureThumbnail(id)
        webViews[id]?.let {
            (it.context as? MutableContextWrapper)?.baseContext = webContext(appContext)
            it.onPause()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    /** Pulls the article out of a tab's page for reader view; null when the page has no article. Main thread. */
    fun extractArticle(id: String, onResult: (com.ziribrowser.reader.Article?) -> Unit) {
        val wv = webViews[id] ?: return onResult(null)
        val base = tab(id)?.url.orEmpty()
        wv.evaluateJavascript(com.ziribrowser.reader.ReaderExtractor.script(appContext)) { raw ->
            onResult(com.ziribrowser.reader.ReaderExtractor.parse(raw, base))
        }
    }

    /** True if the ad and tracker lists would block this image on the page, so reader view skips it too. */
    fun readerBlocks(url: String, pageUrl: String): Boolean =
        UrlUtils.isHttp(url) && blocker.decide(url, pageUrl, com.ziribrowser.adblock.ResType.IMAGE) != null

    /** Fills a saved login into the tab's page. The UI asks for the person's unlock before calling this. */
    fun fillLogin(tabId: String, loginId: Long) { webViews[tabId]?.let { passwords.fill(tabId, it, loginId) } }

    private fun createWebView(state: TabState, preset: WebView?): WebView {
        val wv = preset ?: WebView(MutableContextWrapper(webContext(hostActivity?.get() ?: appContext)))
        val isolated = if (state.isPrivate) PrivateProfile.apply(wv, tor = state.isTor) else false
        update(state.id) { it.copy(isolated = isolated, notice = if (state.isPrivate && !isolated) ziriString(R.string.not_isolated_notice) else it.notice) }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            // Security: no access to local files or content providers from web pages.
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setGeolocationEnabled(true) // still gated by the permission prompt
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true // pop-ups arrive in onCreateWindow, where only ones a tap asked for are allowed
            builtInZoomControls = true
            displayZoomControls = false
            safeBrowsingEnabled = true
            textZoom = this@TabsManager.textZoom
            if (state.isPrivate) {
                // Private: nothing is cached to disk and no form data is remembered.
                cacheMode = WebSettings.LOAD_NO_CACHE
                saveFormData = false
            }
        }
        applyDarkWeb(wv)
        applyPrivacy(state.id, wv)
        applyDesktop(wv, state.desktop, state.isTor)
        wv.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY -> onPageScrolled(state.id, scrollY, scrollY - oldScrollY) }
        wv.setFindListener { activeOrdinal, numberOfMatches, _ ->
            _find.value = FindState(if (numberOfMatches > 0) activeOrdinal + 1 else 0, numberOfMatches)
        }
        // Saved logins: never on private or Tor tabs, which keep no trace of what you type.
        if (!state.isPrivate && !state.isTor) passwords.attach(state.id, wv) {
            // After "Proceed anyway" on a bad certificate the page may be an impostor: report no address, so nothing is offered, saved or filled.
            val t = tab(state.id)
            if (t == null || t.certOverrideHost?.equals(UrlUtils.rawHost(t.url), ignoreCase = true) == true) "" else t.url
        }
        wv.webViewClient = client(state.id)
        wv.webChromeClient = chromeClient(state.id)
        wv.setDownloadListener { url, ua, disposition, mime, length ->
            val t = tab(state.id)
            // A page-made file has no address to fetch: read it out of the page itself.
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                saveInPageFile(state.id, wv, url, disposition, mime)
                return@setDownloadListener
            }
            if (t?.isTor == true) setTorKeepAlive(true) // before the tab may close below, so Tor isn't shut down under the download prompt
            onDownload(
                DownloadRequest(
                    url = url, userAgent = ua, contentDisposition = disposition, mimeType = mime,
                    contentLength = length, cookie = PrivateProfile.cookieFor(url, t?.isPrivate == true, t?.isTor == true), viaTor = t?.isTor == true,
                    referer = t?.url.orEmpty(), isPrivate = t?.isPrivate == true,
                ),
            )
            // A tab opened only to fetch a file (a link in a new tab, a link from another app) never showed a page: don't leave it behind as an
            // untitled tab. The download prompt belongs to the app, not to the tab, so it stays.
            // (A page that merely has no title yet is not "never showed a page": it has an address, so it stays.)
            val neverShowedPage = wv.url.let { it == null || it == "about:blank" || it.isEmpty() }
            if (t != null && !wv.canGoBack() && t.title.isBlank() && neverShowedPage) scope.launch(Dispatchers.Main) { closeTab(state.id) }
        }
        wv.addJavascriptInterface(BlobBridge(state.id), "ZiriBlob")
        trackTaps(state.id, wv)
        // Hides ad elements (see Cosmetic.kt). Runs before the page's own scripts, in every frame.
        wv.addJavascriptInterface(CosmeticBridge(state.id), "ZiriCos")
        if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.DOCUMENT_START_SCRIPT)) {
            if (runCatching {
                    androidx.webkit.WebViewCompat.addDocumentStartJavaScript(wv, com.ziribrowser.adblock.BlockingManager.cosmeticScript, setOf("*"))
                    androidx.webkit.WebViewCompat.addDocumentStartJavaScript(wv, com.ziribrowser.adblock.BlockingManager.popupGuardScript, setOf("*"))
                    androidx.webkit.WebViewCompat.addDocumentStartJavaScript(wv, com.ziribrowser.adblock.BlockingManager.scriptletScript, setOf("*"))
                }.isSuccess) cosmeticReady.add(state.id)
        }
        wv.setOnLongClickListener {
            val r = wv.hitTestResult
            val extra = r.extra
            val target = when (r.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> HitTarget(extra, null)
                WebView.HitTestResult.IMAGE_TYPE, WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> HitTarget(null, extra)
                else -> null
            }
            if (target != null && UrlUtils.isHttp(extra)) { _hitTarget.value = target; true } else false
        }
        webViews[state.id] = wv
        if (preset == null && state.url.isNotEmpty()) {
            // A tab opened with an address (a link from another app, a restored tab) gets the same https-first / https-only treatment.
            val target = maybeUpgrade(state.id, state.url)
            if (target != state.url) update(state.id) { it.copy(url = target) }
            if (!gateInsecure(state.id, target)) load(wv, target)
        }
        return wv
    }


    // ---- files the page builds itself (blob: and data: links: Pinterest, wallpapers.com and many "Download" buttons) --------------------------

    private val blobTransfers = java.util.concurrent.ConcurrentHashMap<String, BlobTransfer>()

    private class BlobTransfer(val tabId: String, val file: java.io.File, val disposition: String?, val mime: String?) {
        val out = java.io.FileOutputStream(file)
        var size = 0L
    }

    private fun localDir() = java.io.File(appContext.cacheDir, "page-files").apply {
        mkdirs()
        // Leftovers of a transfer that never finished.
        listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3600_000L) it.delete() }
    }

    /** Hands a finished page file to the normal download prompt. */
    private fun offerLocal(tabId: String, file: java.io.File, disposition: String?, mime: String?) {
        val t = tab(tabId)
        val page = t?.url.orEmpty()
        // The file's own first bytes say what it is; the type the page or WebView reports (often "text/plain" for a blob) is only a fallback.
        val head = ByteArray(64)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0).coerceAtLeast(0)
        val reported = mime?.substringBefore(';')?.trim()?.lowercase()?.takeUnless { com.ziribrowser.download.FileUtils.isVagueMime(it) }
        val clean = com.ziribrowser.download.FileUtils.sniffMime(head.copyOf(n)) ?: reported
        val hasName = disposition?.contains("filename", ignoreCase = true) == true
        // No name from the page: use the site and the time, so files are told apart ("wallpapers.com-20261214-1210.jpg").
        val title = if (hasName) null else UrlUtils.host(page).removePrefix("www.").ifEmpty { "download" } + "-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
        onDownload(
            DownloadRequest(
                url = page, mimeType = clean, contentDisposition = disposition, contentLength = file.length(), title = title,
                referer = page, isPrivate = t?.isPrivate == true, viaTor = false, localFile = file,
            ),
        )
    }

    private fun saveInPageFile(tabId: String, wv: WebView, url: String, disposition: String?, mime: String?) {
        if (url.startsWith("data:")) {
            scope.launch(Dispatchers.IO) {
                val f = runCatching {
                    val comma = url.indexOf(',')
                    require(comma > 0)
                    val meta = url.substring(5, comma)
                    val payload = url.substring(comma + 1)
                    val bytes = if (meta.endsWith(";base64", ignoreCase = true)) android.util.Base64.decode(payload, android.util.Base64.DEFAULT)
                    else java.net.URLDecoder.decode(payload.replace("+", "%2B"), "UTF-8").toByteArray()
                    java.io.File(localDir(), "d-" + System.nanoTime()).also { it.writeBytes(bytes) } to meta.substringBefore(';')
                }.getOrNull()
                if (f == null) { toastFailed(); return@launch }
                offerLocal(tabId, f.first, disposition, mime?.takeIf { it.isNotBlank() } ?: f.second)
            }
            return
        }
        val token = java.util.UUID.randomUUID().toString()
        val file = java.io.File(localDir(), "b-$token")
        blobTransfers[token] = BlobTransfer(tabId, file, disposition, mime)
        // Read the blob inside the page (only the page can) and pass it over in pieces, so a big file never sits in memory whole.
        val js = "(async function(u,t){try{var r=await fetch(u);var b=await r.blob();var n=b.size,C=786432,o=0;" +
            "if(n===0){ZiriBlob.chunk(t,'',true,b.type);return}" +
            "while(o<n){var d=await new Promise(function(a,e){var f=new FileReader();f.onload=function(){a(f.result)};f.onerror=e;f.readAsDataURL(b.slice(o,o+C))});" +
            "o+=C;ZiriBlob.chunk(t,d.substring(d.indexOf(',')+1),o>=n,b.type)}}catch(e){ZiriBlob.fail(t)}})(" +
            org.json.JSONObject.quote(url) + "," + org.json.JSONObject.quote(token) + ")"
        wv.evaluateJavascript(js, null)
        // A page that never answers must not leave the file behind.
        scope.launch { delay(120_000); blobTransfers.remove(token)?.let { runCatching { it.out.close() }; it.file.delete() } }
    }

    private fun toastFailed() {
        scope.launch(Dispatchers.Main) { android.widget.Toast.makeText(appContext, ziriString(R.string.failed), android.widget.Toast.LENGTH_SHORT).show() }
    }

    // ---- redirects a page starts by itself --------------------------------------------------------------
    private val lastTap = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val pageStartedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val prevPage = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Remembers when the person last tapped (not scrolled) in the tab: a redirect right after a tap is probably theirs. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun trackTaps(id: String, wv: WebView) {
        var downAt = 0L; var dx = 0f; var dy = 0f
        val slop = android.view.ViewConfiguration.get(wv.context).scaledTouchSlop
        wv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> { downAt = e.eventTime; dx = e.x; dy = e.y }
                android.view.MotionEvent.ACTION_UP ->
                    if (e.eventTime - downAt < 500 && Math.abs(e.x - dx) < slop && Math.abs(e.y - dy) < slop) lastTap[id] = android.os.SystemClock.uptimeMillis()
            }
            false
        }
    }

    /**
     * A page that has already had ads blocked on it, and then sends the whole tab to another site on its own (no tap, no gesture),
     * is an ad hijacking the page (fake "browser issue" and "verify you are human" pages). Pages without blocked ads, and anything
     * the person just tapped, are never touched.
     */
    private fun isHijack(id: String, target: String, request: WebResourceRequest): Boolean {
        if (!request.isForMainFrame || request.hasGesture() || request.isRedirect) return false
        val cur = tab(id)?.url.orEmpty()
        if (!UrlUtils.isHttp(cur) || !UrlUtils.isHttp(target)) return false
        val from = com.ziribrowser.adblock.registrable(UrlUtils.rawHost(cur).lowercase())
        val to = com.ziribrowser.adblock.registrable(UrlUtils.rawHost(target).lowercase())
        if (from == to) return false
        if (blockCounter.blockedNow(id) == 0) return false
        if (android.os.SystemClock.uptimeMillis() - (lastTap[id] ?: -10_000L) < 5000) return false
        return blocker.effectiveFor(UrlUtils.rawHost(cur)).ads
    }

    /** Tabs whose page-start script is installed, so nothing needs injecting by hand. */
    private val cosmeticReady: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Hands the page-start script the stylesheet that hides ads. The page only ever gets CSS back, never anything from the app. */
    private inner class CosmeticBridge(private val tabId: String) {
        private fun pageHost() = tab(tabId)?.url?.let { UrlUtils.rawHost(it) }.orEmpty()

        @android.webkit.JavascriptInterface
        fun site(host: String): String = blocker.cosmeticSite(pageHost(), host) ?: "?"

        /** Script rules for this page (JSON, see Scriptlets.kt). */
        @android.webkit.JavascriptInterface
        fun scriptlets(host: String): String = blocker.scriptletsFor(pageHost(), host)

        @android.webkit.JavascriptInterface
        fun generic(host: String, classes: String, ids: String): String = blocker.cosmeticTokens(pageHost(), host, classes, ids)

        /** A script wants to open a window to [url]. False: don't (and the person is told). */
        @android.webkit.JavascriptInterface
        fun popup(frameHost: String, url: String, explicit: Boolean): Boolean {
            val ok = blocker.allowScriptPopup(pageHost(), frameHost, url, explicit)
            if (!ok) android.os.Handler(android.os.Looper.getMainLooper()).post { popupBlocked(tabId) }
            return ok
        }
    }

    // ---- pop-up windows ----------------------------------------------------------------------------
    /** Pop-up tabs whose address is still being checked (until their first page has loaded). */
    private val popupWatch: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Pop-up tabs not yet on screen: a window that turns out to be an ad is closed before it is ever shown. */
    private val popupHidden: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Closes pop-up tab [id] if it is heading to an ad. True if it was closed (the load must not go on). Safe to call from any thread. */
    private fun vetPopup(id: String, url: String): Boolean {
        if (id !in popupWatch || !UrlUtils.isHttp(url)) return false
        val openerId = tab(id)?.openerId
        val opener = openerId?.let { tab(it)?.url }.orEmpty()
        if (blocker.blocksPopup(url, opener)) {
            popupWatch.remove(id); popupHidden.remove(id)
            android.os.Handler(android.os.Looper.getMainLooper()).post { closeTab(id); if (openerId != null) popupBlocked(openerId) }
            return true
        }
        showPopup(id)
        return false
    }

    /** Brings a pop-up tab that was waiting off screen to the front. */
    private fun showPopup(id: String) {
        if (popupHidden.remove(id)) android.os.Handler(android.os.Looper.getMainLooper()).post { if (tab(id) != null) _activeId.value = id }
    }

    /** Receives a blob from the page. A page can only add to a transfer Ziri started: it needs the one-time token. */
    private inner class BlobBridge(private val tabId: String) {
        @android.webkit.JavascriptInterface
        fun chunk(token: String, base64: String, last: Boolean, type: String?) {
            val tr = blobTransfers[token]?.takeIf { it.tabId == tabId } ?: return
            try {
                val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                tr.size += bytes.size
                if (tr.size > MAX_PAGE_FILE) throw java.io.IOException("too large")
                tr.out.write(bytes)
                if (last) {
                    tr.out.close()
                    blobTransfers.remove(token)
                    offerLocal(tr.tabId, tr.file, tr.disposition, type?.takeIf { it.isNotBlank() } ?: tr.mime)
                }
            } catch (e: Exception) {
                blobTransfers.remove(token)
                runCatching { tr.out.close() }
                tr.file.delete()
                toastFailed()
            }
        }

        @android.webkit.JavascriptInterface
        fun fail(token: String) {
            val tr = blobTransfers.remove(token)?.takeIf { it.tabId == tabId } ?: return
            runCatching { tr.out.close() }
            tr.file.delete()
            toastFailed()
        }
    }

    private val lastPopup = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Tells the person a pop-up was stopped; the note goes away by itself after a few seconds. */
    private fun popupBlocked(id: String) {
        val msg = ziriString(R.string.popup_blocked)
        update(id) { if (it.notice == null) it.copy(notice = msg) else it }
        scope.launch { delay(4000); update(id) { if (it.notice == msg) it.copy(notice = null) else it } }
    }

    private fun client(id: String) = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            // Only http(s) loads in the page; intent:, file:, javascript: and other schemes are refused.
            val u = request.url.toString()
            if (!UrlUtils.isHttp(u)) {
                // Links that hand over to an app (intent:, market:) work only from a real tap, and never in a Tor tab (the app would not use Tor).
                if (request.hasGesture() && request.isForMainFrame && tab(id)?.isTor != true) openExternal(view, u)
                return true
            }
            if (request.isForMainFrame && vetPopup(id, u)) return true
            if (isHijack(id, u, request) ||
                (request.isForMainFrame && !request.hasGesture() && !request.isRedirect && blocker.blocksNavigation(u, tab(id)?.url.orEmpty()))) {
                popupBlocked(id)
                // A page that only exists to send you on (an ad gate) would leave the tab stuck on its "please wait" screen: step back.
                if (android.os.SystemClock.uptimeMillis() - (pageStartedAt[id] ?: 0L) < 12_000) view.post {
                    when {
                        view.canGoBack() -> view.goBack()
                        tab(id)?.openerId != null -> closeTab(id) // a window opened just for the gate: close it
                        else -> prevPage[id]?.let { load(view, it) } // the gate replaced the page in the history: reopen the page before it
                    }
                }
                return true
            }
            // A Google Play app page opens in the Play Store app (as in Chrome), when it is installed and the person tapped the link.
            if (request.hasGesture() && request.isForMainFrame && tab(id)?.isTor != true && isPlayAppPage(request.url) && openPlayApp(request.url)) return true
            if (request.isForMainFrame) {
                // Rewriting re-issues the request as a GET, which would drop a form's POST body, so only plain GETs are rewritten.
                val isGet = request.method.equals("GET", ignoreCase = true)
                val upgraded = if (isGet) maybeUpgrade(id, u) else u
                if (upgraded != u) { loadSoon(view, upgraded); return true }
                if (gateInsecure(id, u)) return true
                if (isGet && privacy.stripTrackingParams) {
                    val cleaned = com.ziribrowser.privacy.TrackingParams.clean(u)
                    if (cleaned != u) { loadSoon(view, cleaned); return true }
                }
            }
            return false
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
            if (!request.isForMainFrame) return
            val tried = upgrades[id]
            val host = request.url.host
            // A refused or failed certificate on the secure address is not "this site has no HTTPS": never fall back to http after one.
            val sslFailure = error.errorCode == android.webkit.WebViewClient.ERROR_FAILED_SSL_HANDSHAKE
            if (sslFailure && sslRefused.remove(id)) { update(id) { it.copy(loading = false) }; return } // they said no: nothing to fall back to, nothing to report
            if (tried != null && request.url.scheme == "https" && host != null && host.equals(UrlUtils.rawHost(tried.first), ignoreCase = true)) {
                // The site has no working HTTPS: open the http version, but say so.
                upgrades.remove(id)
                if (gateInsecure(id, tried.first)) return
                httpFallbackHosts += host
                update(id) { it.copy(url = tried.first, notice = ziriString(R.string.no_https_notice, host)) }
                loadSoon(view, tried.first)
            } else {
                update(id) { it.copy(loading = false, error = ziriString(R.string.this_page_couldn_t_load, error.description)) }
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): android.webkit.WebResourceResponse? {
            val url = request.url.toString()
            sniff(id, url, request.requestHeaders)
            if (request.isForMainFrame && vetPopup(id, url)) return blockedResponse()
            // Never touch the page itself, only what it pulls in.
            if (!request.isForMainFrame && UrlUtils.isHttp(url)) {
                val kind = blocker.decide(url, tab(id)?.url.orEmpty(), guessType(request))
                if (kind != null) {
                    countBlocked(id)
                    // A blocked frame tells the page, which hides the (now empty) frame instead of leaving a blank box or overlay behind.
                    val hdr = { name: String -> request.requestHeaders.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty() }
                    val isFrame = hdr("Sec-Fetch-Dest").let { it == "iframe" || it == "frame" } || hdr("Accept").startsWith("text/html")
                    return if (isFrame) blockedFrameResponse() else blockedResponse()
                }
            }
            return null
        }

        private fun hideAdSlots(view: WebView, url: String) {
            // Only for a WebView too old to run the page-start script.
            if (id !in cosmeticReady && UrlUtils.isHttp(url) && blocker.hidesAdSlots(UrlUtils.rawHost(url))) view.evaluateJavascript(com.ziribrowser.adblock.BlockingManager.cosmeticScript + com.ziribrowser.adblock.BlockingManager.popupGuardScript, null)
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            if (_media.value.containsKey(id)) _media.update { it - id }
            passwords.onNavigation(id)
            resetBlocked(id)
            pageStartedAt[id] = android.os.SystemClock.uptimeMillis()
            tab(id)?.url?.takeIf { UrlUtils.isHttp(it) && it != url && it != shown(url) }?.let { prevPage[id] = it }
            if (id == _activeId.value) setChromeHidden(false) // a new page: show the bars
            hideAdSlots(view, url)
            update(id) { it.copy(url = shown(url), loading = true, error = null) }
        }

        override fun onPageFinished(view: WebView, url: String) {
            // Landed on https: the upgrade worked, so a later visit to the http address must not look like a bounce back.
            if (url.startsWith("https://", ignoreCase = true)) upgrades.remove(id)
            if (url != "about:blank") showPopup(id)
            update(id) {
                it.copy(url = shown(url), title = view.title.orEmpty(), loading = false,
                    canGoBack = view.canGoBack(), canGoForward = view.canGoForward())
            }
            val t = tab(id) ?: return
            video.restore(view, t)
            hideAdSlots(view, url)
            if (!t.isPrivate && UrlUtils.isHttp(url) && lastLogged[id] != url) {
                lastLogged[id] = url
                scope.launch { historyDao.insert(HistoryEntity(title = t.title.ifEmpty { url }, url = url)) }
            }
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            // A site that changes episode without reloading changes the address only: the videos of the earlier episode must go.
            val before = lastNavUrl.put(id, url)
            if (!isReload && before != null && !MediaScope.samePage(before, url)) {
                val now = android.os.SystemClock.elapsedRealtime()
                _media.update { m ->
                    val kept = m[id]?.let { MediaScope.afterNavigation(it, now) } ?: return@update m
                    if (kept.isEmpty()) m - id else m + (id to kept)
                }
            }
            update(id) { it.copy(url = shown(url), canGoBack = view.canGoBack(), canGoForward = view.canGoForward()) }
        }

        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            // Never bypass silently: hold the decision until the user answers the warning screen.
            sslHandlers.remove(id)?.cancel()
            sslHandlers[id] = handler
            update(id) { it.copy(loading = false, sslProblem = describe(error)) }
        }

        override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
            // The page's renderer crashed or was killed for memory; drop the WebView and rebuild it on demand.
            webViews.remove(id)?.let { wv ->
                passwords.detach(id, wv)
                runCatching { shieldScripts.remove(id)?.remove() }
                torUnsafe.remove(wv)
                (wv.parent as? android.view.ViewGroup)?.removeView(wv); wv.destroy()
            }
            if (customViewOwner == id) hideCustomView() // a video that was fullscreen must not leave a dead black overlay
            update(id) { it.copy(loading = false, error = ziriString(R.string.this_page_ran_out_of_memory_reload_to_tr)) }
            return true
        }
    }

    private fun chromeClient(id: String) = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            update(id) { it.copy(progress = newProgress, loading = newProgress < 100) }
        }

        override fun onReceivedTitle(view: WebView, title: String?) {
            update(id) { it.copy(title = title.orEmpty()) }
        }

        override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
            // Only a window a tap asked for, and never more than one in quick succession (ad pages open a pile of them from a single tap).
            val now = android.os.SystemClock.uptimeMillis()
            if (!isUserGesture || now - (lastPopup[id] ?: -10_000L) < 1500) { popupBlocked(id); return false }
            lastPopup[id] = now
            val parent = tab(id)
            // Kept off screen until its address has been checked: a window that goes to an ad is closed without ever being shown.
            val newId = openTab(null, isPrivate = parent?.isPrivate == true, isTor = parent?.isTor == true, activate = false, openerId = id)
            popupWatch.add(newId); popupHidden.add(newId)
            scope.launch { delay(2500); showPopup(newId) } // a window that stays blank (the page writes into it) must not stay hidden
            scope.launch { delay(6000); popupWatch.remove(newId) } // ad windows hop through several redirects: keep checking each one for a while
            val newView = WebView(MutableContextWrapper(webContext(appContext)))
            createWebView(tab(newId)!!, newView)
            (resultMsg.obj as WebView.WebViewTransport).webView = newView
            resultMsg.sendToTarget()
            return true
        }

        /** A window a script opened closes itself (login pop-ups do this when they are done): close its tab and go back to the page that opened it. */
        override fun onCloseWindow(window: WebView) {
            if (tab(id)?.openerId == null) return
            android.os.Handler(android.os.Looper.getMainLooper()).post { closeTab(id) }
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            customViewOwner = id
            video.fullscreen = true
            video.refresh()
            customViewCallback?.onCustomViewHidden()
            customViewCallback = callback
            _customView.value = view
        }

        override fun onHideCustomView() { hideCustomView() }

        override fun onShowFileChooser(
            webView: WebView, filePathCallback: ValueCallback<Array<Uri>>, params: FileChooserParams,
        ): Boolean {
            val launch = fileChooser ?: return false
            return runCatching { launch(filePathCallback, params.createIntent()) }.getOrDefault(false)
        }

        override fun onPermissionRequest(request: PermissionRequest) {
            val wanted = request.resources.mapNotNull {
                when (it) {
                    PermissionRequest.RESOURCE_VIDEO_CAPTURE -> SiteKind.CAMERA to it
                    PermissionRequest.RESOURCE_AUDIO_CAPTURE -> SiteKind.MICROPHONE to it
                    else -> null // DRM, MIDI etc. stay denied
                }
            }
            if (wanted.isEmpty()) { request.deny(); return }
            val origin = request.origin.toString().trimEnd('/')
            handleSiteRequest(id, origin, wanted.map { it.first }.distinct()) { ok ->
                if (ok) request.grant(wanted.map { it.second }.toTypedArray()) else request.deny()
            }
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
            handleSiteRequest(id, origin.trimEnd('/'), listOf(SiteKind.LOCATION)) { ok -> callback.invoke(origin, ok, false) }
        }

        override fun onConsoleMessage(m: ConsoleMessage): Boolean = true
    }
}
