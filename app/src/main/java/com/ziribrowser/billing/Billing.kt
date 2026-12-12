package com.ziribrowser.billing

import android.app.Activity
import android.content.Context
import android.util.Log
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.ziribrowser.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The product ids to create in Google Play Console (Monetize > Products). They must match exactly.
 *  - [SUPPORTER]: one-time product, bought once, kept for good.
 *  - [TIPS]: one-time products that are consumed right after purchase, so a tip can be left again.
 *  - [PRO]: a subscription (add a monthly and a yearly base plan). Not shown until [PRO_AVAILABLE] is true.
 */
object Products {
    const val SUPPORTER = "ziri_supporter"
    val TIPS = listOf("ziri_tip_1", "ziri_tip_3", "ziri_tip_10")
    const val PRO = "ziri_pro"

    /** Flip to true once Pro gives people something real (see the plan); a paid plan must not be sold with nothing behind it. */
    const val PRO_AVAILABLE = false
}

/** How long to wait for one answer from Google Play before giving up on it (a hung Play Store must not freeze Restore or the lock). */
private const val PLAY_TIMEOUT_MS = 8_000L

/** Something the screen should tell the person, once. */
enum class BillingEvent { TIP_THANKS, SUPPORTER_THANKS, PRO_WELCOME, PENDING, FAILED, CHECKED, UNAVAILABLE }

/** One way to buy a subscription: a base plan (monthly, yearly) with its offer token and the price shown to the person. */
data class PlanOffer(val basePlanId: String, val offerToken: String, val price: String, val period: String, val hasTrial: Boolean)

/**
 * Talks to Google Play Billing. No account, no server and no personal data of ours: Play does the payment and tells the app
 * what the person owns. What it says is cached in settings so the app still knows offline, and replaced at every check
 * (a refunded purchase therefore stops counting the next time the app starts or the support page opens).
 */
class BillingManager(private val context: Context, private val scope: CoroutineScope, private val settings: SettingsRepository) {
    private val _products = MutableStateFlow<Map<String, ProductDetails>>(emptyMap())
    /** Product details by id, once Play has answered. Empty until then, or if Play is unavailable. */
    val products: StateFlow<Map<String, ProductDetails>> = _products

    private val _ready = MutableStateFlow(false)
    val ready: StateFlow<Boolean> = _ready

