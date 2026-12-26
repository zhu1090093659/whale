package dev.dsh.whale.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.CoreContainer
import dev.dsh.whale.PairingAttemptHooks
import dev.dsh.whale.PairingHostSnapshot
import dev.dsh.whale.R
import dev.dsh.whale.runPairingAttempt
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.core.PairingService
import dev.dsh.whale.core.parse
import dev.dsh.whale.platform.QrScanner
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.components.WhaleTopBar
import dev.dsh.whale.ui.session.FoldChevron
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

@Composable
fun ConnectionScreen(
    core: CoreContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onPaired: suspend (PairingOutcome, String?) -> Unit = { _, _ -> },
    onPreparePairing: suspend (String?) -> Unit = {},
    onSwitchOrigin: (String) -> Unit = { core.origin = it; core.bridge.restart() },
    onUnpaired: () -> Unit = { core.credentials.clear(); core.bridge.reconnectNow("device unpaired") },
    pairingHooks: PairingAttemptHooks? = null,
) {
    val link by core.bridge.link.collectAsState()
    val records by core.log.records.collectAsState()
    val scope = rememberCoroutineScope()
    var origin by remember { mutableStateOf(core.origin) }
    var token by remember { mutableStateOf("") }
    var credential by remember { mutableStateOf(core.credentials.load()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var scanner by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
    var manualEntry by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
    val invalidTokenMsg = stringResource(R.string.connection_error_invalid_token)
    val alreadyPairedMsg = stringResource(R.string.connection_error_already_paired)
    val pairingFailedMsg = stringResource(R.string.connection_error_pairing_failed)
    val cameraPermissionMsg = stringResource(R.string.connection_error_camera_permission)

    fun pair() {
        if (busy || token.isBlank()) return
        busy = true
        error = null
        scope.launch {
            try {
                val parsed = BootstrapToken.parse(token) ?: throw IllegalArgumentException(invalidTokenMsg)
                runPairingAttempt(
                    rawToken = token,
                    parsed = parsed,
                    alreadyPairedMessage = alreadyPairedMsg,
                    hooks = pairingHooks ?: fallbackPairingHooks(core, onSwitchOrigin, onPreparePairing, onPaired),
                )
                token = ""
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                error = failure.message ?: pairingFailedMsg
                core.log.write("VAULT", "pairing failed: ${failure.javaClass.simpleName}")
            } finally {
                credential = core.credentials.load()
                origin = core.origin
                core.bridge.setPairingBootstrapToken(null)
                busy = false
            }
        }
    }

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanner = true else error = cameraPermissionMsg
    }

    val colors = WhaleTheme.colors
    Column(modifier.fillMaxSize().background(colors.canvas).navigationBarsPadding().imePadding()) {
        WhaleTopBar(title = stringResource(R.string.settings_connection_and_pairing), onBack = onBack, backDescription = stringResource(R.string.settings_back))
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                SectionCard {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        IconTile(WhaleIcons.Host, hue = link.color, size = 48.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                                StatusDot(link.color, live = link == LinkState.Connecting || link is LinkState.Retrying)
                                Text(link.label, style = MaterialTheme.typography.titleMedium)
                            }
                            Text(core.origin, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        IconAction(WhaleIcons.Refresh, stringResource(R.string.session_reconnect), { core.bridge.reconnectNow("connection screen") })
                    }
                    (link as? LinkState.Retrying)?.let { retry ->
                        Text(
                            stringResource(R.string.connection_reconnect_attempt, retry.attempt, retry.reason), style = MaterialTheme.typography.bodySmall,
                            color = colors.warning, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        )
                    }
                }

                error?.let { NoticeBanner(it, tone = NoticeTone.Error, dismissDescription = stringResource(R.string.session_dismiss_message), onDismiss = { error = null }) }

                val paired = credential
                if (paired == null) {
                    SectionCard {
                        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            IconTile(WhaleIcons.QrCode, hue = colors.accent, size = 56.dp)
                            Text(stringResource(R.string.connection_pair_phone), style = MaterialTheme.typography.titleLarge)
                            Text(stringResource(R.string.connection_pair_hint), style = MaterialTheme.typography.bodySmall, color = colors.textMuted, textAlign = TextAlign.Center)
                            PrimaryButton(enabled = !busy, onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }, modifier = Modifier.fillMaxWidth()) {
                                ButtonLabel(stringResource(R.string.connection_scan_qr), WhaleIcons.QrCode)
                            }
                            if (manualEntry || token.isNotEmpty()) {
                                WhaleTextField(
                                    value = token, onValueChange = { token = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                                    visualTransformation = PasswordVisualTransformation(), label = { Text(stringResource(R.string.connection_token_label)) },
                                )
                                SecondaryButton(enabled = !busy && token.isNotBlank(), onClick = ::pair, modifier = Modifier.fillMaxWidth()) {
                                    ButtonLabel(stringResource(R.string.connection_pair_phone), busy = busy)
                                }
                            } else {
                                QuietButton(onClick = { manualEntry = true }) { Text(stringResource(R.string.connection_enter_manually)) }
                            }
                        }
                    }
                } else {
                    ListGroup(title = stringResource(R.string.connection_pairing_devices)) {
                        ListRow(stringResource(R.string.connection_device), icon = WhaleIcons.Permission, subtitle = paired.deviceId, monoSubtitle = true, trailing = { MetaTag(stringResource(R.string.connection_paired), emphasized = true) })
                        RowDivider(49.dp)
                        ListRow(stringResource(R.string.connection_signer), icon = WhaleIcons.Vault, value = paired.signerKind)
                        RowDivider(49.dp)
                        ListRow(stringResource(R.string.connection_unpair_phone), icon = WhaleIcons.Unlink, danger = true, enabled = !busy, onClick = { confirmUnpair = true })
                    }
                }

                ListGroup(title = stringResource(R.string.connection_details)) {
                    ListRow(
                        stringResource(R.string.connection_traffic_label), icon = WhaleIcons.Jobs,
                        value = stringResource(R.string.connection_traffic_value, WireSize.text(core.log.traffic.receivedBytes), WireSize.text(core.log.traffic.sentBytes)),
                    )
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.connection_frame_log), icon = WhaleIcons.Log, chevron = true, onClick = { diagnostics = true })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.connection_host_origin), icon = WhaleIcons.Edit, onClick = { advanced = !advanced }, trailing = { FoldChevron(open = advanced, contentDescription = null) })
                    if (advanced) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        WhaleTextField(
                            value = origin, onValueChange = { origin = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(stringResource(R.string.connection_origin_hint)) },
                            supportingText = { Text(stringResource(R.string.connection_origin_append_note)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        )
                        SecondaryButton(onClick = {
                            runCatching { onSwitchOrigin(origin) }.onSuccess {
                                credential = core.credentials.load()
                            }.onFailure { error = it.message }
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connection_apply_reconnect)) }
                    }
                }
            }
        }
    }

    if (confirmUnpair) AlertDialog(
        onDismissRequest = { confirmUnpair = false },
        title = { Text(stringResource(R.string.connection_unpair_title)) },
        text = { Text(stringResource(R.string.connection_unpair_message)) },
        confirmButton = {
            QuietButton(onClick = {
                confirmUnpair = false
                onUnpaired()
                credential = core.credentials.load()
                origin = core.origin
            }) { Text(stringResource(R.string.connection_unpair_phone), color = WhaleTheme.colors.danger) }
        },
        dismissButton = { QuietButton(onClick = { confirmUnpair = false }) { Text(stringResource(R.string.connection_cancel)) } },
    )
    if (scanner) AlertDialog(onDismissRequest = { scanner = false }, confirmButton = {}, dismissButton = { QuietButton(onClick = { scanner = false }) { Text(stringResource(R.string.connection_cancel)) } }, title = { Text(stringResource(R.string.connection_scan_qr_title)) }, text = {
        Box(Modifier.fillMaxWidth().height(360.dp)) {
            QrScanner(onToken = { parsed ->
                token = parsed.token

                scanner = false
            }, onError = { error = it })
        }
    })
    if (diagnostics) AlertDialog(onDismissRequest = { diagnostics = false }, confirmButton = { QuietButton(onClick = { diagnostics = false }) { Text(stringResource(R.string.connection_close)) } }, title = { Text(stringResource(R.string.connection_frame_log)) }, text = {
        LazyColumn(Modifier.height(420.dp)) {
            items(records.asReversed()) { record ->
                Text("${record.tag}  ${record.message}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 4.dp))
                HorizontalDivider()
            }
        }
    })
}

