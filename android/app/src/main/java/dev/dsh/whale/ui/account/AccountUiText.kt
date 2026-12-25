package dev.dsh.whale.ui.account

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountStrings
import dev.dsh.whale.account.AccountTier
import dev.dsh.whale.account.OAuthStrings
import dev.dsh.whale.account.ServiceAddressException
import dev.dsh.whale.account.VaultStrings
import dev.dsh.whale.account.billing.BillingStrings

/**
 * Display-time localization for domain-published English error/notice copy. Domain objects
 * (AccountStrings, BillingStrings, VaultStrings, OAuthStrings) and pure JVM helpers keep their
 * English strings and unit-test semantics; Compose surfaces resolve matching copy via resources.
 */
private val accountDomainTextResources: Map<String, Int> = mapOf(
    AccountStrings.ERROR_UNAUTHORIZED to R.string.account_ui_err_unauthorized,
    AccountStrings.ERROR_SUSPENDED to R.string.account_ui_err_suspended,
    AccountStrings.ERROR_MISSING_SESSION to R.string.account_ui_err_missing_session,
    AccountStrings.ERROR_SERVICE_NOT_CONFIGURED to R.string.account_ui_err_service_not_configured,
    AccountStrings.ERROR_GITHUB_REJECTED to R.string.account_ui_err_github_rejected,
    AccountStrings.ERROR_NOT_CONFIGURED to R.string.account_ui_err_not_configured,
    AccountStrings.ERROR_IDENTITY_TAKEN to R.string.account_ui_err_identity_taken,
    AccountStrings.ERROR_PROVIDER_ALREADY_LINKED to R.string.account_ui_err_provider_already_linked,
    AccountStrings.ERROR_LAST_IDENTITY to R.string.account_ui_err_last_identity,
    AccountStrings.ERROR_LINK_REQUIRED to R.string.account_ui_err_link_required,
    AccountStrings.ERROR_RATE_LIMITED to R.string.account_ui_err_rate_limited,
    AccountStrings.ERROR_NOT_FOUND to R.string.account_ui_err_not_found,
    AccountStrings.ERROR_TIER_REQUIRED to R.string.account_ui_err_tier_required,
    AccountStrings.ERROR_VAULT_LIMIT to R.string.account_ui_err_vault_limit,
    AccountStrings.ERROR_PAYLOAD_TOO_LARGE to R.string.account_ui_err_payload_too_large,
    AccountStrings.ERROR_HTTP to R.string.account_ui_err_http,
    AccountStrings.ERROR_UNREACHABLE to R.string.account_ui_err_unreachable,
    AccountStrings.ERROR_TRANSPORT to R.string.account_ui_err_transport,
    AccountStrings.ERROR_TLS_REJECTED to R.string.account_ui_err_tls_rejected,
    AccountStrings.ERROR_MALFORMED to R.string.account_ui_err_malformed,
    AccountStrings.NOTICE_SESSION_ENDED to R.string.account_ui_notice_session_ended,
    AccountStrings.NOTICE_SERVICE_CHANGED to R.string.account_ui_notice_service_changed,
    AccountStrings.ERROR_HOST_QUOTA to R.string.account_ui_err_host_quota,

    OAuthStrings.GH_CANCELLED to R.string.account_ui_oauth_gh_cancelled,
    OAuthStrings.GH_NOT_SET_UP to R.string.account_ui_oauth_gh_not_set_up,
    OAuthStrings.GH_STATE_MISMATCH to R.string.account_ui_oauth_state_mismatch,
    OAuthStrings.GH_NO_CODE to R.string.account_ui_oauth_gh_no_code,
    OAuthStrings.GH_UNAVAILABLE to R.string.account_ui_oauth_gh_unavailable,
    OAuthStrings.GH_SERVER to R.string.account_ui_oauth_gh_server,
    OAuthStrings.APPLE_CANCELLED to R.string.account_ui_oauth_apple_cancelled,
    OAuthStrings.APPLE_DENIED to R.string.account_ui_oauth_apple_denied,
    OAuthStrings.APPLE_NOT_SET_UP to R.string.account_ui_oauth_apple_not_set_up,
    OAuthStrings.APPLE_MISSING_ID_TOKEN to R.string.account_ui_oauth_apple_missing_id_token,
    OAuthStrings.APPLE_UNAVAILABLE to R.string.account_ui_oauth_apple_unavailable,

    BillingStrings.PRODUCT_UNAVAILABLE to R.string.account_ui_billing_product_unavailable,
    BillingStrings.UNVERIFIED to R.string.account_ui_billing_unverified,
    BillingStrings.NOT_SIGNED_IN to R.string.account_ui_billing_not_signed_in,
    BillingStrings.PLAY_UNAVAILABLE to R.string.account_ui_billing_play_unavailable,
    BillingStrings.SERVER to R.string.account_ui_billing_server,
    BillingStrings.SERVER_NOT_CONFIRMED to R.string.account_ui_billing_server_not_confirmed,
    BillingStrings.LOADING_PRODUCTS_FAILED to R.string.account_ui_billing_loading_products_failed,

    VaultStrings.KEY_MISSING to R.string.account_ui_vault_err_key_missing,
    VaultStrings.BAD_KEY_LENGTH to R.string.account_ui_vault_err_bad_key_length,
    VaultStrings.AUTH_FAILED to R.string.account_ui_vault_err_auth_failed,
    VaultStrings.KEY_MISMATCH to R.string.account_ui_vault_err_key_mismatch,
    VaultStrings.MALFORMED to R.string.account_ui_vault_err_malformed,
    VaultStrings.INVALID_HOST_ID to R.string.account_ui_vault_err_invalid_host_id,
    VaultStrings.HOST_ROUTES_UNAVAILABLE to R.string.account_ui_vault_err_host_routes_unavailable,

    ServiceAddressException.Empty.userMessage to R.string.account_ui_addr_err_empty,
    ServiceAddressException.Malformed.userMessage to R.string.account_ui_addr_err_malformed,
    ServiceAddressException.MissingScheme.userMessage to R.string.account_ui_addr_err_missing_scheme,
    ServiceAddressException.CredentialsNotAllowed.userMessage to R.string.account_ui_addr_err_no_credentials,
    ServiceAddressException.MissingHost.userMessage to R.string.account_ui_addr_err_missing_host,
    ServiceAddressException.QueryNotAllowed.userMessage to R.string.account_ui_addr_err_no_query,
    ServiceAddressException.FragmentNotAllowed.userMessage to R.string.account_ui_addr_err_no_fragment,

    "The request failed. Try again." to R.string.account_ui_err_request_failed_fallback,
    "The server address couldn't be saved." to R.string.account_ui_addr_err_could_not_save,
    "The server address probe failed" to R.string.account_ui_addr_probe_failed,
    "Your free trial has ended" to R.string.account_ui_plan_trial_ended,
    "Couldn't load your plan" to R.string.account_ui_plan_could_not_load,
    "No active subscription" to R.string.account_ui_plan_no_active_sub,
)

@Composable
internal fun localizedAccountText(text: String?): String? {
    if (text == null) return null
    val resId = accountDomainTextResources[text] ?: return text
    return stringResource(resId)
}

internal fun localizedAccountText(context: Context, text: String?): String? {
    if (text == null) return null
    val resId = accountDomainTextResources[text] ?: return text
    return context.getString(resId)
}

internal fun resolveAccountError(context: Context, error: Throwable): String = when (error) {
    is ServiceAddressException.SchemeNotHttps -> context.getString(R.string.account_ui_addr_err_scheme_https, error.scheme)
    is ServiceAddressException.PathNotAllowed -> context.getString(R.string.account_ui_addr_err_no_path, error.path)
    else -> localizedAccountText(context, AccountUiLogic.errorMessage(error)) ?: AccountUiLogic.errorMessage(error)
}

@Composable
internal fun accountTierDisplayTitle(tier: AccountTier): String = when (tier) {
    AccountTier.FREE -> stringResource(R.string.account_ui_free)
    AccountTier.PLUS, AccountTier.PRO -> tier.title
}
