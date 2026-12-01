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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

/** Something the screen should tell the person, once. */
enum class BillingEvent { TIP_THANKS, SUPPORTER_THANKS, PRO_WELCOME, PENDING, FAILED, CHECKED }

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

    private val _events = MutableSharedFlow<BillingEvent>(extraBufferCapacity = 8)
    val events: SharedFlow<BillingEvent> = _events

    private val lock = Mutex()
    @Volatile private var started = false

    private val client: BillingClient = BillingClient.newBuilder(context)
        .setListener { result, purchases ->
            when (result.responseCode) {
                BillingClient.BillingResponseCode.OK -> if (!purchases.isNullOrEmpty()) scope.launch { handle(purchases, announce = true) }
                BillingClient.BillingResponseCode.USER_CANCELED -> {}
                BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> scope.launch { refresh() }
                else -> { Log.w("Ziri", "purchase failed: ${result.debugMessage}"); _events.tryEmit(BillingEvent.FAILED) }
            }
        }
        .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        .enableAutoServiceReconnection()
        .build()

    /** Connects to Play and checks what the person owns. Safe to call again; it only does the work once. */
    fun start() {
        if (started) return
        started = true
        connect()
    }

    private fun connect() {
        client.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    _ready.value = true
                    scope.launch { loadProducts(); refresh() }
                } else {
                    Log.w("Ziri", "billing unavailable: ${result.debugMessage}")
                    _ready.value = false
                }
            }
            override fun onBillingServiceDisconnected() { _ready.value = false }
        })
    }

    private suspend fun loadProducts() {
        val found = HashMap<String, ProductDetails>()
        suspend fun query(type: String, ids: List<String>) {
            if (ids.isEmpty()) return
            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(ids.map { QueryProductDetailsParams.Product.newBuilder().setProductId(it).setProductType(type).build() })
                .build()
            val r = runCatching { client.queryProductDetails(params) }.getOrNull() ?: return
            if (r.billingResult.responseCode == BillingClient.BillingResponseCode.OK) r.productDetailsList.orEmpty().forEach { found[it.productId] = it }
        }
        query(BillingClient.ProductType.INAPP, listOf(Products.SUPPORTER) + Products.TIPS)
        if (Products.PRO_AVAILABLE) query(BillingClient.ProductType.SUBS, listOf(Products.PRO))
        _products.value = found
    }

    /** Asks Play what the person owns now, finishes any purchase that was left open, and saves the answer. */
    suspend fun refresh(announce: Boolean = false) = lock.withLock {
        if (!client.isReady) return@withLock
        val inapp = runCatching { client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.INAPP).build()) }.getOrNull()
        val subs = runCatching { client.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()) }.getOrNull()
        val inappOk = inapp?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK
        val subsOk = subs?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK
        // A failed question leaves the saved answer alone: being offline must never take away what someone paid for.
        if (inappOk) handleLocked(inapp!!.purchasesList, announce = false)
        if (subsOk) handleLocked(subs!!.purchasesList, announce = false)
        if (inappOk || subsOk) {
            val owned = (if (inappOk) inapp!!.purchasesList else emptyList()) + (if (subsOk) subs!!.purchasesList else emptyList())
            val supporter = if (inappOk) owned.any { it.isOwned() && Products.SUPPORTER in it.products } else null
            val pro = if (subsOk) owned.any { it.isOwned() && Products.PRO in it.products } else null
            settings.setPurchasesPartial(supporter, pro)
        }
        if (announce) _events.tryEmit(BillingEvent.CHECKED)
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
                Purchase.PurchaseState.PENDING -> if (announce) _events.tryEmit(BillingEvent.PENDING)
                Purchase.PurchaseState.PURCHASED -> {
                    val isTip = p.products.any { it in Products.TIPS }
                    if (isTip) {
                        // Consuming finishes the tip and lets it be bought again. Play refunds a purchase that is never finished.
                        val r = runCatching { client.consumePurchase(ConsumeParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) }.getOrNull()
                        if (announce && r?.billingResult?.responseCode == BillingClient.BillingResponseCode.OK) _events.tryEmit(BillingEvent.TIP_THANKS)
                    } else {
                        if (!p.isAcknowledged) {
                            val r = runCatching { client.acknowledgePurchase(AcknowledgePurchaseParams.newBuilder().setPurchaseToken(p.purchaseToken).build()) }.getOrNull()
                            if (r?.responseCode != BillingClient.BillingResponseCode.OK) continue
                        }
                        if (announce) _events.tryEmit(if (Products.PRO in p.products) BillingEvent.PRO_WELCOME else BillingEvent.SUPPORTER_THANKS)
                    }
                }
            }
        }
    }

    /** Opens Google Play's purchase sheet for [productId]. [offerToken] is only for subscriptions. */
    fun buy(activity: Activity, productId: String, offerToken: String? = null) {
        val details = _products.value[productId] ?: run { _events.tryEmit(BillingEvent.FAILED); return }
        val item = BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(details)
            .apply { if (offerToken != null) setOfferToken(offerToken) }.build()
        val result = client.launchBillingFlow(activity, BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(item)).build())
        if (result.responseCode != BillingClient.BillingResponseCode.OK) _events.tryEmit(BillingEvent.FAILED)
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
