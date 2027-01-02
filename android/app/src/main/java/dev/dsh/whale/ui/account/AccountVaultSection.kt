package dev.dsh.whale.ui.account

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import dev.dsh.whale.CoreContainer
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountAPI
import dev.dsh.whale.account.AccountSessionGate
import dev.dsh.whale.account.AccountState
import dev.dsh.whale.account.AccountStore
import dev.dsh.whale.account.AndroidKeystoreCipher
import dev.dsh.whale.account.EncryptedHostSecretVault
import dev.dsh.whale.account.EncryptedVaultKeyStore
import dev.dsh.whale.account.HostCredentialVault
import dev.dsh.whale.account.HostLedger
import dev.dsh.whale.account.HostQuotaException
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.account.PairingEntry
import dev.dsh.whale.account.PairingVault
import dev.dsh.whale.account.PairingVaultException
import dev.dsh.whale.account.PrefsPairingDeletionStore
import dev.dsh.whale.account.PrefsPairingOriginStore
import dev.dsh.whale.account.SessionBoundVaultTransport
import dev.dsh.whale.account.SharedPreferencesKeyValuePrefs
import dev.dsh.whale.account.VaultBridge
import dev.dsh.whale.account.VaultRestoreFailure
import dev.dsh.whale.account.VaultRestoreReport
import dev.dsh.whale.platform.QrScanner
import dev.dsh.whale.security.CredentialStore
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleTextField
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class ExportedVaultKey(val encoded: String, val bitmap: Bitmap)

