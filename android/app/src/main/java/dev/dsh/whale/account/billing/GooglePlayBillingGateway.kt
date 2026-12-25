package dev.dsh.whale.account.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.AcknowledgePurchaseResponseListener
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.ProductDetailsResponseListener
import com.android.billingclient.api.ProductDetailsResult
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesResponseListener
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import java.time.Period
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.dsh.whale.account.AccountTier

/**
 * Google Play Billing implementation of BillingGateway.
 * Requires lead to add dependency: implementation("com.android.billingclient:billing:7.1.1")
 * (PBL 7.x API: PendingPurchasesParams and ProductDetailsResult). Never grants local entitlement:
 * BillingStore verifies entitlement with the account server before publishing Paid/Purchased.
 */
class GooglePlayBillingGateway(
    context: Context,
    private val catalog: BillingCatalog = BillingCatalog.DEFAULT,
    private val activityProvider: () -> Activity?,
) : BillingGateway {
    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val productCache = HashMap<String, ProductDetails>()
    private val updates = MutableSharedFlow<PurchaseOutcome>(extraBufferCapacity = 32)
    private val purchaseMutex = Mutex()
    private val activeCheckout = AtomicReference<PendingCheckout?>(null)
    private val connectMutex = Mutex()

    private inner class PendingCheckout(
        val productId: String,
        val continuation: CancellableContinuation<PurchaseOutcome>,
        val done: AtomicBoolean = AtomicBoolean(false),
    )

    private val purchasesListener = object : PurchasesUpdatedListener {
        override fun onPurchasesUpdated(billingResult: BillingResult, purchases: List<Purchase>?) {
            handlePurchasesUpdated(billingResult, purchases.orEmpty())
        }
    }

    private val billingClient: BillingClient = BillingClient.newBuilder(appContext)
        .setListener(purchasesListener)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder().enableOneTimeProducts().build(),
        )
        .build()

    override fun transactionUpdates(): Flow<PurchaseOutcome> = updates.asSharedFlow()

    override suspend fun loadProducts(): List<BillingProduct> {
        ensureConnected()
        val details = queryProductDetails(catalog.productIds)
        synchronized(lock) {
            details.forEach { productCache[it.productId] = it }
        }
        return details.mapNotNull { flatten(it) }
            .sortedBy { it.tier.rank }
    }

    override suspend fun purchase(productId: String, appAccountToken: UUID?): PurchaseOutcome = purchaseMutex.withLock {
        ensureConnected()
        var details = synchronized(lock) { productCache[productId] }
        if (details == null) {
            val fetched = queryProductDetails(listOf(productId))
            synchronized(lock) { fetched.forEach { productCache[it.productId] = it } }
            details = fetched.firstOrNull { it.productId == productId }
        }
        val productDetails = details ?: throw BillingException.ProductUnavailable(productId)
        val offer = selectOffer(productDetails) ?: throw BillingException.ProductUnavailable(productId)
        val activity = activityProvider()?.takeIf { !it.isFinishing && !it.isDestroyed }
            ?: throw BillingException.PlayUnavailable("no foreground activity for checkout")

        val productDetailsParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(productDetails)
            .setOfferToken(offer.offerToken)
            .build()
        val flowBuilder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productDetailsParams))
        if (appAccountToken != null) flowBuilder.setObfuscatedAccountId(appAccountToken.toString())

        suspendCancellableCoroutine { cont ->
            val pending = PendingCheckout(productId, cont)
            if (!activeCheckout.compareAndSet(null, pending)) {
                cont.resumeWith(Result.failure(BillingException.PlayUnavailable("another checkout is already running")))
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation {
                if (pending.done.compareAndSet(false, true)) activeCheckout.compareAndSet(pending, null)
            }
            val launchResult = billingClient.launchBillingFlow(activity, flowBuilder.build())
            if (launchResult.responseCode != BillingClient.BillingResponseCode.OK) {
                activeCheckout.compareAndSet(pending, null)
                if (pending.done.compareAndSet(false, true)) {
                    if (launchResult.responseCode == BillingClient.BillingResponseCode.USER_CANCELED) {
                        cont.resumeWith(Result.success(PurchaseOutcome.UserCancelled))
                    } else {
                        cont.resumeWith(Result.failure(BillingException.PlayUnavailable("launch code " + launchResult.responseCode)))
                    }
                }
            }
        }
    }

    override suspend fun sync() {
        ensureConnected()
        queryPurchases(BillingClient.ProductType.SUBS)
    }

    override suspend fun currentEntitlementPurchases(): List<StorePurchase> {
        ensureConnected()
        val purchases = queryPurchases(BillingClient.ProductType.SUBS)
        return purchases.filter { it.purchaseState == Purchase.PURCHASE_STATE_PURCHASED }.map { p ->
            StorePurchase(
                productIds = p.products.toList(),
                purchaseToken = p.purchaseToken,
                purchaseState = mapPurchaseState(p.purchaseState),
                orderId = p.orderId,
                isAcknowledged = p.isAcknowledged,
                originalJson = p.originalJson,
            )
        }
    }

    override suspend fun acknowledgePurchase(purchaseToken: String): Boolean {
        if (purchaseToken.isBlank()) return false
        ensureConnected()
        return suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            cont.invokeOnCancellation { completed.set(true) }
            billingClient.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchaseToken).build(),
                AcknowledgePurchaseResponseListener { result ->
                    if (completed.compareAndSet(false, true)) {
                        cont.resumeWith(Result.success(result.responseCode == BillingClient.BillingResponseCode.OK))
                    }
                },
            )
        }
    }

    private suspend fun ensureConnected() = connectMutex.withLock {
        if (billingClient.isReady) return@withLock
        suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            cont.invokeOnCancellation { completed.set(true) }
            billingClient.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(billingResult: BillingResult) {
                    if (!completed.compareAndSet(false, true)) return
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        cont.resumeWith(Result.success(Unit))
                    } else {
                        cont.resumeWith(Result.failure(BillingException.PlayUnavailable("setup code " + billingResult.responseCode)))
                    }
                }

                override fun onBillingServiceDisconnected() {
                    if (!completed.compareAndSet(false, true)) return
                    cont.resumeWith(Result.failure(BillingException.PlayUnavailable("billing service disconnected")))
                }
            })
        }
    }

    private suspend fun queryProductDetails(productIds: List<String>): List<ProductDetails> {
        if (productIds.isEmpty()) return emptyList()
        return suspendCancellableCoroutine { cont ->
            val completed = AtomicBoolean(false)
            cont.invokeOnCancellation { completed.set(true) }
            val params = QueryProductDetailsParams.newBuilder()
                .setProductList(
                    productIds.map { id ->
                        QueryProductDetailsParams.Product.newBuilder()
                            .setProductId(id)
                            .setProductType(BillingClient.ProductType.SUBS)
                            .build()
                    },
                )
                .build()
            billingClient.queryProductDetailsAsync(
                params,
                object : ProductDetailsResponseListener {
                    override fun onProductDetailsResponse(
                        billingResult: BillingResult,
                        productDetailsResult: ProductDetailsResult,
                    ) {
                        if (!completed.compareAndSet(false, true)) return
                        if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                            cont.resumeWith(Result.success(productDetailsResult.productDetailsList.orEmpty()))
                        } else {
                            cont.resumeWith(Result.failure(BillingException.PlayUnavailable("query products code " + billingResult.responseCode)))
                        }
                    }
                },
            )
        }
    }

    private suspend fun queryPurchases(productType: String): List<Purchase> = suspendCancellableCoroutine { cont ->
        val completed = AtomicBoolean(false)
        cont.invokeOnCancellation { completed.set(true) }
        billingClient.queryPurchasesAsync(
            QueryPurchasesParams.newBuilder().setProductType(productType).build(),
            PurchasesResponseListener { billingResult, purchases ->
                if (completed.compareAndSet(false, true)) {
                    if (billingResult.responseCode == BillingClient.BillingResponseCode.OK) {
                        cont.resumeWith(Result.success(purchases.orEmpty()))
                    } else {
                        cont.resumeWith(Result.failure(BillingException.PlayUnavailable("query purchases code " + billingResult.responseCode)))
                    }
                }
            },
        )
    }

    /**
     * Routes Play callbacks so a checkout's purchase is handled ONCE by its continuation only (never
     * duplicated onto updates which would double verify/ack in BillingStore), while external updates
     * with no active checkout (or unrelated products during a checkout) always reach updates.
     */
    private fun handlePurchasesUpdated(result: BillingResult, purchases: List<Purchase>) {
        val pending = activeCheckout.get()
        when (result.responseCode) {
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                if (pending != null && activeCheckout.compareAndSet(pending, null)) {
                    if (pending.done.compareAndSet(false, true)) {
                        pending.continuation.resumeWith(Result.success(PurchaseOutcome.UserCancelled))
                    }
                } else {
                    updates.tryEmit(PurchaseOutcome.UserCancelled)
                }
            }
            BillingClient.BillingResponseCode.OK -> {
                if (purchases.isEmpty()) {
                    if (pending != null && activeCheckout.compareAndSet(pending, null)) {
                        if (pending.done.compareAndSet(false, true)) {
                            pending.continuation.resumeWith(Result.success(PurchaseOutcome.Pending))
                        }
                    }
                    return
                }
                if (pending == null) {
                    for (external in purchases) updates.tryEmit(toOutcome(external))
                    return
                }
                val externalOnly = purchases.filter { !it.products.contains(pending.productId) }.toMutableList()
                val matched = purchases.filter { it.products.contains(pending.productId) }
                if (matched.isNotEmpty() && activeCheckout.compareAndSet(pending, null)) {
                    if (pending.done.compareAndSet(false, true)) {
                        pending.continuation.resumeWith(Result.success(toOutcome(matched.first())))
                        externalOnly.addAll(matched.drop(1))
                    } else {
                        externalOnly.addAll(matched)
                    }
                } else if (matched.isNotEmpty()) {
                    externalOnly.addAll(matched)
                }
                for (external in externalOnly) updates.tryEmit(toOutcome(external))
            }
            else -> {
                if (pending != null && activeCheckout.compareAndSet(pending, null)) {
                    if (pending.done.compareAndSet(false, true)) {
                        pending.continuation.resumeWith(Result.failure(BillingException.PlayUnavailable("purchase code " + result.responseCode)))
                    }
                }
            }
        }
    }

    private fun toOutcome(purchase: Purchase): PurchaseOutcome = when (purchase.purchaseState) {
        Purchase.PURCHASE_STATE_PURCHASED -> PurchaseOutcome.Success(
            productId = purchase.products.firstOrNull { catalog.tierFor(it) != null } ?: purchase.products.firstOrNull().orEmpty(),
            orderId = purchase.orderId,
            purchaseToken = purchase.purchaseToken,
            originalJson = purchase.originalJson,
        )
        Purchase.PURCHASE_STATE_PENDING -> PurchaseOutcome.Pending
        else -> PurchaseOutcome.Unverified(purchase.products.firstOrNull(), "purchase state is not purchased")
    }

    private fun mapPurchaseState(state: Int): StorePurchaseState = when (state) {
        Purchase.PURCHASE_STATE_PURCHASED -> StorePurchaseState.PURCHASED
        Purchase.PURCHASE_STATE_PENDING -> StorePurchaseState.PENDING
        else -> StorePurchaseState.UNKNOWN
    }

    private fun selectOffer(details: ProductDetails): ProductDetails.SubscriptionOfferDetails? {
        val offers = details.subscriptionOfferDetails.orEmpty()
        return offers.firstOrNull { offer ->
            offer.pricingPhases.pricingPhaseList.any { phase ->
                phase.recurrenceMode == ProductDetails.RecurrenceMode.INFINITE_RECURRING
            }
        } ?: offers.firstOrNull()
    }

    private fun flatten(details: ProductDetails): BillingProduct? {
        val tier = catalog.tierFor(details.productId) ?: return null
        val offer = selectOffer(details)
        val phases = offer?.pricingPhases?.pricingPhaseList.orEmpty()
        val basePhase = phases.lastOrNull { it.priceAmountMicros > 0L } ?: phases.firstOrNull()
        val trialDays = phases.firstOrNull { it.priceAmountMicros == 0L }?.let { phase ->
            isoPeriodDays(phase.billingPeriod)
        }
        return BillingProduct(
            id = details.productId,
            tier = tier,
            displayName = details.name.ifBlank { tier.title },
            displayPrice = basePhase?.formattedPrice.orEmpty(),
            summary = details.description,
            trialDays = trialDays,
        )
    }

    private fun isoPeriodDays(value: String): Int? = runCatching {
        val period = Period.parse(value)
        val days = period.days + period.months * 30 + period.years * 365
        if (days > 0) days else null
    }.getOrNull()
}