private fun fallbackPairingHooks(
    core: CoreContainer,
    onSwitchOrigin: (String) -> Unit,
    onPreparePairing: suspend (String?) -> Unit,
    onPaired: suspend (PairingOutcome, String?) -> Unit,
): PairingAttemptHooks = object : PairingAttemptHooks {
    override fun snapshot(): PairingHostSnapshot = PairingHostSnapshot(
        routes = core.snapshotRoutes(),
        credential = core.credentials.load(),
        storeOrigin = core.origin,
        selectedSessionId = null,
        activeHostId = null,
    )
    override fun isLivePaired(): Boolean = (core.bridge.link.value as? LinkState.Live)?.paired == true
    override fun applyPairingRoute(parsed: BootstrapToken) {
        core.bridge.setPairingBootstrapToken(parsed.token)
        if (parsed.candidates.isNotEmpty() || parsed.relayOrigin != null) {
            core.updatePairingRoutes(parsed.directOrigins, parsed.relayOrigin)
        }
        core.credentials.clear()
        parsed.origin?.let { onSwitchOrigin(it) }
    }
    override suspend fun awaitLive(timeoutMillis: Long): LinkState.Live =
        withTimeout(timeoutMillis) { core.bridge.link.first { it is LinkState.Live } as LinkState.Live }
    override suspend fun preparePairing(relayOrigin: String?) = onPreparePairing(relayOrigin)
    override suspend fun pair(rawToken: String): PairingOutcome =
        PairingService.pair(core.bridge, rawToken, core.identity, core.log)
    override fun persistPairedCredential(outcome: PairingOutcome) {
        core.credentials.save(DeviceCredential(outcome.deviceToken, outcome.deviceId, outcome.signerKind.wireName, core.origin))
    }
    override suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?) = onPaired(outcome, relayOrigin)
    override fun reconnectAfterPairing() {
        core.bridge.setPairingBootstrapToken(null)
        core.bridge.reconnectNow("pairing completed")
    }
    override fun restore(snapshot: PairingHostSnapshot) {
        core.bridge.setPairingBootstrapToken(null)
        core.restoreRoutes(snapshot.routes)
        val previous = snapshot.credential
        if (previous != null) core.credentials.save(previous) else core.credentials.clear()
        core.bridge.restart()
    }
}

private val LinkState.label @Composable get() = when (this) {
    LinkState.Idle -> stringResource(R.string.connection_state_idle)
    LinkState.Connecting -> stringResource(R.string.connection_state_connecting)
    is LinkState.Live -> if (paired) stringResource(R.string.connection_state_live) else stringResource(R.string.connection_state_live_unpaired)
    is LinkState.Retrying -> stringResource(R.string.connection_state_retrying)
    is LinkState.Failed -> stringResource(R.string.connection_state_failed)
    LinkState.Closed -> stringResource(R.string.connection_state_closed)
}

private val LinkState.color @Composable get() = when (this) {
    is LinkState.Live -> if (paired) WhaleTheme.colors.success else WhaleTheme.colors.warning
    LinkState.Connecting, is LinkState.Retrying -> WhaleTheme.colors.warning
    is LinkState.Failed -> WhaleTheme.colors.danger
    else -> WhaleTheme.colors.textFaint
}