@Composable
internal fun AccountVaultSection(
    accountStore: AccountStore,
    vaultBridge: VaultBridge?,
    explicitVault: PairingVault?,
    explicitLedger: HostLedger?,
    activityProvider: () -> Activity?,
    onRequestPairing: (() -> Unit)?,
    onHostChanged: ((PairedHost) -> Unit)?,
    onActiveHostCleared: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val accountState by accountStore.state.collectAsState()
    val accountUserId = (accountState as? AccountState.SignedIn)?.session?.user?.id
    val signedIn = accountUserId != null
    val bridgeState = vaultBridge?.state?.collectAsState()?.value ?: VaultBridge.State.Idle

    val baseApi = accountStore.api
    val vault: PairingVault? = remember(explicitVault, baseApi) {
        explicitVault ?: baseApi?.let { api -> buildDefaultPairingVault(context, accountStore, api) }
    }
    val ledger: HostLedger = remember(explicitLedger) {
        explicitLedger ?: buildDefaultHostLedger(context)
    }

    var ledgerVersion by remember { mutableIntStateOf(0) }
    var vaultReport by remember { mutableStateOf<VaultRestoreReport?>(null) }
    var vaultListLoading by remember { mutableStateOf(false) }
    var bridgeBusy by remember { mutableStateOf(false) }
    var vaultActionBusy by remember { mutableStateOf(false) }
    var vaultError by remember { mutableStateOf<String?>(null) }
    var vaultNotice by remember { mutableStateOf<String?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var exportedKey by remember { mutableStateOf<ExportedVaultKey?>(null) }
    var cloudDeleteTarget by remember { mutableStateOf<PairingEntry?>(null) }

    fun launchVault(onError: (Throwable) -> Unit, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }

    suspend fun runVaultReport(vaultToRead: PairingVault, adoptMissing: Boolean) {
        val report = withContext(Dispatchers.IO) { vaultToRead.restoreReport() }
        vaultReport = report
        ledgerVersion++
        if (adoptMissing) {
            val hadActive = ledger.activeId != null
            var limited = false
            val added = withContext(Dispatchers.IO) { ledger.adoptMissing(report.entries) { limited = true } }
            if (limited) vaultError = context.getString(R.string.account_ui_err_host_quota)
            val conflicts = dev.dsh.whale.account.HostMatch.vaultIdentityConflicts(report.entries, ledger.hosts)
            if (conflicts.isNotEmpty()) vaultError = context.getString(R.string.standalone_err_vault_identity_conflict)
            if (added > 0) {
                ledgerVersion++
                if (!hadActive) {
                    val active = withContext(Dispatchers.IO) { syncActiveHostCredentials(context, ledger) }
                    if (active != null) onHostChanged?.invoke(active)
                }
                val addedRes = when {
                        hadActive && added == 1 -> R.string.account_ui_vault_added_unchanged_one
                        hadActive -> R.string.account_ui_vault_added_unchanged_many
                        added == 1 -> R.string.account_ui_vault_added_first_one
                        else -> R.string.account_ui_vault_added_first_many
                    }
                    vaultNotice = context.getString(addedRes, added)
            }
        }
    }

    suspend fun performVaultKeyImport(encoded: String): String {
        val clean = encoded.trim()
        require(AccountUiLogic.isLikelyVaultKey(clean)) {
            context.getString(R.string.account_ui_vault_key_format_hint_error)
        }
        val vaultToUse = vault ?: throw IllegalStateException(context.getString(R.string.account_ui_set_service_before_import_key))
        withContext(Dispatchers.IO) { vaultToUse.importKeyBase64Url(clean) }
        vaultBridge?.let { bridge ->
            bridge.reset()
            try {
                bridge.adopt()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Bridge adoption exposes its state flow below; continue so row-level failures are also shown.
            }
        }
        return if (accountStore.isSignedIn) {
            val hadActive = ledger.activeId != null
            val report = withContext(Dispatchers.IO) { vaultToUse.restoreReport() }
            vaultReport = report
            var limited = false
            val added = withContext(Dispatchers.IO) { ledger.adoptMissing(report.entries) { limited = true } }
            if (limited) vaultError = context.getString(R.string.account_ui_err_host_quota)
            if (dev.dsh.whale.account.HostMatch.vaultIdentityConflicts(report.entries, ledger.hosts).isNotEmpty()) {
                vaultError = context.getString(R.string.standalone_err_vault_identity_conflict)
            }
            ledgerVersion++
            if (!hadActive && added > 0) {
                val active = withContext(Dispatchers.IO) { syncActiveHostCredentials(context, ledger) }
                if (active != null) onHostChanged?.invoke(active)
            }
            if (added > 0) {
            context.getString(R.string.account_ui_key_import_summary_added_format, report.entries.size, report.failures.size, added)
        } else {
            context.getString(R.string.account_ui_key_import_summary_format, report.entries.size, report.failures.size)
        }
        } else {
            context.getString(R.string.account_ui_vault_key_saved_local)
        }
    }

    DisposableEffect(vault, vaultBridge, signedIn, accountUserId, scope) {
        val job: Job? = if (signedIn && vault != null) {
            scope.launch {
                vaultListLoading = true
                try {
                    if (vaultBridge != null) {
                        bridgeBusy = true
                        try { vaultBridge.adopt() } finally { bridgeBusy = false }
                    }
                    runVaultReport(vault, adoptMissing = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    vaultError = resolveAccountError(context, e)
                } finally {
                    vaultListLoading = false
                    bridgeBusy = false
                }
            }
        } else null
        onDispose {
            job?.cancel()
        }
    }

    SideEffect {
        if (!signedIn && vaultReport != null) vaultReport = null
    }

    val keyState = remember(vault, ledgerVersion, vaultReport, exportedKey, signedIn) {
        vault?.keyState() ?: PairingVault.KeyState.MISSING
    }
    val localHosts = remember(ledger, ledgerVersion) { ledger.hosts }
    val activeLocalId = remember(ledger, ledgerVersion) { ledger.activeId }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        if (!signedIn) {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.account_ui_pairing_vault), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.account_ui_pairing_vault_signed_out_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SecondaryButton(enabled = vault != null, onClick = { showImport = true }) {
                        Text(stringResource(R.string.account_ui_import_vault_key))
                    }
                }
            }
        } else {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.account_ui_pairing_vault), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        StatusPill(
                            when (keyState) {
                                PairingVault.KeyState.READY -> stringResource(R.string.account_ui_key_on_device)
                                PairingVault.KeyState.MISSING -> stringResource(R.string.account_ui_no_key)
                            },
                            if (keyState == PairingVault.KeyState.READY) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }

                    VaultBridgeStateCard(
                        state = bridgeState,
                        busy = bridgeBusy,
                        hasBridge = vaultBridge != null,
                        onAdopt = {
                            vaultError = null
                            launchVault(onError = { e -> vaultError = resolveAccountError(context, e) }) {
                                bridgeBusy = true
                                try {
                                    if (vaultBridge != null) {
                                        vaultBridge.reset()
                                        vaultBridge.adopt()
                                    }
                                    vault?.let { runVaultReport(it, adoptMissing = true) }
                                } finally {
                                    bridgeBusy = false
                                }
                            }
                        },
                        onRequestPairing = onRequestPairing,
                        onImportKey = { showImport = true },
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrimaryButton(
                            modifier = Modifier.weight(1f),
                            enabled = vault != null && !vaultActionBusy && keyState == PairingVault.KeyState.READY,
                            onClick = {
                                val target = vault ?: return@PrimaryButton
                                vaultError = null
                                launchVault(onError = { e -> vaultError = resolveAccountError(context, e) }) {
                                    vaultActionBusy = true
                                    try {
                                        val encoded = withContext(Dispatchers.IO) { target.exportKeyBase64Url() }
                                        val bitmap = withContext(Dispatchers.Default) { createVaultQrBitmap(encoded, 720) }
                                        exportedKey = ExportedVaultKey(encoded, bitmap)
                                    } finally {
                                        vaultActionBusy = false
                                    }
                                }
                            },
                        ) {
                            Text(stringResource(if (vaultActionBusy) R.string.account_ui_working else R.string.account_ui_export_key_qr))
                        }
                        SecondaryButton(
                            modifier = Modifier.weight(1f),
                            enabled = vault != null,
                            onClick = { showImport = true },
                        ) { Text(stringResource(R.string.account_ui_import_scan)) }
                    }

                    SecondaryButton(
                        enabled = !vaultListLoading && vault != null,
                        onClick = {
                            val target = vault ?: return@SecondaryButton
                            vaultError = null
                            launchVault(onError = { e -> vaultError = resolveAccountError(context, e) }) {
                                vaultListLoading = true
                                bridgeBusy = true
                                try {
                                    runVaultReport(target, adoptMissing = true)
                                    vaultBridge?.let { bridge ->
                                        bridge.reset()
                                        bridge.adopt()
                                    }
                                } finally {
                                    vaultListLoading = false
                                    bridgeBusy = false
                                }
                            }
                        },
                    ) { Text(stringResource(if (vaultListLoading) R.string.account_ui_syncing else R.string.account_ui_sync_hosts_and_vault)) }

                    vaultNotice?.let { InlineNotice(it, error = false, onDismiss = { vaultNotice = null }) }
                    vaultError?.let { InlineNotice(it, error = true, onDismiss = { vaultError = null }) }
                }
            }

            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.account_ui_cloud_hosts), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.account_ui_hosts_on_device_count_format, localHosts.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (vaultListLoading && vaultReport == null) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                            Text(stringResource(R.string.account_ui_reading_encrypted_hosts), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    val report = vaultReport
                    if (report != null && report.entries.isEmpty() && report.failures.isEmpty() && !vaultListLoading) {
                        Text(
                            stringResource(R.string.account_ui_no_vault_records),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    report?.entries?.forEach { entry ->
                        val matchingLocal = localHosts.firstOrNull {
                            dev.dsh.whale.account.HostMatch.matchesVaultEntry(it, entry)
                        }
                        val isActive = matchingLocal != null && matchingLocal.id == activeLocalId
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        entry.alias?.takeIf { it.isNotBlank() } ?: entry.origin,
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        entry.origin,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    val savedLine = AccountUiLogic.formatEpochSeconds(entry.savedAtEpochSeconds)
                                        val hostLabelText = if (entry.hostId.isBlank()) {
                                            stringResource(R.string.account_ui_legacy_vault_row)
                                        } else {
                                            stringResource(R.string.account_ui_host_id_label_format, entry.hostId)
                                        }
                                        val savedLabelText = if (savedLine != null) stringResource(R.string.account_ui_saved_label_format, savedLine) else null
                                    Text(
                                        listOfNotNull(hostLabelText, savedLabelText).joinToString(" · "),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (isActive) {
                                    StatusPill(stringResource(R.string.account_ui_active), MaterialTheme.colorScheme.primary)
                                } else {
                                    SecondaryButton(
                                        enabled = !vaultActionBusy,
                                        onClick = {
                                            vaultError = null
                                            launchVault(onError = { e -> vaultError = resolveAccountError(context, e) }) {
                                                vaultActionBusy = true
                                                try {
                                                    val conflict = withContext(Dispatchers.IO) {
                                                        ledger.hosts.any {
                                                            dev.dsh.whale.account.HostMatch.standaloneVaultIdentityConflict(it, entry)
                                                        }
                                                    }
                                                    if (conflict) {
                                                        vaultError = context.getString(R.string.standalone_err_vault_identity_conflict)
                                                        return@launchVault
                                                    }
                                                    withContext(Dispatchers.IO) { ledger.adoptMissing(listOf(entry)) { throw HostQuotaException() } }
                                                    val local = withContext(Dispatchers.IO) {
                                                        ledger.hosts.firstOrNull { h ->
                                                            dev.dsh.whale.account.HostMatch.matchesVaultEntry(h, entry)
                                                        }
                                                    }
                                                    if (local == null) {
                                                        throw IllegalStateException(context.getString(R.string.account_ui_host_store_failed))
                                                    }
                                                    // Let AndroidServices switch ledger + route + credentials + stores together
                                                    // before claiming success; never pre-set activeId behind its switch guard.
                                                    val switched = if (onHostChanged != null) {
                                                        onHostChanged.invoke(local)
                                                        ledger.activeId == local.id
                                                    } else {
                                                        withContext(Dispatchers.IO) {
                                                            ledger.setActive(local.id)
                                                            syncActiveHostCredentials(context, ledger)
                                                        } != null
                                                    }
                                                    ledgerVersion++
                                                    if (!switched) {
                                                        vaultError = context.getString(R.string.host_switch_pending_writes)
                                                        return@launchVault
                                                    }
                                                    vaultNotice = context.getString(R.string.account_ui_switched_to_host_format, local.alias)
                                                } finally {
                                                    vaultActionBusy = false
                                                }
                                            }
                                        },
                                    ) { Text(stringResource(if (matchingLocal == null) R.string.account_ui_add_and_use else R.string.account_ui_use)) }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                QuietButton(
                                    enabled = !vaultActionBusy,
                                    onClick = { cloudDeleteTarget = entry },
                                ) { Text(stringResource(R.string.account_ui_remove_from_account), color = MaterialTheme.colorScheme.error) }
                                if (matchingLocal != null) {
                                    QuietButton(
                                        enabled = !vaultActionBusy,
                                        onClick = {
                                            launchVault(onError = { e -> vaultError = resolveAccountError(context, e) }) {
                                                val targetId = matchingLocal.id
                                                val removedActive = targetId == ledger.activeId
                                                withContext(Dispatchers.IO) { ledger.forget(targetId) }
                                                ledgerVersion++
                                                if (removedActive) {
                                                    val active = withContext(Dispatchers.IO) { syncActiveHostCredentials(context, ledger) }
                                                    if (active != null) onHostChanged?.invoke(active) else onActiveHostCleared?.invoke()
                                                }
                                            }
                                        },
                                    ) { Text(stringResource(R.string.account_ui_forget_locally)) }
                                }
                            }
                            HorizontalDivider()
                        }
                    }

                    report?.failures?.forEach { failure ->
                        VaultFailureRow(
                            failure = failure,
                            enabled = !vaultListLoading,
                            onRetry = {
                                val target = vault ?: return@VaultFailureRow
                                launchVault(onError = { e -> vaultError = resolveAccountError(context, e) }) {
                                    vaultListLoading = true
                                    try { runVaultReport(target, adoptMissing = false) } finally { vaultListLoading = false }
                                }
                            },
                            onImportKey = { showImport = true },
                        )
                    }
                }
            }
        }
    }

    if (showImport && vault != null) {
        VaultImportDialog(
            activityProvider = activityProvider,
            onImportKey = { encoded -> performVaultKeyImport(encoded) },
            onDismiss = { showImport = false },
        )
    }

    exportedKey?.let { export ->
        VaultExportDialog(
            export = export,
            activityProvider = activityProvider,
            onDismiss = { exportedKey = null },
        )
    }

    cloudDeleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { cloudDeleteTarget = null },
            title = { Text(stringResource(R.string.account_ui_remove_from_vault_title)) },
            text = {
                Text(stringResource(R.string.account_ui_remove_from_vault_message_format, target.alias ?: target.origin))
            },
            confirmButton = {
                QuietButton(
                    onClick = {
                        val entry = target
                        cloudDeleteTarget = null
                        launchVault(onError = { e ->
                            vaultError = context.getString(R.string.account_ui_removal_retry_message_format, resolveAccountError(context, e))
                        }) {
                            val targetVault = vault ?: return@launchVault
                            vaultActionBusy = true
                            try {
                                try {
                                    targetVault.delete(entry.hostId)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (deleteError: Exception) {
                                    try { runVaultReport(targetVault, adoptMissing = false) } catch (r: CancellationException) { throw r } catch (_: Exception) { throw deleteError }
                                    throw deleteError
                                }
                                runVaultReport(targetVault, adoptMissing = false)
                                vaultNotice = context.getString(R.string.account_ui_removed_from_vault_format, entry.alias ?: entry.origin)
                            } finally {
                                vaultActionBusy = false
                            }
                        }
                    },
                ) { Text(stringResource(R.string.account_ui_remove), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { QuietButton(onClick = { cloudDeleteTarget = null }) { Text(stringResource(R.string.account_ui_cancel)) } },
        )
    }
}

@Composable
private fun VaultBridgeStateCard(
    state: VaultBridge.State,
    busy: Boolean,
    hasBridge: Boolean,
    onAdopt: () -> Unit,
    onRequestPairing: (() -> Unit)?,
    onImportKey: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (state) {
                is VaultBridge.State.Idle -> {
                    Text(stringResource(R.string.account_ui_vault_restore_not_run), style = MaterialTheme.typography.bodyMedium)
                    if (hasBridge) {
                        SecondaryButton(enabled = !busy, onClick = onAdopt) { Text(stringResource(R.string.account_ui_restore_vault_pairing)) }
                    }
                }
                is VaultBridge.State.Restored -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(stringResource(R.string.account_ui_restored), MaterialTheme.colorScheme.primary)
                        Text(state.snapshot.origin, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                    }
                    AccountUiLogic.formatEpochSeconds(state.snapshot.savedAtEpochSeconds)?.let { saved ->
                        Text(stringResource(R.string.account_ui_saved_capital_format, saved), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SecondaryButton(enabled = !busy, onClick = onAdopt) { Text(stringResource(R.string.account_ui_recheck)) }
                }
                is VaultBridge.State.NeedsPairing -> {
                    Text(stringResource(R.string.account_ui_pairing_on_another_phone), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                    Text(localizedAccountText(state.reason) ?: state.reason, style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SecondaryButton(onClick = onImportKey) { Text(stringResource(R.string.account_ui_import_vault_key)) }
                        if (onRequestPairing != null) {
                            QuietButton(onClick = onRequestPairing) { Text(stringResource(R.string.account_ui_pair_here)) }
                        }
                    }
                }
                is VaultBridge.State.Failed -> {
                    Text(stringResource(R.string.account_ui_pairing_didnt_load), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    Text(localizedAccountText(state.reason) ?: state.reason, style = MaterialTheme.typography.bodySmall)
                    SecondaryButton(enabled = !busy, onClick = onAdopt) { Text(stringResource(if (busy) R.string.account_ui_trying else R.string.account_ui_try_again)) }
                }
            }
        }
    }
}

@Composable
private fun VaultFailureRow(
    failure: VaultRestoreFailure,
    enabled: Boolean,
    onRetry: () -> Unit,
    onImportKey: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.65f),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.account_ui_host_couldnt_read_format, failure.hostId), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onErrorContainer)
            Text(localizedAccountText(failure.reason.userMessage) ?: failure.reason.userMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
            val extra = when (val reason = failure.reason) {
                is PairingVaultException.KeyMismatch -> stringResource(R.string.account_ui_expected_key_fingerprint_format, reason.keyId)
                is PairingVaultException.MalformedRecord -> reason.detail
                else -> null
            }
            if (extra != null) {
                Text(extra, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(enabled = enabled, onClick = onRetry) { Text(stringResource(R.string.account_ui_retry), color = MaterialTheme.colorScheme.onErrorContainer) }
                QuietButton(enabled = enabled, onClick = onImportKey) { Text(stringResource(R.string.account_ui_import_key), color = MaterialTheme.colorScheme.onErrorContainer) }
            }
        }
    }
}

