package dev.dsh.whale.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.ServiceAddressStore
import dev.dsh.whale.account.ServiceAddresses
import dev.dsh.whale.account.ServiceOrigin
import dev.dsh.whale.account.ServiceProbe
import dev.dsh.whale.account.ServiceProbeRefusal
import dev.dsh.whale.account.ServiceProbeVerdict
import dev.dsh.whale.account.ServiceSaveGate
import dev.dsh.whale.account.ServiceSaveOutcome
import dev.dsh.whale.account.VaultBridge
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun AccountServerSection(
    serviceAddresses: ServiceAddressStore,
    accountStore: AccountStore,
    vaultBridge: VaultBridge?,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val addresses by serviceAddresses.addresses.collectAsState()
    val accountState by accountStore.state.collectAsState()

    var accountDraft by remember { mutableStateOf(addresses.accountService) }
    var hubDraft by remember { mutableStateOf(addresses.teamHub) }
    var storedSnapshot by remember { mutableStateOf(addresses) }
    var expanded by rememberSaveable { mutableStateOf(accountState is AccountState.NotConfigured) }
    var probing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var probeVerdict by remember { mutableStateOf<ServiceProbeVerdict?>(null) }
    var probeDraftValue by remember { mutableStateOf<String?>(null) }
    var refusal by remember { mutableStateOf<ServiceProbeRefusal?>(null) }
    var refusalDialogOpen by remember { mutableStateOf(false) }
    var serverError by remember { mutableStateOf<String?>(null) }
    var serverNotice by remember { mutableStateOf<String?>(null) }
    var forcedLine by remember { mutableStateOf<String?>(null) }

    SideEffect {
        if (addresses != storedSnapshot) {
            val previous = storedSnapshot
            if (accountDraft.trim() == previous.accountService.trim()) accountDraft = addresses.accountService
            if (hubDraft.trim() == previous.teamHub.trim()) hubDraft = addresses.teamHub
            storedSnapshot = addresses
        }
    }

    suspend fun saveFlow(force: Boolean) {
        val accountOrigin = ServiceOrigin(accountDraft).originString
        val hubOrigin = ServiceOrigin(hubDraft).originString
        val before = serviceAddresses.addresses.value
        val candidate = ServiceAddresses(accountOrigin, hubOrigin)
        val shouldProbe = candidate.accountService != before.accountService || accountStore.api == null
        val gate = ServiceSaveGate(candidate, probes = shouldProbe)
        var forced: String? = null
        if (gate.probes) {
            val verdict = ServiceProbe(ServiceOrigin(candidate.accountService).url).run()
            probeVerdict = verdict
            probeDraftValue = candidate.accountService
            when (val outcome = gate.outcome(verdict, force)) {
                is ServiceSaveOutcome.Write -> Unit
                is ServiceSaveOutcome.Refuse -> {
                    refusal = outcome.refusal
                    serverError = outcome.refusal.userMessage
                    refusalDialogOpen = true
                    return
                }
                is ServiceSaveOutcome.Forced -> forced = outcome.line
            }
        }
        val saved = serviceAddresses.save(candidate.accountService, candidate.teamHub)
        refusal = null
        refusalDialogOpen = false
        forcedLine = forced
        val accountOriginChanged = saved.accountService != before.accountService || accountStore.api == null
        if (accountOriginChanged) {
            val droppedSession = accountStore.adoptServiceOrigin(saved.accountService)
            vaultBridge?.reset()
            accountStore.clearFailure()
            serverNotice = when {
                forced != null -> context.getString(R.string.account_ui_addresses_saved)
                droppedSession -> context.getString(R.string.account_ui_addresses_saved_signed_out)
                else -> context.getString(R.string.account_ui_addresses_saved_using, saved.accountService)
            }
        } else {
            serverNotice = context.getString(R.string.account_ui_addresses_saved)
        }
        accountDraft = saved.accountService
        hubDraft = saved.teamHub
        storedSnapshot = saved
        serverError = null
        expanded = false
    }

    fun launchSave(force: Boolean) {
        if (saving || probing) return
        saving = true
        serverError = null
        serverNotice = null
        scope.launch {
            try {
                saveFlow(force)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                serverError = resolveAccountError(context, e)
            } finally {
                saving = false
            }
        }
    }

    val dirty = accountDraft.trim() != addresses.accountService || hubDraft.trim() != addresses.teamHub
    val runtimeOrigin = accountStore.api?.baseUrl?.toString()?.trimEnd('/')
    val originMismatch = runtimeOrigin != addresses.accountService.trimEnd('/')

    SectionCard(modifier = modifier) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.account_ui_server_addresses), style = MaterialTheme.typography.titleMedium)
                    Text(addresses.hostLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (accountState is AccountState.NotConfigured) {
                    StatusPill(stringResource(R.string.account_ui_unconfigured), MaterialTheme.colorScheme.error)
                }
                QuietButton(onClick = { expanded = !expanded }) { Text(stringResource(if (expanded) R.string.account_ui_hide else R.string.account_ui_edit)) }
            }

            if (originMismatch || accountState is AccountState.NotConfigured) {
                Text(
                    if (accountState is AccountState.NotConfigured) {
                        stringResource(R.string.account_ui_no_account_service_active, addresses.accountService)
                    } else {
                        stringResource(R.string.account_ui_account_store_still_using, runtimeOrigin.toString(), addresses.accountService)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!expanded) {
                    SecondaryButton(
                        enabled = !saving && !probing,
                        onClick = {
                            expanded = true
                            launchSave(force = false)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(stringResource(R.string.account_ui_probe_and_connect_account)) }
                }
            }

            if (expanded) {
                WhaleTextField(
                    value = accountDraft,
                    onValueChange = { accountDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.account_ui_account_service_origin)) },
                    placeholder = { Text(stringResource(R.string.account_ui_account_origin_placeholder)) },
                    supportingText = { Text(stringResource(R.string.account_ui_https_origin_hint)) },
                    singleLine = true,
                    enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
                )
                WhaleTextField(
                    value = hubDraft,
                    onValueChange = { hubDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.account_ui_team_hub_origin)) },
                    placeholder = { Text(stringResource(R.string.account_ui_team_hub_origin_placeholder)) },
                    singleLine = true,
                    enabled = !saving,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                )

                if (probing || saving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }

                val verdict = probeVerdict
                if (verdict != null) {
                    val stale = probeDraftValue != ServiceOrigin.parseOrNull(accountDraft)?.originString
                    val apple = (verdict.answer as? ServiceProbeVerdict.Answer.Service)?.apple
                    val github = (verdict.answer as? ServiceProbeVerdict.Answer.Service)?.github
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            when {
                                verdict.isAccountService -> stringResource(
                                    R.string.account_ui_probe_passed_format,
                                    stringResource(if (apple == true) R.string.account_ui_state_on else R.string.account_ui_state_off),
                                    stringResource(if (github == true) R.string.account_ui_state_on else R.string.account_ui_state_off),
                                )
                                else -> verdict.reason ?: stringResource(R.string.account_ui_probe_failed)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (verdict.isAccountService) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                        verdict.healthStatus?.let { health ->
                            Text(stringResource(R.string.account_ui_healthz_status_format, health), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (stale) {
                            Text(stringResource(R.string.account_ui_probe_address_changed), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }

                refusal?.let { r ->
                    InlineNotice(
                        text = if (r.canForce) {
                            stringResource(R.string.account_ui_probe_refused_can_force_format, r.userMessage)
                        } else {
                            stringResource(R.string.account_ui_probe_refused_format, r.userMessage)
                        },
                        error = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (r.canForce) {
                            PrimaryButton(
                                enabled = !saving && !probing,
                                onClick = { refusalDialogOpen = true },
                            ) { Text(stringResource(R.string.account_ui_use_it_anyway)) }
                        }
                        QuietButton(
                            enabled = !saving && !probing,
                            onClick = { refusal = null; serverError = null },
                        ) { Text(stringResource(R.string.account_ui_dismiss_refusal)) }
                    }
                }

                serverError?.let { InlineNotice(it, error = true, onDismiss = { serverError = null }) }
                forcedLine?.let { InlineNotice(it, error = true, onDismiss = { forcedLine = null }) }
                serverNotice?.let { InlineNotice(it, error = false, onDismiss = { serverNotice = null }) }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton(
                        modifier = Modifier.weight(1f),
                        enabled = !saving && !probing,
                        onClick = {
                            if (probing || saving) return@SecondaryButton
                            probing = true
                            serverError = null
                            scope.launch {
                                try {
                                    val origin = ServiceOrigin(accountDraft)
                                    val verdict = ServiceProbe(origin.url).run()
                                    probeVerdict = verdict
                                    probeDraftValue = origin.originString
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    serverError = resolveAccountError(context, e)
                                } finally {
                                    probing = false
                                }
                            }
                        },
                    ) {
                        if (probing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        else Text(stringResource(R.string.account_ui_test_service))
                    }
                    PrimaryButton(
                        modifier = Modifier.weight(1f),
                        enabled = !saving && !probing && (dirty || accountStore.api == null),
                        onClick = { refusal = null; launchSave(force = false) },
                    ) { Text(stringResource(if (saving) R.string.account_ui_saving else R.string.account_ui_save)) }
                }
                QuietButton(
                    enabled = !saving && !probing,
                    onClick = {
                        accountDraft = ServiceAddresses.DEPLOYMENT.accountService
                        hubDraft = ServiceAddresses.DEPLOYMENT.teamHub
                        serverError = null
                    },
                ) { Text(stringResource(R.string.account_ui_fill_deployment_defaults)) }
                Text(
                    stringResource(R.string.account_ui_save_origin_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (refusalDialogOpen && refusal != null) {
        val current = refusal
        AlertDialog(
            onDismissRequest = { refusalDialogOpen = false },
            title = { Text(stringResource(R.string.account_ui_use_address_anyway_title)) },
            text = {
                Text(
                    stringResource(R.string.account_ui_use_address_anyway_message, current?.userMessage ?: stringResource(R.string.account_ui_server_not_account_fallback)),
                )
            },
            confirmButton = {
                QuietButton(
                    onClick = {
                        refusalDialogOpen = false
                        launchSave(force = true)
                    },
                ) { Text(stringResource(R.string.account_ui_use_it_anyway), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { QuietButton(onClick = { refusalDialogOpen = false }) { Text(stringResource(R.string.account_ui_cancel)) } },
        )
    }
}
