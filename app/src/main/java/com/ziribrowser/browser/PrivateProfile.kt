package com.ziribrowser.browser

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Private tabs use a separate WebView profile (own cookies, storage and cache) where the system
 * WebView supports it. This is the only file that touches the Profile API.
 */
object PrivateProfile {
    private const val NAME = "ziri_private"
    /** Tor tabs get their own profile: cookies a private tab collected on the normal connection must never reach a site over Tor. */
    private const val TOR_NAME = "ziri_tor"
    private fun name(tor: Boolean) = if (tor) TOR_NAME else NAME

    val isSupported: Boolean
        get() = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /** Must be called before the WebView loads anything. Returns true if the tab is truly isolated. */
    fun apply(webView: WebView, tor: Boolean = false): Boolean {
        if (!isSupported) return false
        // A wipe that failed because the old WebView still held the profile: finish it before a new session starts on top of old data.
        if (name(tor) in pending && runCatching { ProfileStore.getInstance().deleteProfile(name(tor)) }.isSuccess) pending.remove(name(tor))
        return runCatching {
            ProfileStore.getInstance().getOrCreateProfile(name(tor))
            WebViewCompat.setProfile(webView, name(tor))
            true
        }.getOrDefault(false)
    }

    fun cookieFor(url: String, isPrivate: Boolean, isTor: Boolean = false): String {
        if (isPrivate && isSupported) {
            // Never fall back to the normal jar: that would send your signed-in cookie from a private tab.
            return runCatching { ProfileStore.getInstance().getProfile(name(isTor))?.cookieManager?.getCookie(url) }.getOrNull().orEmpty()
        }
        // A private tab on an engine without profiles must not borrow the normal cookie jar (it holds the signed-in cookies).
        if (isPrivate) return ""
        return CookieManager.getInstance().getCookie(url).orEmpty()
    }

    /**
     * Wipes what a private session stored: the clearnet-private profile, the Tor profile, or both (the default).
     * Call when the last tab of that kind closes. If the profile is still in use the delete fails, so it is retried a little later.
     */
    fun clear(tor: Boolean? = null) {
        if (!isSupported) return
        listOfNotNull(if (tor != true) NAME else null, if (tor != false) TOR_NAME else null).forEach { n -> wipe(n, 0) }
    }

    /** Empties the Tor profile's cookies and site storage while its tabs stay open (used by "New Tor identity"). */
    fun clearTorData() {
        if (!isSupported) return
        runCatching {
            ProfileStore.getInstance().getProfile(TOR_NAME)?.let { p ->
                p.cookieManager.removeAllCookies(null)
                p.webStorage.deleteAllData()
            }
        }
    }

    /** Profiles whose wipe has not succeeded yet; a new private tab finishes the job before it starts. */
    private val pending: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private fun wipe(n: String, attempt: Int) {
        if (runCatching { ProfileStore.getInstance().deleteProfile(n) }.isSuccess) { pending.remove(n); return }
        pending += n
        // Still in use (the closed tab's WebView is going away): try again a little later, a few times.
        if (attempt < 5) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (n in pending) wipe(n, attempt + 1) }, 1500L * (attempt + 1))
    }
}
