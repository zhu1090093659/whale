package dev.dsh.whale.account.billing

import kotlinx.coroutines.CancellationException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import dev.dsh.whale.account.AccountApiException
import dev.dsh.whale.account.AccountAPI
import dev.dsh.whale.account.AccountStrings
import dev.dsh.whale.account.AccountTier
import dev.dsh.whale.account.AccountUser
import dev.dsh.whale.account.Entitlement
import dev.dsh.whale.core.EventLog

object BillingStrings {
    const val KEY_PRODUCT_UNAVAILABLE = "billing_product_unavailable"
    const val PRODUCT_UNAVAILABLE = "This plan isn't available on Google Play"
    const val KEY_UNVERIFIED = "billing_unverified"
    const val UNVERIFIED = "Google Play couldn't verify this purchase"
    const val KEY_NOT_SIGNED_IN = "billing_not_signed_in"
    const val NOT_SIGNED_IN = "Subscriptions need a signed-in account. Sign in, then subscribe."
    const val KEY_PLAY_UNAVAILABLE = "billing_play_unavailable"
    const val PLAY_UNAVAILABLE = "Google Play Billing is unavailable on this device. Check that Google Play is signed in, then try again."
    const val KEY_SERVER = "billing_server"
    const val SERVER = "The subscription couldn't be confirmed with your account server. Try again."
    const val KEY_SERVER_NOT_CONFIRMED = "billing_server_not_confirmed"
    const val SERVER_NOT_CONFIRMED = "Google Play processed the purchase, but your account server hasn't confirmed the plan yet. Restore purchases or try again shortly."
    const val KEY_LOADING_PRODUCTS = "billing_loading_products_failed"
    const val LOADING_PRODUCTS_FAILED = "Subscription plans couldn't be loaded from Google Play. Check your connection and try again."

    val all: Map<String, String> = mapOf(
        KEY_PRODUCT_UNAVAILABLE to PRODUCT_UNAVAILABLE,
        KEY_UNVERIFIED to UNVERIFIED,
        KEY_NOT_SIGNED_IN to NOT_SIGNED_IN,
        KEY_PLAY_UNAVAILABLE to PLAY_UNAVAILABLE,
        KEY_SERVER to SERVER,
        KEY_SERVER_NOT_CONFIRMED to SERVER_NOT_CONFIRMED,
        KEY_LOADING_PRODUCTS to LOADING_PRODUCTS_FAILED,
    )
}

sealed class BillingException(
    override val stringKey: String,
    override val userMessage: String,
) : Exception(userMessage), dev.dsh.whale.account.UserFacingError {
    data class ProductUnavailable(val planName: String) : BillingException(BillingStrings.KEY_PRODUCT_UNAVAILABLE, BillingStrings.PRODUCT_UNAVAILABLE)
    data class Unverified(val reason: String) : BillingException(BillingStrings.KEY_UNVERIFIED, BillingStrings.UNVERIFIED)
    data object NotSignedIn : BillingException(BillingStrings.KEY_NOT_SIGNED_IN, BillingStrings.NOT_SIGNED_IN)
    data class PlayUnavailable(val detail: String) : BillingException(BillingStrings.KEY_PLAY_UNAVAILABLE, BillingStrings.PLAY_UNAVAILABLE)
    data class Server(val detail: String) : BillingException(BillingStrings.KEY_SERVER, BillingStrings.SERVER)
    data class Network(val detail: String) : BillingException(BillingStrings.KEY_SERVER, AccountStrings.ERROR_UNREACHABLE)
}

enum class StorePurchaseState { PURCHASED, PENDING, UNKNOWN }

data class StorePurchase(
    val productIds: List<String>,
    val purchaseToken: String,
    val purchaseState: StorePurchaseState,
    val orderId: String? = null,
    val isAcknowledged: Boolean = false,
    val originalJson: String = "",
) {
    override fun toString(): String =
        "StorePurchase(productIds=" + productIds + ", purchaseToken=<redacted>, state=" + purchaseState + ")"
}