@Composable
private fun VaultExportDialog(
    export: ExportedVaultKey,
    activityProvider: () -> Activity?,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        val window = activityProvider()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.account_ui_vault_encryption_key_title)) },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Surface(color = Color.White, shape = RoundedCornerShape(18.dp)) {
                    Image(
                        bitmap = export.bitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.account_ui_vault_key_qr_desc),
                        modifier = Modifier.padding(12.dp).size(224.dp),
                    )
                }
                Text(
                    stringResource(R.string.account_ui_vault_export_hint),
                    style = MaterialTheme.typography.bodySmall,
                )
                SelectionContainer {
                    Text(
                        export.encoded,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
                SecondaryButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(export.encoded))
                        copied = true
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (copied) R.string.account_ui_copied_to_clipboard else R.string.account_ui_copy_key)) }
            }
        },
        confirmButton = { PrimaryButton(onClick = onDismiss) { Text(stringResource(R.string.account_ui_done)) } },
    )
}

@Composable
private fun VaultImportDialog(
    activityProvider: () -> Activity?,
    onImportKey: suspend (String) -> String,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val cameraAccessOffMsg = stringResource(R.string.account_ui_camera_access_off)
    val dialogScope = rememberCoroutineScope()
    var mode by remember { mutableIntStateOf(0) }
    var keyText by remember { mutableStateOf("") }
    var showKey by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    var scanError by remember { mutableStateOf<String?>(null) }
    var successText by remember { mutableStateOf<String?>(null) }
    var scanGeneration by remember { mutableIntStateOf(0) }
    var cameraGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }

    DisposableEffect(Unit) {
        val window = activityProvider()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraGranted = granted
        if (!granted) scanError = cameraAccessOffMsg
    }

    fun startImport(raw: String) {
        dialogScope.launch {
            if (busy) return@launch
            busy = true
            errorText = null
            scanError = null
            successText = null
            try {
                successText = onImportKey(raw)
                keyText = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorText = resolveAccountError(context, e)
                scanGeneration++
            } finally {
                busy = false
            }
        }
    }

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(0.94f).fillMaxHeight(0.9f),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.account_ui_import_vault_key_title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    QuietButton(enabled = !busy, onClick = onDismiss) { Text(stringResource(R.string.account_ui_close)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterPill(selected = mode == 0, onClick = { mode = 0 }, label = { Text(stringResource(R.string.account_ui_paste_text)) })
                    FilterPill(selected = mode == 1, onClick = { mode = 1 }, label = { Text(stringResource(R.string.account_ui_scan_qr_code)) })
                }
                successText?.let { InlineNotice(it, error = false) }
                errorText?.let { InlineNotice(it, error = true) }

                if (mode == 0) {
                    Column(
                        Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Text(
                            stringResource(R.string.account_ui_vault_import_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        WhaleTextField(
                            value = keyText,
                            onValueChange = { keyText = it },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(stringResource(R.string.account_ui_vault_key_base64url_label)) },
                            singleLine = true,
                            enabled = !busy,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                            trailingIcon = {
                                QuietButton(onClick = { showKey = !showKey }) { Text(stringResource(if (showKey) R.string.account_ui_hide else R.string.account_ui_show)) }
                            },
                        )
                        PrimaryButton(
                            enabled = keyText.isNotBlank() && !busy,
                            onClick = { startImport(keyText) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Text(stringResource(R.string.account_ui_import_key_and_restore))
                        }
                    }
                } else if (successText == null) {
                    scanError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (cameraGranted) {
                        Box(
                            Modifier.fillMaxWidth().weight(1f).heightIn(min = 200.dp).clip(RoundedCornerShape(18.dp)),
                        ) {
                            key(scanGeneration) {
                                QrScanner(
                                    onToken = { scanned -> startImport(scanned.raw) },
                                    onError = { message ->
                                        dialogScope.launch {
                                            if (scanError != message) scanError = message
                                        }
                                    },
                                    modifier = Modifier.fillMaxSize(),
                                    rawOnly = true,
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            QuietButton(enabled = !busy, onClick = { scanGeneration++; scanError = null }) { Text(stringResource(R.string.account_ui_restart_camera)) }
                            QuietButton(enabled = !busy, onClick = { mode = 0 }) { Text(stringResource(R.string.account_ui_paste_instead)) }
                        }
                    } else {
                        Column(
                            Modifier.fillMaxWidth().weight(1f),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(stringResource(R.string.account_ui_camera_permission_needed))
                            PrimaryButton(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) { Text(stringResource(R.string.account_ui_allow_camera)) }
                            QuietButton(onClick = { mode = 0 }) { Text(stringResource(R.string.account_ui_paste_key_instead)) }
                        }
                    }
                } else {
                    Column(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                    ) {
                        PrimaryButton(
                            onClick = { successText = null; scanError = null; scanGeneration++ },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.account_ui_scan_another_key)) }
                        SecondaryButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.account_ui_done)) }
                    }
                }
            }
        }
    }
}

