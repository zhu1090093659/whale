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
import dev.dsh.whale.AddHostIssue
import dev.dsh.whale.AndroidServices
import dev.dsh.whale.CoreContainer
import dev.dsh.whale.PairingAddressRequired
import dev.dsh.whale.PairingAttemptHooks
import dev.dsh.whale.PairingHostSnapshot
import dev.dsh.whale.PairingLinkUnavailable
import dev.dsh.whale.R
import dev.dsh.whale.account.HostQuota
import dev.dsh.whale.account.HostQuotaException
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.additionalHostIssue
import dev.dsh.whale.awaitPairingLink
import dev.dsh.whale.core.ActiveRoute
import dev.dsh.whale.core.DirectDiagnostic
import dev.dsh.whale.core.DirectStatusCode
import dev.dsh.whale.core.NatMappingBehavior
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.RouteMode
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.core.PairingService
import dev.dsh.whale.core.parse
import dev.dsh.whale.platform.QrScanner
import dev.dsh.whale.runPairingAttempt
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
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
import dev.dsh.whale.withPrivateRelay
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

private val RouteMode.labelRes: Int
    get() = when (this) {
        RouteMode.AUTO -> R.string.connection_route_auto
        RouteMode.LAN_ONLY -> R.string.connection_route_lan_only
        RouteMode.DIRECT_ONLY -> R.string.connection_route_direct_only
        RouteMode.RELAY_ONLY -> R.string.connection_route_relay_only
        RouteMode.CURRENT_ONLY -> R.string.connection_route_current_only
    }

@Composable
private fun directDiagnosticLabel(diagnostic: DirectDiagnostic): String {
    val statusText = stringResource(
        when (diagnostic.code) {
            DirectStatusCode.UDP_ACTIVE -> R.string.connection_direct_udp_active
            DirectStatusCode.PROBING -> R.string.connection_direct_probing
            DirectStatusCode.CAPABILITY_MISSING -> R.string.connection_direct_capability_missing
            DirectStatusCode.HOST_POLICY_OFF -> R.string.connection_direct_host_off
            DirectStatusCode.HOST_POLICY_LAN_ONLY -> R.string.connection_direct_host_lan
            DirectStatusCode.BACKGROUND_PAUSED -> R.string.connection_direct_background
            DirectStatusCode.LOW_POWER_PAUSED -> R.string.connection_direct_low_power
            DirectStatusCode.ROUTE_MODE_RESTRICTED -> R.string.connection_direct_restricted
            DirectStatusCode.NO_SIGNALING_PATH -> R.string.connection_direct_no_signaling
            DirectStatusCode.NO_LAN_CANDIDATE -> R.string.connection_direct_no_lan
            DirectStatusCode.NO_PUBLIC_IPV6 -> R.string.connection_direct_no_ipv6
            DirectStatusCode.STUN_DNS_FAILED -> R.string.connection_direct_stun_dns
            DirectStatusCode.STUN_TIMEOUT -> R.string.connection_direct_stun_timeout
            DirectStatusCode.STUN_UNROUTABLE -> R.string.connection_direct_stun_unroutable
            DirectStatusCode.SYMMETRIC_NAT_BACKOFF -> R.string.connection_direct_symmetric_backoff
            DirectStatusCode.EXCHANGE_FAILED -> R.string.connection_direct_exchange_failed
            DirectStatusCode.UDP_SEND_FAILED -> R.string.connection_direct_send_failed
            DirectStatusCode.PROBE_TIMEOUT -> R.string.connection_direct_probe_timeout
            DirectStatusCode.AUTH_REJECTED -> R.string.connection_direct_auth_rejected
            DirectStatusCode.MAPPING_EXPIRED -> R.string.connection_direct_mapping_expired
            DirectStatusCode.UDP_CONGESTED -> R.string.connection_direct_congested
        },
    )
    val natRes = when (diagnostic.natBehavior) {
        NatMappingBehavior.CONE -> R.string.connection_nat_cone
        NatMappingBehavior.LINEAR_SYMMETRIC -> R.string.connection_nat_linear
        NatMappingBehavior.RANDOM_SYMMETRIC -> R.string.connection_nat_random
        NatMappingBehavior.UNKNOWN, NatMappingBehavior.SINGLE_SAMPLE -> null
    }
    return if (natRes != null) "$statusText · ${stringResource(natRes)}" else statusText
}