class BillingCatalog(
    val plusProductId: String = "dev.dsh.Whale.plus.monthly",
    val proProductId: String = "dev.dsh.Whale.pro.monthly",
) {
    val productIds: List<String> get() = listOf(plusProductId, proProductId).distinct()

    fun productIdFor(tier: AccountTier): String? = when (tier) {
        AccountTier.FREE -> null
        AccountTier.PLUS -> plusProductId
        AccountTier.PRO -> proProductId
    }

    fun tierFor(productId: String?): AccountTier? = when (productId) {
        plusProductId -> AccountTier.PLUS
        proProductId -> AccountTier.PRO
        else -> null
    }

    companion object {
        val DEFAULT = BillingCatalog()
    }
}

data class BillingProduct(
    val id: String,
    val tier: AccountTier,
    val displayName: String,
    val displayPrice: String,
    val summary: String,
    val trialDays: Int? = null,
) {
    val priceLine: String get() = displayPrice + "/month"
    val trialLine: String? get() = trialDays?.let { it.toString() + "-day free trial" }
}

sealed interface PurchaseOutcome {
    data class Success(
        val productId: String,
        val orderId: String? = null,
        val purchaseToken: String? = null,
        val originalJson: String? = null,
    ) : PurchaseOutcome {
        override fun toString(): String = "PurchaseOutcome.Success(productId=" + productId + ", purchaseToken=<redacted>)"
    }

    data object UserCancelled : PurchaseOutcome
    data object Pending : PurchaseOutcome
    data class Unverified(val productId: String?, val reason: String) : PurchaseOutcome
}

/** Store billing seam isolating Google Play BillingClient from subscription state logic. */
interface BillingGateway {
    suspend fun loadProducts(): List<BillingProduct>
    suspend fun purchase(productId: String, appAccountToken: UUID?): PurchaseOutcome
    suspend fun sync()
    suspend fun currentEntitlementPurchases(): List<StorePurchase>
    fun transactionUpdates(): Flow<PurchaseOutcome>
    suspend fun acknowledgePurchase(purchaseToken: String): Boolean
}

fun interface BillingEntitlementSource {
    suspend fun fetchEntitlement(): Entitlement
}

fun interface PlayPurchaseVerifier {
    suspend fun verifyPurchase(productId: String, purchaseToken: String): Entitlement
}

/**
 * Default entitlement source reads only the account server's /v1/me.
 * Play purchase-token verification is used ONLY when the backend exposes a real path via playSyncPath;
 * until then we never POST Play tokens to the App Store route and never invent a route.
 */
class AccountBillingEntitlements(
    private val sessionApiProvider: suspend () -> AccountAPI?,
    private val playSyncPath: String? = null,
) : BillingEntitlementSource, PlayPurchaseVerifier {
    override suspend fun fetchEntitlement(): Entitlement {
        val api = sessionApiProvider() ?: throw BillingException.NotSignedIn
        return try {
            api.me().entitlement
        } catch (e: AccountApiException) {
            throw e
        }
    }

    override suspend fun verifyPurchase(productId: String, purchaseToken: String): Entitlement {
        val path = playSyncPath ?: return fetchEntitlement()
        val api = sessionApiProvider() ?: throw BillingException.NotSignedIn
        return api.syncPlayPurchase(path, productId, purchaseToken)
    }
}

object PlanSummary {
    fun title(trialDaysRemaining: Int?, entitlement: Entitlement?, error: String?): String {
        if (trialDaysRemaining != null) {
            if (trialDaysRemaining == 0) return "Your free trial has ended"
            return "Free trial, " + trialDaysRemaining + (if (trialDaysRemaining == 1) " day" else " days") + " left"
        }
        if (entitlement?.expiresAtEpochSeconds != null) {
            val date = java.time.Instant.ofEpochSecond(entitlement.expiresAtEpochSeconds).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            return "Renews " + date.toString()
        }
        if (entitlement != null && entitlement.isPaid) return entitlement.tier.title + ", no renewal date"
        if (entitlement == null && error != null) return "Couldn't load your plan"
        return "No active subscription"
    }
}