    // A channel, not a shared flow: a message for something that finished while the support page was closed waits for the page
    // and is shown once, instead of being dropped.
    private val _events = Channel<BillingEvent>(capacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: Flow<BillingEvent> = _events.receiveAsFlow()
    private fun emit(e: BillingEvent) { _events.trySend(e) }

    private val lock = Mutex()
    @Volatile private var connecting = false

    private val client: BillingClient = BillingClient.newBuilder(context)
        .setListener { result, purchases ->
            when (result.responseCode) {
                BillingClient.BillingResponseCode.OK -> if (!purchases.isNullOrEmpty()) scope.launch { handle(purchases, announce = true) }
                BillingClient.BillingResponseCode.USER_CANCELED -> {}
                BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> scope.launch { refresh(); emit(BillingEvent.CHECKED) }
                else -> { Log.w("Ziri", "purchase failed: ${result.debugMessage}"); emit(BillingEvent.FAILED) }
            }
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    /**
     * Connects to Play (if it isn't already) and loads the prices (if they aren't loaded). Safe to call as often as needed, and
     * it tries again each time it is called, so a failed first attempt (offline, Play busy) is not final for the whole session.
     */
    fun start() {
        if (client.isReady) {
            if (_products.value.isEmpty()) scope.launch { loadProducts() }
            return
        }
        if (connecting) return
        connecting = true
        connect()
    }

    private fun connect() {
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                connecting = false
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    _ready.value = true
                    scope.launch { loadProducts(); refresh() }
                } else {
                    Log.w("Ziri", "billing unavailable: ${result.debugMessage}")
                    _ready.value = false
                }
            }
            override fun onBillingServiceDisconnected() { connecting = false; _ready.value = false }
        })
    }

    private suspend fun loadProducts() {
        val found = HashMap<String, ProductDetails>()
        suspend fun query(type: String, ids: List<String>) {
            if (ids.isEmpty()) return
            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(ids.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build() })
                .build()
            val r = runCatching { withTimeoutOrNull(PLAY_TIMEOUT_MS) { client.queryProductDetails(params) } }.getOrNull() ?: return
            if (r.billingResult.responseCode == BillingClient.BillingResponseCode.OK) r.productDetailsList.orEmpty().forEach { found[it.productId] = it }
        }
        query(BillingClient.ProductType.INAPP, listOf(Products.SUPPORTER) + Products.TIPS)
        if (Products.PRO_AVAILABLE) query(BillingClient.ProductType.SUBS, listOf(Products.PRO))
        _products.value = found
    }

    /**
     * Asks Play what the person owns now, finishes any purchase that was left open, and saves the answer.
     * Returns false when Play could not be asked at all.
     */
    suspend fun refresh(): Boolean = lock.withLock {
        if (!client.isReady) return@withLock false
        val inapp = runCatching { withTimeoutOrNull(PLAY_TIMEOUT_MS) { client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()) } }.getOrNull()
        val subs = if (Products.PRO_AVAILABLE) runCatching { withTimeoutOrNull(PLAY_TIMEOUT_MS) { client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()) } }.getOrNull() else null
        val inappOk = inapp?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK
        val subsOk = subs?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK
        // A failed question leaves the saved answer alone: being offline must never take away what someone paid for.
        if (inappOk) handleLocked(inapp!!.purchasesList, announce = false)
        if (subsOk) handleLocked(subs!!.purchasesList, announce = false)
        if (inappOk || subsOk) {
            val owned = (if (inappOk) inapp!!.purchasesList else emptyList()) + (if (subsOk) subs!!.purchasesList else emptyList())
            val supporter = if (inappOk) owned.any { it.isOwned() && Products.SUPPORTER in it.products } else null
            val pro = if (subsOk) owned.any { it.isOwned() && Products.PRO in it.products } else null
            val before = settings.isSupporter.first()
            settings.setPurchasesPartial(supporter, pro)
            // A purchase that was waiting (a slow payment) and has now gone through: say thanks the next time the page is open.
            if (supporter == true && !before) emit(BillingEvent.SUPPORTER_THANKS)
        }
        inappOk || subsOk
    }

    /** The "Restore purchases" button: always answers, whether Play is reachable or not. */
    suspend fun restore() {
        if (!client.isReady) { start(); emit(BillingEvent.UNAVAILABLE); return }
        // Never leave the person waiting on a silent button: if Play (or another check that holds the lock) is slow, say so after a few seconds.
        emit(if (withTimeoutOrNull(12_000L) { refresh() } == true) BillingEvent.CHECKED else BillingEvent.UNAVAILABLE)
    }

    private suspend fun handle(purchases: List<Purchase>, announce: Boolean) = lock.withLock {
        handleLocked(purchases, announce)
        val supporter = purchases.any { it.isOwned() && Products.SUPPORTER in it.products }
        val pro = purchases.any { it.isOwned() && Products.PRO in it.products }
        if (supporter || pro) settings.setPurchasesPartial(if (supporter) true else null, if (pro) true else null)
    }

    private fun Purchase.isOwned() = purchaseState == Purchase.PurchaseState.PURCHASED

    private suspend fun handleLocked(purchases: List<Purchase>, announce: Boolean) {
        for (p in purchases) {
            when (p.purchaseState) {
                Purchase.PurchaseState.PENDING -> if (announce) emit(BillingEvent.PENDING)
                Purchase.PurchaseState.PURCHASED -> {
                    val isTip = p.products.any { it in Products.TIPS }
                    if (isTip) {
                        // Consuming finishes the tip and lets it be bought again. Play refunds a purchase that is never finished.
                        val r = runCatching { withTimeoutOrNull(PLAY_TIMEOUT_MS) { client.consumePurchase(ConsumeParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) } }.getOrNull()
                        if (announce && r?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK) emit(BillingEvent.TIP_THANKS)
                    } else {
                        if (!p.isAcknowledged) {
                            val r = runCatching { withTimeoutOrNull(PLAY_TIMEOUT_MS) { client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) } }.getOrNull()
                            if (r?.responseCode != BillingClient.BillingResponseCode.OK) continue
                        }
                        if (announce) emit(if (Products.PRO in p.products) BillingEvent.PRO_WELCOME else BillingEvent.SUPPORTER_THANKS)
                    }
                }
            }
        }
    }

    /** Opens Google Play's purchase sheet for [productId]. [offerToken] is only for subscriptions. */
    fun buy(activity: Activity, productId: String, offerToken: String? = null) {
        val details = _products.value[productId] ?: run { emit(BillingEvent.FAILED); return }
        val item = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details)
            .apply { if (offerToken != null) setOfferToken(offerToken) }.build()
        val result = client.launchBillingFlow(activity, BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(item)).build())
        if (result.responseCode != BillingClient.BillingResponseCode.OK) emit(BillingEvent.FAILED)
    }

    /** Price text of a one-time product ("$4.99"), or null while it isn't known. */
    fun price(productId: String): String? = _products.value[productId]?.oneTimePurchaseOfferDetails?.formattedPrice

    /** The plans of the Pro subscription, cheapest period first is not assumed: Play's order is kept. A plan with a free trial uses that offer. */
    fun proPlans(): List<PlanOffer> {
        val offers = _products.value[Products.PRO]?.subscriptionOfferDetails.orEmpty()
        return offers.groupBy { it.basePlanId }.mapNotNull { (plan, list) ->
            val pick = list.firstOrNull { o -> o.pricingPhases.pricingPhaseList.any { it.priceAmountMicros == 0L } } ?: list.first()
            val recurring = pick.pricingPhases.pricingPhaseList.lastOrNull() ?: return@mapNotNull null
            PlanOffer(plan, pick.offerToken, recurring.formattedPrice, recurring.billingPeriod, pick.pricingPhases.pricingPhaseList.any { it.priceAmountMicros == 0L })
        }
    }
}