@Composable
internal fun RouteDetails(route: ActiveRoute?, mode: RouteMode, onMode: (RouteMode) -> Unit) {
    var choosingRoute by remember { mutableStateOf(false) }
    Box {
        ListRow(stringResource(R.string.connection_route_mode), icon = WhaleIcons.Host,
            value = stringResource(mode.labelRes), chevron = true,
            subtitle = if (mode == RouteMode.AUTO) null else stringResource(R.string.connection_route_limit),
            onClick = { choosingRoute = true })
        WhaleMenu(expanded = choosingRoute, onDismissRequest = { choosingRoute = false }) {
            RouteMode.entries.forEach { option ->
                WhaleMenuItem(label = stringResource(option.labelRes), checked = option == mode,
                    enabled = route != null || option == RouteMode.AUTO, onClick = {
                        choosingRoute = false
                        onMode(option)
                    })
            }
        }
    }
    RowDivider(49.dp)
    route?.let { active ->
        val label = when {
            active.carrier == "quic" -> R.string.connection_route_quic
            active.carrier == "udp" -> R.string.connection_route_udp
            active.carrier == "tcp" -> R.string.connection_route_tcp
            active.carrier == "region" -> R.string.connection_route_edge
            active.tier == 0 -> R.string.connection_route_lan
            active.tier == 1 -> R.string.connection_route_direct
            else -> R.string.connection_route_relay
        }
        val security = if (active.encrypted) R.string.connection_route_sealed else R.string.connection_route_legacy
        ListRow(stringResource(R.string.connection_route_kind), icon = WhaleIcons.Permission,
            subtitle = stringResource(security), value = stringResource(label))
        RowDivider(49.dp)
        val elapsed = active.roundTripMs
        ListRow(stringResource(if (elapsed == null) R.string.connection_route_handshake else R.string.connection_route_delay),
            icon = WhaleIcons.Refresh, value = stringResource(R.string.connection_route_ms, elapsed ?: active.handshakeMs))
        RowDivider(49.dp)
        active.directDiagnostic?.let { diag ->
            ListRow(
                stringResource(R.string.connection_route_direct_status),
                icon = WhaleIcons.Permission,
                value = directDiagnosticLabel(diag),
            )
            RowDivider(49.dp)
        }
        ListRow(stringResource(R.string.connection_route_count), icon = WhaleIcons.Host, value = active.directCandidates.toString())
        RowDivider(49.dp)
    }
}