internal fun createVaultQrBitmap(content: String, sizePx: Int = 720): Bitmap {
    val hints = mapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 1)
    val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
    val width = matrix.width
    val height = matrix.height
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        for (x in 0 until width) {
            pixels[y * width + x] = if (matrix[x, y]) 0xFF102A56.toInt() else 0xFFFFFFFF.toInt()
        }
    }
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
    return bitmap
}

private fun buildDefaultPairingVault(
    context: Context,
    accountStore: AccountStore,
    api: AccountAPI,
): PairingVault {
    val cipher = AndroidKeystoreCipher()
    val accountPrefs = SharedPreferencesKeyValuePrefs(
        context.getSharedPreferences("whale.account.v1", Context.MODE_PRIVATE),
    )
    val hostPrefs = SharedPreferencesKeyValuePrefs(
        context.getSharedPreferences("whale.host.v1", Context.MODE_PRIVATE),
    )
    val secrets = EncryptedHostSecretVault(hostPrefs, cipher)
    return PairingVault(
        transport = SessionBoundVaultTransport(
            api = api,
            gate = object : AccountSessionGate {
                override suspend fun token(): String? = accountStore.sessionToken
            },
        ),
        keys = EncryptedVaultKeyStore(accountPrefs, cipher),
        credentials = HostCredentialVault(null, secrets),
        origins = PrefsPairingOriginStore(hostPrefs, "origin"),
        deletions = PrefsPairingDeletionStore(accountPrefs),
        accountScope = { accountStore.user?.id },
    )
}

