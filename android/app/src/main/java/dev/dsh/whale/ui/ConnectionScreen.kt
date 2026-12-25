package dev.dsh.whale.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.CoreContainer
import dev.dsh.whale.core.BootstrapToken
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.PairingOutcome
import dev.dsh.whale.core.PairingService
import dev.dsh.whale.core.parse
import dev.dsh.whale.platform.QrScanner
import dev.dsh.whale.security.DeviceCredential
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

@Composable
fun ConnectionScreen(
    core: CoreContainer,
    modifier: Modifier = Modifier,
    onPaired: suspend (PairingOutcome, String?) -> Unit = { _, _ -> },
    onPreparePairing: suspend (String?) -> Unit = {},
    onSwitchOrigin: (String) -> Unit = { core.origin = it; core.bridge.restart() },
    onUnpaired: () -> Unit = { core.credentials.clear(); core.bridge.reconnectNow("device unpaired") },
) {
    val link by core.bridge.link.collectAsState()
    val records by core.log.records.collectAsState()
    val scope = rememberCoroutineScope()
    var origin by remember { mutableStateOf(core.origin) }
    var token by remember { mutableStateOf("") }
    var credential by remember { mutableStateOf(core.credentials.load(core.origin)) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var scanner by remember { mutableStateOf(false) }
    var diagnostics by remember { mutableStateOf(false) }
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
                parsed.origin?.let {
                    onSwitchOrigin(it)
                    origin = it
                }
                if ((core.bridge.link.value as? LinkState.Live)?.paired == true) throw IllegalStateException(alreadyPairedMsg)
                if (core.bridge.link.value !is LinkState.Live || (core.bridge.link.value as? LinkState.Live)?.paired != false) {
                    withTimeout(12_000) { core.bridge.link.first { it is LinkState.Live && !it.paired } }
                }
                onPreparePairing(parsed.relayOrigin)
                val previousCredential = core.credentials.load(core.origin)
                try {
                    val outcome = PairingService.pair(core.bridge, token, core.identity, core.log)
                    core.credentials.save(DeviceCredential(outcome.deviceToken, outcome.deviceId, outcome.signerKind.wireName, core.origin))
                    credential = core.credentials.load(core.origin)
                    onPaired(outcome, parsed.relayOrigin)
                    token = ""
                    core.bridge.reconnectNow("pairing completed")
                } catch (cancel: CancellationException) {
                    if (previousCredential == null) core.credentials.clear() else core.credentials.save(previousCredential)
                    credential = previousCredential
                    throw cancel
                } catch (failure: Exception) {
                    if (previousCredential == null) core.credentials.clear() else core.credentials.save(previousCredential)
                    credential = previousCredential
                    core.bridge.reconnectNow("pairing follow-up rolled back")
                    core.log.write("VAULT", "pairing follow-up failed: ${failure.javaClass.simpleName}")
                    throw failure
                }
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                error = failure.message ?: pairingFailedMsg
            } finally {
                busy = false
            }
        }
    }

    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanner = true else error = cameraPermissionMsg
    }

    Box(modifier.fillMaxSize().imePadding()) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                StatusPill(link.label, link.color)
                if (credential != null) StatusPill(stringResource(R.string.connection_paired), MaterialTheme.colorScheme.primary)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { diagnostics = true }) { Text(stringResource(R.string.connection_log)) }
            }
            Text(stringResource(R.string.connection_subtitle), style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.connection_subtitle_detail), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

            SectionCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.connection_host_origin), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(value = origin, onValueChange = { origin = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, label = { Text(stringResource(R.string.connection_origin_hint)) }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    Text(stringResource(R.string.connection_origin_append_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = {
                        runCatching { onSwitchOrigin(origin) }.onSuccess {
                            credential = core.credentials.load(core.origin)
                        }.onFailure { error = it.message }
                    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connection_apply_reconnect)) }
                }
            }

            SectionCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(R.string.connection_pairing_devices), style = MaterialTheme.typography.titleMedium)
                    if (credential != null) {
                        Text(stringResource(R.string.connection_device_label, credential?.deviceId.orEmpty()), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                        Text(credential?.signerKind.orEmpty(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        OutlinedButton(enabled = !busy, onClick = {
                            onUnpaired()
                            credential = core.credentials.load(core.origin)
                            origin = core.origin
                        }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connection_unpair_phone)) }
                    } else {
                        OutlinedTextField(value = token, onValueChange = { token = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, visualTransformation = PasswordVisualTransformation(), label = { Text(stringResource(R.string.connection_token_label)) })
                        Button(enabled = !busy && token.isNotBlank(), onClick = ::pair, modifier = Modifier.fillMaxWidth()) {
                            if (busy) CircularProgressIndicator(Modifier.height(20.dp)) else Text(stringResource(R.string.connection_pair_phone))
                        }
                        OutlinedButton(enabled = !busy, onClick = { cameraPermission.launch(Manifest.permission.CAMERA) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.connection_scan_qr)) }
                    }
                }
            }

            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            SectionCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.connection_title), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.connection_origin_value, core.origin), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    Text(stringResource(R.string.connection_traffic, core.log.traffic.receivedBytes, core.log.traffic.sentBytes), style = MaterialTheme.typography.bodySmall)
                    if (link is LinkState.Retrying) Text(stringResource(R.string.connection_reconnect_attempt, (link as LinkState.Retrying).attempt, (link as LinkState.Retrying).reason), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    if (scanner) AlertDialog(onDismissRequest = { scanner = false }, confirmButton = {}, dismissButton = { TextButton(onClick = { scanner = false }) { Text(stringResource(R.string.connection_cancel)) } }, title = { Text(stringResource(R.string.connection_scan_qr_title)) }, text = {
        Box(Modifier.fillMaxWidth().height(360.dp)) {
            QrScanner(onToken = { parsed ->
                token = parsed.token
                parsed.origin?.let {
                    origin = it
                    runCatching { onSwitchOrigin(it) }.onSuccess {
                        credential = core.credentials.load(core.origin)
                    }.onFailure { failure -> error = failure.message }
                }
                scanner = false
            }, onError = { error = it })
        }
    })
    if (diagnostics) AlertDialog(onDismissRequest = { diagnostics = false }, confirmButton = { TextButton(onClick = { diagnostics = false }) { Text(stringResource(R.string.connection_close)) } }, title = { Text(stringResource(R.string.connection_frame_log)) }, text = {
        LazyColumn(Modifier.height(420.dp)) {
            items(records.asReversed()) { record ->
                Text("${record.tag}  ${record.message}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(vertical = 4.dp))
                HorizontalDivider()
            }
        }
    })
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
    is LinkState.Live -> if (paired) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.tertiary
    LinkState.Connecting -> MaterialTheme.colorScheme.primary
    is LinkState.Retrying -> MaterialTheme.colorScheme.tertiary
    is LinkState.Failed -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
