package com.ziribrowser.adblock

/**
 * Sites where page scripts are never touched, whatever a list says: sign-in, payment and banking pages, government sites.
 * A script rule changes what a page sees, which is harmless on a video site and not on a page that moves money or asks for a password.
 * Matching errs on the side of leaving a page alone: a missed ad is better than a changed payment page.
 */
object Sensitive {
    private val domains = setOf(
        "paypal.com", "paypalobjects.com", "stripe.com", "stripe.network", "wise.com", "revolut.com", "coinbase.com", "binance.com",
        "paytm.com", "phonepe.com", "razorpay.com", "onlinesbi.sbi", "sbi.co.in", "npci.org.in", "venmo.com", "cash.app",
        "accounts.google.com", "myaccount.google.com", "pay.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com",
        "okta.com", "auth0.com", "1password.com", "lastpass.com", "bitwarden.com", "proton.me",
    )
    private val labels = setOf(
        "login", "signin", "sign-in", "sso", "auth", "oauth", "accounts", "account", "secure", "pay", "payment", "payments", "checkout",
        "billing", "wallet", "idp", "netbanking", "ebanking", "onlinebanking", "banking", "password", "passwords",
    )
    private val tlds = setOf("gov", "mil", "bank")

    fun host(host: String): Boolean {
        val h = host.lowercase().trimEnd('.').removePrefix("www.")
        if (h.isEmpty()) return false
        for (d in domains) if (h == d || h.endsWith(".$d")) return true
        val parts = h.split('.')
        if (parts.last() in tlds) return true
        if (parts.size >= 3 && parts[parts.size - 2] == "gov") return true // gov.in, gov.uk …
        // The host name without its last label (the TLD): any label that is a sensitive word or has "bank" in it.
        for (p in parts.dropLast(1)) if (p in labels || p.contains("bank")) return true
        return false
    }
}