@Composable
fun ConnectionScreen(
    core: CoreContainer,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onPaired: suspend (PairingOutcome, String?) -> Unit = { _, _ -> },
    onPreparePairing: suspend (String?) -> Unit = {},
    onSwitchOrigin: (String) -> Unit = { core.origin = it; core.bridge.restart() },
    onUnpaired: () -> Unit = { core.credentials.clear(); core.bridge.stop() },
    pairingHooks: PairingAttemptHooks? = null,
    onAddHost: (() -> Unit)? = null,
    officialUsed: Int = 0,
) {
    val link by core.bridge.link.collectAsState()
    val route by core.bridge.route.collectAsState()
    val mode by core.bridge.routeMode.collectAsState()
    val routeError = stringResource(R.string.connection_route_unavailable)
    val records by core.log.records.collectAsState()
    var credential by remember { mutableStateOf(core.credentials.load()) }
    var origin by remember {
        mutableStateOf(if (credential == null && core.snapshotRoutes().isPlaceholder) "" else core.origin)
    }
    var customStun by remember { mutableStateOf(core.customStunServersRaw) }
    var error by remember { mutableStateOf<String?>(null) }
    var diagnostics by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    var confirmUnpair by remember { mutableStateOf(false) }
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
                            val address = route?.origin ?: core.origin.takeUnless { credential == null && core.snapshotRoutes().isPlaceholder }
                            if (address != null) Text(address, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (credential != null) {
                            IconAction(WhaleIcons.Refresh, stringResource(R.string.session_reconnect), { core.bridge.reconnectNow("connection screen") })
                        }
                    }
                    val message = link.gatewayStatus?.let { stringResource(R.string.connection_gateway_unavailable, it) }
                        ?: (link as? LinkState.Retrying)?.let {
                            stringResource(R.string.connection_reconnect_attempt, it.attempt, it.reason)
                        }
                    if (message != null) {
                        Text(
                            message, style = MaterialTheme.typography.bodySmall,
                            color = colors.warning, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        )
                    }
                }

                error?.let { NoticeBanner(it, tone = NoticeTone.Error, dismissDescription = stringResource(R.string.session_dismiss_message), onDismiss = { error = null }) }

                val paired = credential
                if (paired == null) {
                    PairingCard(
                        officialUsed = officialUsed,
                        hooks = pairingHooks ?: fallbackPairingHooks(core, onSwitchOrigin, onPreparePairing, onPaired),
                        onFailure = { core.log.write("VAULT", "pairing failed: ${it.javaClass.simpleName}") },
                        onSuccess = { credential = core.credentials.load(); origin = core.origin },
                    )
                } else {
                    ListGroup(title = stringResource(R.string.connection_pairing_devices)) {
                        ListRow(stringResource(R.string.connection_device), icon = WhaleIcons.Permission, subtitle = paired.deviceId, monoSubtitle = true, trailing = { MetaTag(stringResource(R.string.connection_paired), emphasized = true) })
                        RowDivider(49.dp)
                        ListRow(stringResource(R.string.connection_signer), icon = WhaleIcons.Vault, value = paired.signerKind)
                        RowDivider(49.dp)
                        if (onAddHost != null) {
                            ListRow(stringResource(R.string.host_add), icon = WhaleIcons.Add, iconHue = colors.accent, chevron = true, onClick = onAddHost)
                            RowDivider(49.dp)
                        }
                        ListRow(stringResource(R.string.connection_unpair_phone), icon = WhaleIcons.Unlink, danger = true, onClick = { confirmUnpair = true })
                    }
                }

                ListGroup(title = stringResource(R.string.connection_details)) {
                    if (paired != null) {
                        RouteDetails(route, mode) { option ->
                            error = if (core.bridge.selectRouteMode(option)) null else routeError
                        }
                    }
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
                        WhaleTextField(
                            value = customStun, onValueChange = { customStun = it }, modifier = Modifier.fillMaxWidth(), singleLine = true,
                            label = { Text(stringResource(R.string.connection_stun_label)) },
                            supportingText = { Text(stringResource(R.string.connection_stun_note)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        )
                        SecondaryButton(onClick = {
                            core.customStunServersRaw = customStun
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
    if (diagnostics) AlertDialog(onDismissRequest = { diagnostics = false }, confirmButton = { QuietButton(onClick = { diagnostics = false }) { Text(stringResource(R.string.connection_close)) } }, title = { Text(stringResource(R.string.connection_frame_log)) }, text = {
        LazyColumn(Modifier.height(420.dp)) {
            items(records.asReversed()) { record ->
                Text("${record.tag}  ${record.message}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 4.dp))
                HorizontalDivider()
            }
        }
    })
}

@Composable
internal fun AddHostScreen(services: AndroidServices, onBack: () -> Unit, onAdded: () -> Unit) {
    val revision by services.hosts.revision.collectAsState()
    val hosts = remember(revision) { services.hosts.hosts }
    Column(Modifier.fillMaxSize().background(WhaleTheme.colors.canvas).navigationBarsPadding().imePadding()) {
        WhaleTopBar(stringResource(R.string.host_add), onBack = onBack, backDescription = stringResource(R.string.settings_back))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                PairingCard(
                    hooks = services.pairingAttemptHooks(), existingHosts = hosts,
                    onFailure = { services.core.log.write("VAULT", "pairing failed: ${it.javaClass.simpleName}") },
                    onSuccess = onAdded,
                )
            }
        }
    }
}

@Composable
internal fun PairingCard(
    hooks: PairingAttemptHooks,
    existingHosts: List<PairedHost> = emptyList(),
    officialUsed: Int = existingHosts.count(HostQuota::usesOfficial),
    onFailure: (Throwable) -> Unit,
    onSuccess: () -> Unit,
) {
    val colors = WhaleTheme.colors
    val scope = rememberCoroutineScope()
    var token by remember { mutableStateOf("") }
    var scanner by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var manualEntry by remember { mutableStateOf(false) }
    var relayInput by remember { mutableStateOf("") }
    val relayInvalid = stringResource(R.string.host_invalid_relay)
    val quotaMessage = stringResource(R.string.account_ui_err_host_quota)
    val addressRequired = stringResource(R.string.host_link_required)
    val duplicateHost = stringResource(R.string.host_duplicate)
    val invalidTokenMsg = stringResource(R.string.connection_error_invalid_token)
    val alreadyPairedMsg = stringResource(R.string.connection_error_already_paired)
    val pairingFailedMsg = stringResource(R.string.connection_error_pairing_failed)
    val gatewayMessage = stringResource(R.string.connection_gateway_unavailable)
    val unavailable = stringResource(R.string.session_link_failed)
    val cameraPermissionMsg = stringResource(R.string.connection_error_camera_permission)

    fun pair(rawInput: String? = null) {
        val input = rawInput ?: token
        if (busy || input.isBlank()) return
        busy = true
        error = null
        scope.launch {
            try {
                val ticket = BootstrapToken.parse(input) ?: throw IllegalArgumentException(invalidTokenMsg)
                val parsed = if (rawInput != null) ticket else ticket.withPrivateRelay(relayInput)
                    ?: throw IllegalArgumentException(relayInvalid)
                if (existingHosts.isNotEmpty()) when (additionalHostIssue(parsed, existingHosts)) {
                    AddHostIssue.MISSING_ADDRESS -> throw IllegalArgumentException(addressRequired)
                    AddHostIssue.ALREADY_PAIRED -> throw IllegalArgumentException(duplicateHost)
                    null -> Unit
                }
                runPairingAttempt(
                    rawToken = input,
                    parsed = parsed,
                    alreadyPairedMessage = alreadyPairedMsg,
                    hooks = hooks,
                )
                token = ""
                onSuccess()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Throwable) {
                error = when (failure) {
                    is HostQuotaException -> quotaMessage
                    is PairingAddressRequired -> addressRequired
                    is PairingLinkUnavailable -> failure.gatewayStatus?.let { gatewayMessage.format(it) } ?: unavailable
                    else -> failure.message ?: pairingFailedMsg
                }
                onFailure(failure)
            } finally {
                busy = false
            }
        }
    }

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanner = true else error = cameraPermissionMsg
    }

    error?.let { NoticeBanner(it, tone = NoticeTone.Error, dismissDescription = stringResource(R.string.session_dismiss_message), onDismiss = { error = null }) }
    SectionCard {
        Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            IconTile(WhaleIcons.QrCode, hue = colors.accent, size = 56.dp)
            Text(stringResource(R.string.connection_pair_phone), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(if (existingHosts.isEmpty()) R.string.connection_pair_hint else R.string.host_pair_hint), style = MaterialTheme.typography.bodySmall, color = colors.textMuted, textAlign = TextAlign.Center)
            Text(stringResource(R.string.host_quota, officialUsed, HostQuota.OFFICIAL_LIMIT),
                style = MaterialTheme.typography.bodySmall, color = colors.textMuted, textAlign = TextAlign.Center)
            PrimaryButton(enabled = !busy, onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }, modifier = Modifier.fillMaxWidth()) {
                ButtonLabel(stringResource(R.string.connection_scan_qr), WhaleIcons.QrCode)
            }
            if (manualEntry || token.isNotEmpty()) {
                WhaleTextField(
                    value = token, onValueChange = { token = it }, enabled = !busy, modifier = Modifier.fillMaxWidth(), singleLine = true,
                    visualTransformation = PasswordVisualTransformation(), label = { Text(stringResource(R.string.connection_token_label)) },
                )
                WhaleTextField(
                    value = relayInput, onValueChange = { relayInput = it }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(stringResource(R.string.host_private_relay)) },
                    supportingText = { Text(stringResource(R.string.host_private_relay_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                )
                SecondaryButton(enabled = !busy && token.isNotBlank(), onClick = { pair() }, modifier = Modifier.fillMaxWidth()) {
                    ButtonLabel(stringResource(R.string.connection_pair_phone), busy = busy)
                }
            } else {
                QuietButton(onClick = { manualEntry = true }) { Text(stringResource(R.string.connection_enter_manually)) }
            }
        }
    }
    if (scanner) AlertDialog(onDismissRequest = { scanner = false }, confirmButton = {}, dismissButton = { QuietButton(onClick = { scanner = false }) { Text(stringResource(R.string.connection_cancel)) } }, title = { Text(stringResource(R.string.connection_scan_qr_title)) }, text = {
        Box(Modifier.fillMaxWidth().height(360.dp)) {
            QrScanner(onToken = { scanned ->
                scanner = false
                token = scanned.raw
                pair(scanned.raw)
            }, onError = { error = it })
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
    override fun setPairingBootstrapToken(token: String?) = core.bridge.setPairingBootstrapToken(token)
    override fun applyPairingRoute(parsed: BootstrapToken) {
        if (parsed.candidates.isNotEmpty() || parsed.relayOrigin != null) {
            core.updatePairingRoutes(parsed.directOrigins, parsed.relayOrigin)
        }
        core.credentials.clear()
        parsed.origin?.let { onSwitchOrigin(it) } ?: core.bridge.restart()
    }
    override suspend fun awaitLive(timeoutMillis: Long): LinkState.Live =
        core.bridge.link.awaitPairingLink(timeoutMillis)
    override suspend fun preparePairing(parsed: BootstrapToken) = onPreparePairing(parsed.relayOrigin)
    override suspend fun pair(rawToken: String): PairingOutcome =
        PairingService.pair(core.bridge, rawToken, core.identity, core.log)
    override fun persistPairedCredential(outcome: PairingOutcome) {
        core.credentials.save(DeviceCredential(outcome.deviceToken, outcome.deviceId, outcome.signerKind.wireName, core.origin))
    }
    override suspend fun onPaired(outcome: PairingOutcome, relayOrigin: String?) = onPaired(outcome, relayOrigin)
    override fun reconnectAfterPairing() {
        core.bridge.reconnectNow("pairing completed")
    }
    override fun restore(snapshot: PairingHostSnapshot) {
        core.restoreRoutes(snapshot.routes)
        val previous = snapshot.credential
        if (previous != null) core.credentials.save(previous) else core.credentials.clear()
        if (previous != null) core.bridge.restart() else core.bridge.stop()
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
