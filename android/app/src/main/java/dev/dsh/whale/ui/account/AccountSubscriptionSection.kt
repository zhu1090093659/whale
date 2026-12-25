package dev.dsh.whale.ui.account

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.AccountTier
import dev.dsh.whale.account.Entitlement
import dev.dsh.whale.account.billing.AccountBillingEntitlements
import dev.dsh.whale.account.billing.BillingStore
import dev.dsh.whale.account.billing.BillingStrings
import dev.dsh.whale.account.billing.PlanSummary
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun AccountSubscriptionSection(
    accountStore: AccountStore,
    serviceAccountOrigin: String,
    billingStore: BillingStore?,
    activityProvider: () -> Activity?,
    onOpenUrl: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountState by accountStore.state.collectAsState()
    val accountEntitlement by accountStore.entitlement.collectAsState()
    val signedIn = accountState is AccountState.SignedIn

    val products = billingStore?.products?.collectAsState()?.value.orEmpty()
    val isLoadingProducts = billingStore?.isLoadingProducts?.collectAsState()?.value ?: false
    val productsError = billingStore?.productsError?.collectAsState()?.value
    val phase = billingStore?.phase?.collectAsState()?.value ?: BillingStore.Phase.Idle
    val billingEntitlement = billingStore?.entitlement?.collectAsState()?.value
    val entitlementError = billingStore?.entitlementError?.collectAsState()?.value
    val verificationFailure = billingStore?.verificationFailure?.collectAsState()?.value
    val isRestoring = billingStore?.isRestoring?.collectAsState()?.value ?: false

    var actionError by remember { mutableStateOf<String?>(null) }
    var infoNotice by remember { mutableStateOf<String?>(null) }
    var plansExpanded by remember { mutableStateOf(true) }

    fun launchAction(onError: (Throwable) -> Unit = { actionError = resolveAccountError(context, it) }, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }

    fun openExternal(url: String) {
        actionError = null
        val custom = onOpenUrl
        if (custom != null) {
            try {
                custom(url)
            } catch (e: Exception) {
                actionError = resolveAccountError(context, e)
            }
            return
        }
        launchAction {
            try {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                val activity = activityProvider()
                if (activity != null) activity.startActivity(intent)
                else context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ActivityNotFoundException) {
                actionError = context.getString(R.string.account_ui_no_app_for_url_format, url)
            }
        }
    }

    SideEffect {
        val store = billingStore ?: return@SideEffect
        if (signedIn && accountStore.api != null) {
            if (!store.isSignedInForBilling) {
                val entitlements = AccountBillingEntitlements(
                    sessionApiProvider = {
                        val token = accountStore.sessionToken
                        if (token == null) null else accountStore.api?.session(token)
                    },
                )
                val appToken = runCatching { UUID.fromString(accountStore.appAccountToken) }.getOrNull()
                store.attach(entitlements, appToken, entitlements)
            }
        } else if (store.isSignedInForBilling) {
            store.attach(null, null, null)
        }
    }

    DisposableEffect(billingStore, signedIn, scope) {
        val job = scope.launch {
            try {
                if (billingStore != null) {
                    billingStore.loadProducts()
                    if (signedIn) billingStore.syncEntitlement()
                } else if (signedIn) {
                    accountStore.refresh()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                actionError = resolveAccountError(context, e)
            }
        }
        onDispose {
            job.cancel()
        }
    }

    val currentEntitlement = if (billingStore != null) billingEntitlement ?: accountEntitlement else accountEntitlement
    val currentTier = currentEntitlement?.tier ?: AccountTier.FREE
    val trialDays = billingStore?.trialDaysRemaining() ?: currentEntitlement?.trialDaysRemaining(System.currentTimeMillis() / 1_000L)
    val planHeadline = PlanSummary.title(trialDays, currentEntitlement, entitlementError)
    val busyCheckout = phase is BillingStore.Phase.Purchasing || phase is BillingStore.Phase.Verifying || isRestoring
    val phaseFailure = (phase as? BillingStore.Phase.Failed)?.message

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SectionCard {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.account_ui_subscription), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    StatusPill(currentEntitlement?.tier?.let { accountTierDisplayTitle(it) } ?: stringResource(if (signedIn) R.string.account_ui_checking else R.string.account_ui_free), MaterialTheme.colorScheme.primary)
                }
                Text(localizedAccountText(planHeadline) ?: planHeadline, style = MaterialTheme.typography.titleSmall)
                EntitlementFacts(currentEntitlement, trialDays)
                if (isLoadingProducts || isRestoring || phase is BillingStore.Phase.Purchasing || phase is BillingStore.Phase.Verifying) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = {
                            actionError = null
                            launchAction {
                                billingStore?.syncEntitlement()
                                if (signedIn) accountStore.refresh()
                            }
                        },
                        enabled = !busyCheckout && signedIn,
                    ) { Text(stringResource(R.string.account_ui_refresh_plan)) }
                    TextButton(onClick = { plansExpanded = !plansExpanded }) {
                        Text(stringResource(if (plansExpanded) R.string.account_ui_hide_plans else R.string.account_ui_show_plans))
                    }
                }
            }
        }

        if (plansExpanded) {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.account_ui_google_play_plans), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        if (billingStore != null) {
                            TextButton(
                                enabled = !isLoadingProducts,
                                onClick = {
                                    actionError = null
                                    launchAction { billingStore.loadProducts() }
                                },
                            ) { Text(stringResource(R.string.account_ui_reload)) }
                        }
                    }
                    when {
                        billingStore == null -> Text(
                            stringResource(R.string.account_ui_billing_not_attached),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        !signedIn -> Text(
                            stringResource(R.string.account_ui_billing_not_signed_in),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }

                    if (billingStore != null) {
                        for (tier in listOf(AccountTier.PLUS, AccountTier.PRO)) {
                            val product = products.firstOrNull { it.tier == tier }
                            val isCurrent = currentTier == tier
                            val tierBusy = phase is BillingStore.Phase.Purchasing && phase.tier == tier ||
                                phase is BillingStore.Phase.Verifying && phase.tier == tier
                            Column(
                                Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Column(Modifier.weight(1f)) {
                                        Text(product?.displayName ?: stringResource(R.string.account_ui_whale_tier_format, tier.title), style = MaterialTheme.typography.titleSmall)
                                        val detail = when {
                                            product == null && isLoadingProducts -> stringResource(R.string.account_ui_loading_price)
                                            product == null -> stringResource(R.string.account_ui_plan_unavailable_play)
                                            product.trialLine != null && !isCurrent -> stringResource(R.string.account_ui_trial_then_price_format, product.trialLine.orEmpty(), product.priceLine.orEmpty())
                                            else -> product.priceLine
                                        }
                                        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    when {
                                        isCurrent -> StatusPill(stringResource(R.string.account_ui_current), MaterialTheme.colorScheme.primary)
                                        tierBusy -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                        else -> Button(
                                            enabled = product != null && signedIn && !busyCheckout,
                                            onClick = {
                                                actionError = null
                                                infoNotice = null
                                                launchAction(
                                                    onError = { error -> actionError = resolveAccountError(context, error) },
                                                ) {
                                                    try {
                                                        billingStore.purchase(tier)
                                                        if (accountStore.isSignedIn) {
                                                            try { accountStore.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                                                        }
                                                    } catch (e: CancellationException) {
                                                        throw e
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(stringResource(if (product?.trialDays != null) R.string.account_ui_try_free else R.string.account_ui_subscribe))
                                        }
                                    }
                                }
                                if (!product?.summary.isNullOrBlank()) {
                                    Text(product?.summary.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }

                        if (!isLoadingProducts && products.isEmpty()) {
                            OutlinedButton(
                                onClick = {
                                    actionError = null
                                    launchAction { billingStore.loadProducts() }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.account_ui_retry_loading_plans)) }
                        }

                        OutlinedButton(
                            enabled = signedIn && !isRestoring && !busyCheckout,
                            onClick = {
                                actionError = null
                                infoNotice = null
                                launchAction(onError = { e -> actionError = resolveAccountError(context, e) }) {
                                    billingStore.restore()
                                    if (accountStore.isSignedIn) {
                                        try { accountStore.refresh() } catch (e: CancellationException) { throw e } catch (_: Exception) { }
                                    }
                                    infoNotice = context.getString(R.string.account_ui_restore_finished)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (isRestoring) {
                                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Text(stringResource(R.string.account_ui_restore_purchases))
                            }
                        }

                        OutlinedButton(
                            onClick = {
                                if (currentEntitlement?.source?.contains("apple", ignoreCase = true) == true) {
                                    openExternal("https://apps.apple.com/account/subscriptions")
                                } else {
                                    openExternal("https://play.google.com/store/account/subscriptions")
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (currentEntitlement?.source?.contains("apple", ignoreCase = true) == true) {
                                    stringResource(R.string.account_ui_manage_app_store_sub)
                                } else {
                                    stringResource(R.string.account_ui_manage_in_google_play)
                                },
                            )
                        }
                    }

                    BillingPhaseNotice(phase, entitlementError, verificationFailure)
                    val failureToShow = actionError ?: phaseFailure ?: productsError
                    if (failureToShow != null) {
                        InlineNotice(failureToShow, error = true)
                    }
                    if (entitlementError != null && entitlementError != BillingStrings.SERVER_NOT_CONFIRMED) {
                        InlineNotice(stringResource(R.string.account_ui_plan_sync_format, localizedAccountText(entitlementError).orEmpty()), error = true)
                    }
                    if (infoNotice != null && failureToShow == null) {
                        Text(infoNotice.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        stringResource(R.string.account_ui_subscriptions_auto_renew_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        TextButton(onClick = { openExternal(serviceAccountOrigin.trimEnd('/') + "/legal/terms") }) { Text(stringResource(R.string.account_ui_terms)) }
                        TextButton(onClick = { openExternal(serviceAccountOrigin.trimEnd('/') + "/legal/privacy") }) { Text(stringResource(R.string.account_ui_privacy)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun EntitlementFacts(entitlement: Entitlement?, trialDays: Int?) {
    val lines = mutableListOf<String>()
    if (trialDays != null && trialDays > 0) {
        val trialDaysLine = stringResource(if (trialDays == 1) R.string.account_ui_trial_days_left_one else R.string.account_ui_trial_days_left_many, trialDays)
        lines.add(trialDaysLine)
    }
    val expiry = AccountUiLogic.formatEpochSeconds(entitlement?.expiresAtEpochSeconds)
    val trialEnd = AccountUiLogic.formatEpochSeconds(entitlement?.trialEndsAtEpochSeconds)
    if (expiry != null) {
        val expiryLine = stringResource(if (entitlement?.isPaid == true) R.string.account_ui_renews_or_expires_format else R.string.account_ui_ends_format, expiry)
        lines.add(expiryLine)
    }
    if (trialEnd != null && trialDays != null) {
        val trialEndLine = stringResource(R.string.account_ui_trial_ends_format, trialEnd)
        lines.add(trialEndLine)
    }
    val source = entitlement?.source?.takeIf { it.isNotBlank() }?.let { raw ->
        when {
            raw.contains("play", ignoreCase = true) || raw.contains("google", ignoreCase = true) -> "Google Play"
            raw.contains("apple", ignoreCase = true) -> "App Store"
            else -> raw
        }
    }
    if (source != null) {
        val sourceLine = stringResource(R.string.account_ui_billing_provider_format, source)
        lines.add(sourceLine)
    }
    if (lines.isNotEmpty()) {
        Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BillingPhaseNotice(phase: BillingStore.Phase, entitlementError: String?, verificationFailure: String?) {
    when (phase) {
        is BillingStore.Phase.Purchasing -> InlineNotice(
            stringResource(R.string.account_ui_completing_purchase_format, accountTierDisplayTitle(phase.tier)),
            error = false,
            progress = true,
        )
        is BillingStore.Phase.Verifying -> InlineNotice(
            stringResource(R.string.account_ui_confirming_purchase_format, accountTierDisplayTitle(phase.tier)),
            error = false,
            progress = true,
        )
        is BillingStore.Phase.Purchased -> InlineNotice(
            stringResource(R.string.account_ui_purchase_confirmed_format, accountTierDisplayTitle(phase.tier)),
            error = false,
        )
        is BillingStore.Phase.Pending -> {
            if (entitlementError == BillingStrings.SERVER_NOT_CONFIRMED) {
                InlineNotice(BillingStrings.SERVER_NOT_CONFIRMED, error = true)
            } else {
                InlineNotice(
                    stringResource(R.string.account_ui_payment_pending_format, accountTierDisplayTitle(phase.tier)),
                    error = false,
                )
            }
        }
        is BillingStore.Phase.Cancelled -> InlineNotice(
            stringResource(R.string.account_ui_checkout_cancelled_format, accountTierDisplayTitle(phase.tier)),
            error = false,
        )
        is BillingStore.Phase.Failed, BillingStore.Phase.Idle -> Unit
    }
    if (verificationFailure != null) {
        InlineNotice(
            stringResource(R.string.account_ui_verification_failed_format, localizedAccountText(verificationFailure).orEmpty()),
            error = true,
        )
    }
}

@Composable
internal fun InlineNotice(
    text: String,
    error: Boolean,
    progress: Boolean = false,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    val background = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
    val foreground = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer
    androidx.compose.material3.Surface(
        modifier = modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = background,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (progress) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = foreground)
            Text(localizedAccountText(text) ?: text, modifier = Modifier.weight(1f), color = foreground, style = MaterialTheme.typography.bodySmall)
            if (onDismiss != null) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.account_ui_dismiss)) }
            }
        }
    }
}
