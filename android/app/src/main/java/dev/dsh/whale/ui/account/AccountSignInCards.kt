package dev.dsh.whale.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountIdentity
import dev.dsh.whale.account.AccountProvider
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AuthProviders
import dev.dsh.whale.account.LinkedIdentityRows
import dev.dsh.whale.account.SignInMethods
import dev.dsh.whale.ui.components.SectionCard

@Composable
internal fun AccountSignInCard(
    accountState: AccountState,
    providers: AuthProviders?,
    providersError: String?,
    methods: SignInMethods,
    methodsLoading: Boolean,
    isBusy: Boolean,
    pendingOAuthUrl: String?,
    pendingOAuthLabel: String?,
    appleRetryAvailable: Boolean,
    onStartOAuth: (AccountProvider) -> Unit,
    onCancelOAuth: () -> Unit,
    onPasteCallback: () -> Unit,
    onRetryApple: () -> Unit,
    onRetryProviders: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenExternal: (String) -> Unit,
    legalBaseUrl: String,
) {
    val clipboard = LocalClipboardManager.current
    SectionCard {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                if (accountState is AccountState.NotConfigured) stringResource(R.string.account_ui_account_service_needed) else stringResource(R.string.account_ui_sign_in_to_whale),
                style = MaterialTheme.typography.headlineSmall,
            )
            Text(
                stringResource(R.string.account_ui_sign_in_intro),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )

            if (accountState is AccountState.NotConfigured) {
                Button(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.account_ui_set_account_server)) }
            }

            if (methodsLoading) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.account_ui_checking_sign_in_methods), style = MaterialTheme.typography.bodySmall)
                }
            }
            providersError?.let { message ->
                Text(stringResource(R.string.account_ui_discovery_failed_format, localizedAccountText(message).orEmpty()), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onRetryProviders, enabled = !isBusy) { Text(stringResource(R.string.account_ui_retry_loading_methods)) }
            }

            if (methods.apple && accountState !is AccountState.NotConfigured) {
                Button(
                    onClick = { onStartOAuth(AccountProvider.APPLE) },
                    enabled = !isBusy && pendingOAuthLabel == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.account_ui_sign_in_with_apple)) }
            }
            if (methods.github && accountState !is AccountState.NotConfigured) {
                OutlinedButton(
                    onClick = { onStartOAuth(AccountProvider.GITHUB) },
                    enabled = !isBusy && pendingOAuthLabel == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.account_ui_sign_in_with_github)) }
            }
            if (providers != null && !providers.apple && !providers.github && accountState !is AccountState.NotConfigured) {
                Text(stringResource(R.string.account_ui_both_methods_off), color = MaterialTheme.colorScheme.error)
                OutlinedButton(onClick = onOpenSettings) { Text(stringResource(R.string.account_ui_check_server_address)) }
            }

            if (isBusy && pendingOAuthLabel == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            if (pendingOAuthLabel != null && pendingOAuthUrl != null) {
                OAuthWaitingPanel(
                    label = pendingOAuthLabel,
                    authorizeUrl = pendingOAuthUrl,
                    clipboard = clipboard,
                    onCancel = onCancelOAuth,
                    onPaste = onPasteCallback,
                )
            }
            if (appleRetryAvailable) {
                OutlinedButton(
                    enabled = !isBusy,
                    onClick = onRetryApple,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.account_ui_retry_apple_response)) }
            }

            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.account_ui_legal_label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { onOpenExternal(legalBaseUrl.trimEnd('/') + "/legal/terms") }) { Text(stringResource(R.string.account_ui_terms)) }
                TextButton(onClick = { onOpenExternal(legalBaseUrl.trimEnd('/') + "/legal/privacy") }) { Text(stringResource(R.string.account_ui_privacy)) }
            }
        }
    }
}

@Composable
internal fun AccountLinkedIdentitiesCard(
    identities: List<AccountIdentity>,
    methods: SignInMethods,
    isBusy: Boolean,
    pendingLinkUrl: String?,
    pendingLinkLabel: String?,
    appleRetryAvailable: Boolean,
    onLinkProvider: (AccountProvider) -> Unit,
    onUnlinkProvider: (AccountProvider) -> Unit,
    onCancelOAuth: () -> Unit,
    onPasteCallback: () -> Unit,
    onRetryApple: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val rows = LinkedIdentityRows.build(identities, canAddGitHub = methods.github)
    SectionCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(R.string.account_ui_linked_sign_in_methods), style = MaterialTheme.typography.titleMedium)
            Text(
                if (identities.isEmpty()) stringResource(R.string.account_ui_no_methods_linked)
                else AccountUiLogic.linkedProviderSummary(identities.map { it.provider }),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (identities.isEmpty()) {
                Text(stringResource(R.string.account_ui_identity_list_empty), style = MaterialTheme.typography.bodySmall)
            }
            rows.rows.forEach { row ->
                when (row) {
                    is LinkedIdentityRows.Row.Linked -> {
                        val identity = row.identity
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(identity.provider.title, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        stringResource(R.string.account_ui_linked_at_format, AccountUiLogic.formatEpochSeconds(identity.createdAtEpochSeconds) ?: stringResource(R.string.account_ui_earlier)),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(
                                    enabled = !isBusy && identities.size > 1,
                                    onClick = { onUnlinkProvider(identity.provider) },
                                ) { Text(stringResource(R.string.account_ui_unlink), color = MaterialTheme.colorScheme.error) }
                            }
                            if (identities.size <= 1) {
                                Text(
                                    stringResource(R.string.account_ui_only_sign_in_method_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    is LinkedIdentityRows.Row.Add -> {
                        val provider = row.provider
                        val serverAllows = when (provider) {
                            AccountProvider.APPLE -> methods.apple
                            AccountProvider.GITHUB -> methods.github
                        }
                        if (serverAllows) {
                            OutlinedButton(
                                enabled = !isBusy,
                                onClick = { onLinkProvider(provider) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text(stringResource(R.string.account_ui_link_provider_format, provider.title)) }
                        } else {
                            Text(stringResource(R.string.account_ui_provider_disabled_format, provider.title), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (pendingLinkLabel != null && pendingLinkUrl != null) {
                OAuthWaitingPanel(
                    label = pendingLinkLabel,
                    authorizeUrl = pendingLinkUrl,
                    clipboard = clipboard,
                    onCancel = onCancelOAuth,
                    onPaste = onPasteCallback,
                )
            }
            if (appleRetryAvailable) {
                OutlinedButton(enabled = !isBusy, onClick = onRetryApple, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.account_ui_retry_linking_apple))
                }
            }
        }
    }
}

@Composable
private fun OAuthWaitingPanel(
    label: String,
    authorizeUrl: String,
    clipboard: ClipboardManager,
    onCancel: () -> Unit,
    onPaste: () -> Unit,
) {
    var copied by remember { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.account_ui_waiting_for_browser_format, label), style = MaterialTheme.typography.titleSmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                stringResource(R.string.account_ui_oauth_return_hint),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(authorizeUrl))
                        copied = true
                    },
                ) { Text(stringResource(if (copied) R.string.account_ui_auth_link_copied else R.string.account_ui_copy_auth_link)) }
                TextButton(onClick = onPaste) { Text(stringResource(R.string.account_ui_paste_callback)) }
            }
            TextButton(onClick = onCancel) { Text(stringResource(R.string.account_ui_cancel_flow_format, label)) }
        }
    }
}
