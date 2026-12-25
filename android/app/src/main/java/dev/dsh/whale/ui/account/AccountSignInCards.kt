package dev.dsh.whale.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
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
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme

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
            IconTile(WhaleIcons.Person, hue = WhaleTheme.colors.accent, size = 48.dp)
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
                PrimaryButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.account_ui_set_account_server)) }
            }

            if (methodsLoading && accountState !is AccountState.NotConfigured) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.account_ui_checking_sign_in_methods), style = MaterialTheme.typography.bodySmall)
                }
            }
            providersError?.let { message ->
                Text(stringResource(R.string.account_ui_discovery_failed_format, localizedAccountText(message).orEmpty()), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                SecondaryButton(onClick = onRetryProviders, enabled = !isBusy) { Text(stringResource(R.string.account_ui_retry_loading_methods)) }
            }

            if (methods.apple && accountState !is AccountState.NotConfigured) {
                PrimaryButton(
                    onClick = { onStartOAuth(AccountProvider.APPLE) },
                    enabled = !isBusy && pendingOAuthLabel == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { ButtonLabel(stringResource(R.string.account_ui_sign_in_with_apple), WhaleIcons.Apple) }
            }
            if (methods.github && accountState !is AccountState.NotConfigured) {
                SecondaryButton(
                    onClick = { onStartOAuth(AccountProvider.GITHUB) },
                    enabled = !isBusy && pendingOAuthLabel == null,
                    modifier = Modifier.fillMaxWidth(),
                ) { ButtonLabel(stringResource(R.string.account_ui_sign_in_with_github), WhaleIcons.Github) }
            }
            if (providers != null && !providers.apple && !providers.github && accountState !is AccountState.NotConfigured) {
                Text(stringResource(R.string.account_ui_both_methods_off), color = MaterialTheme.colorScheme.error)
                SecondaryButton(onClick = onOpenSettings) { Text(stringResource(R.string.account_ui_check_server_address)) }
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
                SecondaryButton(
                    enabled = !isBusy,
                    onClick = onRetryApple,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.account_ui_retry_apple_response)) }
            }

            HorizontalDivider()
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.account_ui_legal_label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                QuietButton(onClick = { onOpenExternal(legalBaseUrl.trimEnd('/') + "/legal/terms") }) { Text(stringResource(R.string.account_ui_terms)) }
                QuietButton(onClick = { onOpenExternal(legalBaseUrl.trimEnd('/') + "/legal/privacy") }) { Text(stringResource(R.string.account_ui_privacy)) }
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
    ListGroup(
        title = stringResource(R.string.account_ui_linked_sign_in_methods),
        footer = when {
            identities.isEmpty() -> stringResource(R.string.account_ui_identity_list_empty)
            identities.size == 1 -> stringResource(R.string.account_ui_only_sign_in_method_hint)
            else -> null
        },
    ) {
        rows.rows.forEachIndexed { index, row ->
            if (index > 0) RowDivider(49.dp)
            val glyph: (AccountProvider) -> ImageVector = { if (it == AccountProvider.APPLE) WhaleIcons.Apple else WhaleIcons.Github }
            when (row) {
                is LinkedIdentityRows.Row.Linked -> ListRow(
                    title = row.identity.provider.title,
                    icon = glyph(row.identity.provider),
                    subtitle = stringResource(R.string.account_ui_linked_at_format, AccountUiLogic.formatEpochSeconds(row.identity.createdAtEpochSeconds) ?: stringResource(R.string.account_ui_earlier)),
                    trailing = if (identities.size > 1) ({
                        QuietButton(enabled = !isBusy, onClick = { onUnlinkProvider(row.identity.provider) }) { Text(stringResource(R.string.account_ui_unlink), color = WhaleTheme.colors.danger) }
                    }) else null,
                )
                is LinkedIdentityRows.Row.Add -> {
                    val allowed = when (row.provider) {
                        AccountProvider.APPLE -> methods.apple
                        AccountProvider.GITHUB -> methods.github
                    }
                    ListRow(
                        title = stringResource(R.string.account_ui_link_provider_format, row.provider.title),
                        icon = glyph(row.provider),
                        subtitle = if (allowed) null else stringResource(R.string.account_ui_provider_disabled_format, row.provider.title),
                        enabled = allowed && !isBusy,
                        chevron = allowed,
                        onClick = { onLinkProvider(row.provider) },
                    )
                }
            }
        }
        if (pendingLinkLabel != null || appleRetryAvailable) Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                SecondaryButton(enabled = !isBusy, onClick = onRetryApple, modifier = Modifier.fillMaxWidth()) {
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
                SecondaryButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(authorizeUrl))
                        copied = true
                    },
                ) { Text(stringResource(if (copied) R.string.account_ui_auth_link_copied else R.string.account_ui_copy_auth_link)) }
                QuietButton(onClick = onPaste) { Text(stringResource(R.string.account_ui_paste_callback)) }
            }
            QuietButton(onClick = onCancel) { Text(stringResource(R.string.account_ui_cancel_flow_format, label)) }
        }
    }
}