class BillingStore(
    private val gateway: BillingGateway,
    private val catalog: BillingCatalog = BillingCatalog.DEFAULT,
    entitlements: BillingEntitlementSource? = null,
    purchaseVerifier: PlayPurchaseVerifier? = null,
    initialAppAccountToken: UUID? = null,
    private val log: EventLog? = null,
    private val onEntitlement: ((Entitlement?) -> Unit)? = null,
) {
    sealed interface Phase {
        data object Idle : Phase
        data class Purchasing(val tier: AccountTier) : Phase
        data class Verifying(val tier: AccountTier) : Phase
        data class Purchased(val tier: AccountTier) : Phase
        data class Pending(val tier: AccountTier) : Phase
        data class Cancelled(val tier: AccountTier) : Phase
        data class Failed(val message: String) : Phase
    }

    private val _products = MutableStateFlow<List<BillingProduct>>(emptyList())
    val products: StateFlow<List<BillingProduct>> = _products

    private val _isLoadingProducts = MutableStateFlow(false)
    val isLoadingProducts: StateFlow<Boolean> = _isLoadingProducts

    private val _productsError = MutableStateFlow<String?>(null)
    val productsError: StateFlow<String?> = _productsError

    private val _phase = MutableStateFlow<Phase>(Phase.Idle)
    val phase: StateFlow<Phase> = _phase

    private val _entitlement = MutableStateFlow<Entitlement?>(null)
    val entitlement: StateFlow<Entitlement?> = _entitlement

    private val _entitlementError = MutableStateFlow<String?>(null)
    val entitlementError: StateFlow<String?> = _entitlementError

    private val _verificationFailure = MutableStateFlow<String?>(null)
    val verificationFailure: StateFlow<String?> = _verificationFailure

    private val _isRestoring = MutableStateFlow(false)
    val isRestoring: StateFlow<Boolean> = _isRestoring

    private val loadingProductsFlag = AtomicBoolean(false)
    private val restoringFlag = AtomicBoolean(false)
    private val actionMutex = Mutex()

    @Volatile
    private var entitlements: BillingEntitlementSource? = entitlements

    @Volatile
    private var purchaseVerifier: PlayPurchaseVerifier? = purchaseVerifier

    @Volatile
    private var appAccountToken: UUID? = claimable(initialAppAccountToken)

    private var observerJob: Job? = null

    val tier: AccountTier get() = _entitlement.value?.tier ?: AccountTier.FREE
    val isSignedInForBilling: Boolean get() = entitlements != null

    fun attach(
        entitlements: BillingEntitlementSource?,
        appAccountToken: UUID?,
        purchaseVerifier: PlayPurchaseVerifier? = null,
    ) {
        this.entitlements = entitlements
        this.purchaseVerifier = purchaseVerifier
        this.appAccountToken = claimable(appAccountToken)
        if (entitlements == null) {
            _entitlement.value = null
            _entitlementError.value = null
            onEntitlement?.invoke(null)
        }
    }

    fun trialDaysRemaining(nowEpochSeconds: Long = System.currentTimeMillis() / 1000L): Int? =
        _entitlement.value?.trialDaysRemaining(nowEpochSeconds)

    fun product(forTier: AccountTier): BillingProduct? = _products.value.firstOrNull { it.tier == forTier }

    fun isPurchasing(tier: AccountTier): Boolean = _phase.value == Phase.Purchasing(tier)

    suspend fun loadProducts() {
        if (!loadingProductsFlag.compareAndSet(false, true)) return
        _isLoadingProducts.value = true
        _productsError.value = null
        try {
            val loaded = gateway.loadProducts().filter { it.tier != AccountTier.FREE }
            _products.value = loaded
            log?.write("BILLING", "loaded " + loaded.size + " Google Play subscription product(s)")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _products.value = emptyList()
            val message = when (e) {
                is BillingException -> e.userMessage
                is AccountApiException -> e.userMessage
                else -> BillingStrings.LOADING_PRODUCTS_FAILED
            }
            _productsError.value = message
            log?.write("BILLING", "product load failed: " + e.javaClass.simpleName)
        } finally {
            _isLoadingProducts.value = false
            loadingProductsFlag.set(false)
        }
    }

    suspend fun purchase(tier: AccountTier) {
        actionMutex.withLock {
            val productId = catalog.productIdFor(tier) ?: throw BillingException.ProductUnavailable(tier.title)
            val token = claimable(appAccountToken) ?: throw BillingException.NotSignedIn
            _phase.value = Phase.Purchasing(tier)
            val outcome = try {
                gateway.purchase(productId, token)
            } catch (e: kotlinx.coroutines.CancellationException) {
                _phase.value = Phase.Idle
                throw e
            } catch (e: Exception) {
                val msg = (e as? BillingException)?.userMessage ?: BillingStrings.PLAY_UNAVAILABLE
                _phase.value = Phase.Failed(msg)
                log?.write("BILLING", "purchase failed for productId=" + productId + ": " + e.javaClass.simpleName)
                throw e
            }
            apply(outcome, tier, productId)
        }
    }

    suspend fun restore() {
        if (!restoringFlag.compareAndSet(false, true)) return
        _isRestoring.value = true
        _entitlementError.value = null
        try {
            gateway.sync()
            val active = gateway.currentEntitlementPurchases()
            for (purchase in active) {
                if (purchase.purchaseState != StorePurchaseState.PURCHASED) continue
                val productId = purchase.productIds.firstOrNull { catalog.tierFor(it) != null } ?: continue
                val serverEntitlement = try {
                    verifyOnServer(productId, purchase.purchaseToken)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log?.write("BILLING", "restore purchase verification failed: " + e.javaClass.simpleName)
                    continue
                }
                publishEntitlement(serverEntitlement)
                acknowledgeIfNeeded(purchase.purchaseToken)
            }
            syncEntitlement()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _entitlementError.value = (e as? BillingException)?.userMessage ?: BillingStrings.PLAY_UNAVAILABLE
            log?.write("BILLING", "restore failed: " + e.javaClass.simpleName)
            throw e
        } finally {
            _isRestoring.value = false
            restoringFlag.set(false)
        }
    }

    suspend fun syncEntitlement() {
        val source = entitlements
        if (source == null) {
            _entitlement.value = null
            _entitlementError.value = BillingStrings.NOT_SIGNED_IN
            onEntitlement?.invoke(null)
            return
        }
        try {
            val fetched = source.fetchEntitlement()
            publishEntitlement(fetched)
        } catch (e: AccountApiException.Unauthorized) {
            _entitlement.value = null
            _entitlementError.value = BillingStrings.NOT_SIGNED_IN
            onEntitlement?.invoke(null)
        } catch (e: AccountApiException.MissingSession) {
            _entitlement.value = null
            _entitlementError.value = BillingStrings.NOT_SIGNED_IN
            onEntitlement?.invoke(null)
        } catch (e: BillingException.NotSignedIn) {
            _entitlement.value = null
            _entitlementError.value = BillingStrings.NOT_SIGNED_IN
            onEntitlement?.invoke(null)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            _entitlementError.value = when (e) {
                is AccountApiException -> e.userMessage
                is BillingException -> e.userMessage
                else -> BillingStrings.SERVER
            }
            log?.write("BILLING", "entitlement sync failed: " + e.javaClass.simpleName)
        }
    }

    fun startTransactionObserver(scope: kotlinx.coroutines.CoroutineScope) {
        if (observerJob?.isActive == true) return
        observerJob = scope.launch {
            gateway.transactionUpdates().collect { outcome ->
                observeUpdate(outcome)
            }
        }
    }

    fun stopTransactionObserver() {
        observerJob?.cancel()
        observerJob = null
    }

    private suspend fun apply(outcome: PurchaseOutcome, requested: AccountTier, requestedProductId: String) {
        when (outcome) {
            is PurchaseOutcome.Success -> {
                _phase.value = Phase.Verifying(requested)
                try {
                    val verified = verifyOnServer(requestedProductId, outcome.purchaseToken)
                    publishEntitlement(verified)
                    if (outcome.purchaseToken != null && verified.tier >= requested && verified.isPaid) {
                        acknowledgeIfNeeded(outcome.purchaseToken)
                    }
                    if (verified.tier >= requested && verified.isPaid) {
                        _phase.value = Phase.Purchased(verified.tier)
                    } else {
                        _entitlementError.value = BillingStrings.SERVER_NOT_CONFIRMED
                        _phase.value = Phase.Pending(requested)
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    _phase.value = Phase.Idle
                    throw e
                } catch (e: Exception) {
                    val msg = when (e) {
                        is AccountApiException -> e.userMessage
                        is BillingException -> e.userMessage
                        else -> BillingStrings.SERVER
                    }
                    _entitlementError.value = msg
                    _phase.value = Phase.Failed(msg)
                    log?.write("BILLING", "server verification of purchase failed: " + e.javaClass.simpleName)
                    throw if (e is BillingException) e else BillingException.Server(msg)
                }
            }
            PurchaseOutcome.UserCancelled -> _phase.value = Phase.Cancelled(requested)
            PurchaseOutcome.Pending -> _phase.value = Phase.Pending(requested)
            is PurchaseOutcome.Unverified -> {
                _verificationFailure.value = outcome.reason
                val failure = BillingException.Unverified(outcome.reason)
                _phase.value = Phase.Failed(failure.userMessage)
                log?.write("BILLING", "purchase verification failed")
                throw failure
            }
        }
    }

    private suspend fun observeUpdate(outcome: PurchaseOutcome) {
        when (outcome) {
            is PurchaseOutcome.Success -> {
                val tier = catalog.tierFor(outcome.productId) ?: return
                try {
                    val verified = verifyOnServer(outcome.productId, outcome.purchaseToken)
                    publishEntitlement(verified)
                    if (outcome.purchaseToken != null && verified.tier >= tier && verified.isPaid) {
                        acknowledgeIfNeeded(outcome.purchaseToken)
                    }
                    if (verified.tier >= tier && verified.isPaid) _phase.value = Phase.Purchased(verified.tier)
                    else _phase.value = Phase.Pending(tier)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _entitlementError.value = (e as? AccountApiException)?.userMessage ?: BillingStrings.SERVER
                    log?.write("BILLING", "transaction update entitlement sync failed")
                }
            }
            is PurchaseOutcome.Unverified -> _verificationFailure.value = outcome.reason
            PurchaseOutcome.UserCancelled, PurchaseOutcome.Pending -> Unit
        }
    }

    private suspend fun verifyOnServer(productId: String, purchaseToken: String?): Entitlement {
        val verifier = purchaseVerifier
        if (verifier != null && !purchaseToken.isNullOrBlank()) {
            return verifier.verifyPurchase(productId, purchaseToken)
        }
        val source = entitlements ?: throw BillingException.NotSignedIn
        return source.fetchEntitlement()
    }

    private suspend fun acknowledgeIfNeeded(purchaseToken: String) {
        try {
            val ok = gateway.acknowledgePurchase(purchaseToken)
            log?.write("BILLING", "purchase acknowledgement result=" + ok)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log?.write("BILLING", "purchase acknowledgement failed: " + e.javaClass.simpleName)
        }
    }

    private fun publishEntitlement(value: Entitlement) {
        _entitlement.value = value
        _entitlementError.value = null
        onEntitlement?.invoke(value)
    }

    private companion object {
        fun claimable(token: UUID?): UUID? {
            if (token == null) return null
            if (token.toString() == AccountUser.UNCLAIMED_APP_ACCOUNT_TOKEN) return null
            return token
        }
    }
}