private fun buildDefaultHostLedger(context: Context): HostLedger {
    val prefs = SharedPreferencesKeyValuePrefs(
        context.getSharedPreferences("whale.host.v1", Context.MODE_PRIVATE),
    )
    val secrets = EncryptedHostSecretVault(prefs, AndroidKeystoreCipher())
    return HostLedger(prefs, secrets, PrefsPairingOriginStore(prefs, "origin"))
}

private fun syncActiveHostCredentials(context: Context, ledger: HostLedger): PairedHost? {
    val active = ledger.active
    val hostPrefs = context.getSharedPreferences("whale.host.v1", Context.MODE_PRIVATE)
    if (active == null) {
        CredentialStore(context).clear()
        CoreContainer.writeStandalonePreferences(hostPrefs, null, null)
        return null
    }
    val standaloneBinding = active.standaloneBindingOrNull()
    CoreContainer.writeStandalonePreferences(hostPrefs, standaloneBinding, active.standaloneLanOrigin())
    if (standaloneBinding == null) {
        hostPrefs.edit().putString("origin", active.origin).apply()
    }
    val token = ledger.token(active.id)
    if (token.isNullOrBlank()) return active
    if (active.standaloneSessionState() is dev.dsh.whale.core.StandaloneSessionState.Blocked) {
        CredentialStore(context).clear()
        return active
    }
    CredentialStore(context).save(
        DeviceCredential(
            token,
            active.deviceId.ifEmpty { "unknown" },
            "android-keystore",
            standaloneBinding?.publicOrigin ?: active.origin,
            relayProvider = active.relayProvider,
            publicOrigin = active.publicOrigin,
            routeId = active.routeId,
            relayPin = active.relayPin,
        ),
    )
    return active
}
