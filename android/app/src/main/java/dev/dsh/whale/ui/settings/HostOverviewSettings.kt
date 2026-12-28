package dev.dsh.whale.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.dsh.whale.BuildConfig
import dev.dsh.whale.MainActivity
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.host.HostReadinessGate
import dev.dsh.whale.host.PushPreferenceTier
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.ops.DeviceSummary
import dev.dsh.whale.ops.DiagnosticsOpsStore
import dev.dsh.whale.platform.PushRegistrationState
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SwitchRow
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.ops.OpsPageFrame
import kotlinx.coroutines.launch

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
internal fun MultiHostOverviewSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val services = (context.applicationContext as? WhaleApplication)?.services
    val scope = rememberCoroutineScope()
    val revision by services?.hosts?.revision?.collectAsState() ?: remember { mutableStateOf(0L) }
    val overview by services?.hostOverview?.collectAsState() ?: remember { mutableStateOf(null) }
    val pushStates by services?.hostPushStatuses?.collectAsState() ?: remember { mutableStateOf(emptyMap()) }
    val hosts = remember(revision) { services?.hosts?.hosts.orEmpty() }
    val activeId = remember(revision) { services?.hosts?.activeId }

    var forgetTarget by remember { mutableStateOf<PairedHost?>(null) }
    var revokePhoneTarget by remember { mutableStateOf<PairedHost?>(null) }
    var healthHost by remember { mutableStateOf<PairedHost?>(null) }

    val healthHostValue = healthHost
    if (healthHostValue != null) {
        HostReadinessAndDevicesContent(
            host = healthHostValue,
            onBack = { healthHost = null },
            modifier = modifier,
        )
        return
    }

    OpsPageFrame(
        title = "Multi-host inbox",
        onBack = onBack,
        modifier = modifier,
        actions = {
            TextButton(onClick = {
                val svc = services ?: return@TextButton
                scope.launch {
                    if (activeId != null) svc.refreshHostSummary(activeId)
                    svc.hostRuntime.refreshAllNonActive()
                }
            }) { Text("Refresh") }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                "Active host uses the main live store. Other hosts use one foreground-controlled secondary link each; " +
                    "auto-refresh pauses in background and pool sockets are only best-effort (never guaranteed). Background alerts rely on push when configured.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val summary = overview
            if (services == null || summary == null) {
                Text("Multi-host services unavailable.")
            } else {
                Text(
                    "${summary.hostCount} hosts · ${summary.liveHostCount} live · ${summary.runningCount} running · ${summary.waitingCount} waiting",
                    style = MaterialTheme.typography.titleSmall,
                )
                hosts.forEach { host ->
                    val isActive = host.id == activeId
                    val hostSummary = services.hostRuntime.poolSummaries.value[host.id]
                    ListGroup(
                        title = host.alias + if (isActive) " (Active)" else "",
                        footer = "Link: " + (if (isActive) "main store" else hostSummary?.linkWord ?: "connecting") +
                            (services.hosts.hostTag(host.id)?.let { " · tag $it" } ?: ""),
                    ) {
                        ListRow(
                            title = host.origin,
                            monoSubtitle = true,
                            icon = WhaleIcons.Host,
                            value = if (isActive) "main" else hostSummary?.statusLine,
                        )
                        val push = pushStates[host.id]
                        RowDivider(16.dp)
                        ListRow(
                            title = "Push registration",
                            subtitle = push?.detail,
                            value = push?.let { it.state.name + if (it.preferencesSynced) " · prefs ok" else "" } ?: "—",
                        )
                        val hostTodos = summary.todos.filter { it.hostId == host.id }
                        if (hostTodos.isEmpty()) {
                            RowDivider(16.dp)
                            ListRow(title = "No pending approvals, questions or host failures", enabled = false)
                        } else {
                            hostTodos.forEach { todo ->
                                RowDivider(49.dp)
                                ListRow(
                                    title = todo.title.take(120).ifBlank { todo.targetId },
                                    subtitle = "${todo.kind.wire} · ${todo.detail.take(80)}",
                                    icon = WhaleIcons.Todos,
                                    chevron = todo.deepLinkUrl != null,
                                    onClick = if (todo.deepLinkUrl != null) ({
                                        val url = todo.deepLinkUrl!!
                                        val activity = context.findActivity() as? MainActivity
                                        if (activity != null) activity.openDeepLinkString(url)
                                        else scope.launch {
                                            services.openSessionOnHost(
                                                todo.hostId,
                                                todo.sessionId.orEmpty(),
                                                todo.approvalId,
                                                todo.questionKey,
                                            )
                                        }
                                    }) else null,
                                )
                            }
                        }
                        if (!isActive) {
                            RowDivider(16.dp)
                            ListRow(title = "Switch to this host", icon = WhaleIcons.Switch, onClick = { services.selectHost(host.id) })
                        }
                        RowDivider(16.dp)
                        ListRow(title = "Refresh summary", icon = WhaleIcons.Refresh, onClick = {
                            scope.launch { services.refreshHostSummary(host.id) }
                        })
                        RowDivider(16.dp)
                        ListRow(title = "Readiness & devices", icon = WhaleIcons.Permission, chevron = true, onClick = { healthHost = host })
                        RowDivider(16.dp)
                        ListRow(
                            title = "Forget on this phone only", subtitle = "Local token removal only; does not revoke device access on the host",
                            danger = true, icon = WhaleIcons.Unlink, onClick = { forgetTarget = host },
                        )
                        RowDivider(16.dp)
                        ListRow(
                            title = "Revoke this phone on host", subtitle = "Sends devices.revoke to the host once and removes local pairing",
                            danger = true, icon = WhaleIcons.Permission, onClick = { revokePhoneTarget = host },
                        )
                    }
                }
            }
        }
    }

    forgetTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { forgetTarget = null },
            title = { Text("Unpair " + target.alias + "?") },
            text = { Text("Removes the local token and pool link from this phone. It does not revoke device access on the host; use Revoke below for that.") },
            confirmButton = {
                TextButton(onClick = {
                    services?.forgetPairedHost(target.id)
                    forgetTarget = null
                }) { Text("Unpair") }
            },
            dismissButton = { TextButton(onClick = { forgetTarget = null }) { Text("Cancel") } },
        )
    }

    revokePhoneTarget?.let { target ->
        var revokeError by remember(target.id) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { revokePhoneTarget = null },
            title = { Text("Revoke this phone on " + target.alias + "?") },
            text = { Text("Sends one devices.revoke for this phone (" + target.deviceId + ") to the host. This phone will be disconnected and must pair again. " + (revokeError ?: "")) },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val result = services?.revokeDeviceOnHost(target.id, target.deviceId) ?: (false to "Unavailable")
                        if (result.first) {
                            services?.forgetPairedHost(target.id, deleteCloudVault = true)
                            revokePhoneTarget = null
                        } else {
                            revokeError = "Revoke failed: " + (result.second ?: "not-sent")
                        }
                    }
                }) { Text("Revoke remotely") }
            },
            dismissButton = { TextButton(onClick = { revokePhoneTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun HostReadinessAndDevicesContent(host: PairedHost, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val services = (context.applicationContext as? WhaleApplication)?.services
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var readinessText by remember { mutableStateOf("Checking…") }
    var readinessDetail by remember { mutableStateOf<List<String>>(emptyList()) }
    var devices by remember { mutableStateOf<List<DeviceSummary>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var revokeTarget by remember { mutableStateOf<DeviceSummary?>(null) }

    suspend fun loadAll() {
        val svc = services ?: run { loading = false; return }
        val transport = svc.transportForHost(host.id)
        if (transport == null || transport.link.value !is LinkState.Live) {
            loading = false
            readinessText = "Host link is not live. Switch to this host or refresh while it is in the foreground."
            return
        }
        val report = HostReadinessGate.check(transport, linkIsLive = true)
        readinessText = report.summary
        readinessDetail = report.blockers.map { "Blocker: $it" } + report.warnings.map { "Note: $it" }
        val ops = DiagnosticsOpsStore(transport)
        ops.loadDevices()
        devices = ops.state.value.devices
        loading = false
    }

    LaunchedEffect(host.id) { loadAll() }

    OpsPageFrame(title = host.alias + " · readiness & devices", onBack = onBack, modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ListGroup(title = "Host readiness") {
                ListRow(title = if (loading) "Checking…" else readinessText, subtitle = message, icon = WhaleIcons.Check)
                readinessDetail.forEach { row -> RowDivider(16.dp); ListRow(title = row) }
            }
            ListGroup(title = "Paired devices", footer = "Revocation is sent once and never retried blindly. Revoking this phone disconnects it from that host.") {
                if (devices.isEmpty()) ListRow(title = "No devices listed (or devices.list unsupported)", enabled = false)
                devices.forEach { device ->
                    RowDivider(16.dp)
                    ListRow(
                        title = device.deviceId + if (device.isCurrent) " (this device)" else "",
                        subtitle = device.fingerprint.take(16),
                        value = device.pushPlatform,
                    )
                    TextButton(onClick = { revokeTarget = device }, modifier = Modifier.padding(start = 16.dp)) {
                        Text("Revoke", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    revokeTarget?.let { device ->
        AlertDialog(
            onDismissRequest = { revokeTarget = null },
            title = { Text("Revoke " + device.deviceId + "?") },
            text = { Text(if (device.isCurrent) "This revokes THIS phone on " + host.alias + "; you will need to pair again." else "This device will no longer be able to connect to " + host.alias + ".") },
            confirmButton = {
                TextButton(onClick = {
                    revokeTarget = null
                    scope.launch {
                        val result = services?.revokeDeviceOnHost(host.id, device.deviceId) ?: (false to "Unavailable")
                        message = if (result.first) "Revoked " + device.deviceId + "." else "Revoke failed: " + (result.second ?: "unknown")
                        if (result.first) {
                            if (device.isCurrent) {
                                services?.forgetPairedHost(host.id, deleteCloudVault = true)
                                onBack()
                            } else loadAll()
                        }
                    }
                }) { Text("Revoke") }
            },
            dismissButton = { TextButton(onClick = { revokeTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
internal fun PushPreferencesSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val services = (context.applicationContext as? WhaleApplication)?.services
    val prefs = services?.pushPreferences?.collectAsState()
    val pushStates = services?.hostPushStatuses?.collectAsState()
    val mainPushState = services?.core?.fcmPush?.state?.collectAsState()
    val hosts = services?.hosts?.hosts.orEmpty()
    var newMutedId by remember { mutableStateOf("") }

    val currentPrefs = prefs?.value
    OpsPageFrame(title = "Push & notification prefs", onBack = onBack, modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val fcmNotConfigured = !BuildConfig.FCM_CONFIGURED || mainPushState?.value is PushRegistrationState.FirebaseNotConfigured
            ListGroup(
                title = "Delivery mode",
                footer = if (fcmNotConfigured)
                    "FCM is not configured in this build (google-services.json absent). Background push cannot arrive; foreground live sockets and local notifications still work. Settings below are saved locally and synced via push.prefs to live hosts that support it."
                else "Preferences are synced to each live host through push.prefs (push.prefs.v1). Offline hosts receive the last preferences accepted by their bridge."
            ) {
                val mainState = mainPushState?.value
                ListRow(
                    title = "Remote push status",
                    value = when {
                        fcmNotConfigured -> "FCM off"
                        mainState is PushRegistrationState.Registered -> "Registered"
                        else -> mainState?.javaClass?.simpleName ?: "Idle"
                    },
                    icon = WhaleIcons.Info,
                )
            }

            if (currentPrefs != null && services != null) {
                ListGroup(title = "Notification tier") {
                    ListRow(
                        title = "All session notifications",
                        trailing = { if (currentPrefs.tier == PushPreferenceTier.ALL) Text("✓") },
                        onClick = { services?.setPushPreferences(currentPrefs.copy(tier = PushPreferenceTier.ALL)) },
                    )
                    RowDivider(16.dp)
                    ListRow(
                        title = "Decisions only",
                        subtitle = "Only approvals and questions bypass filtering",
                        trailing = { if (currentPrefs.tier == PushPreferenceTier.DECISIONS) Text("✓") },
                        onClick = { services?.setPushPreferences(currentPrefs.copy(tier = PushPreferenceTier.DECISIONS)) },
                    )
                }

                ListGroup(title = "Quiet hours (non-decision events)") {
                    SwitchRow(
                        title = "Enable quiet hours",
                        checked = currentPrefs.quietHours.enabled,
                        onCheckedChange = { enabled ->
                            services?.setPushPreferences(currentPrefs.copy(quietHours = currentPrefs.quietHours.copy(enabled = enabled)))
                        },
                    )
                    RowDivider(16.dp)
                    ListRow(
                        title = "Start",
                        value = formatMinute(currentPrefs.quietHours.startMinute),
                        subtitle = "Tap for +30 min; overnight windows such as 22:00-07:00 are supported",
                        onClick = {
                            val next = (currentPrefs.quietHours.startMinute + 30) % 1440
                            services?.setPushPreferences(currentPrefs.copy(quietHours = currentPrefs.quietHours.copy(startMinute = next)))
                        },
                    )
                    RowDivider(16.dp)
                    ListRow(
                        title = "End",
                        value = formatMinute(currentPrefs.quietHours.endMinute),
                        onClick = {
                            val next = (currentPrefs.quietHours.endMinute + 30) % 1440
                            services?.setPushPreferences(currentPrefs.copy(quietHours = currentPrefs.quietHours.copy(endMinute = next)))
                        },
                    )
                }

                ListGroup(title = "Muted sessions (" + currentPrefs.mutedSessionIds.size + "/512)") {
                    currentPrefs.mutedSessionIds.sorted().take(50).forEach { sid ->
                        RowDivider(16.dp)
                        ListRow(
                            title = sid,
                            trailing = {
                                TextButton(onClick = {
                                    services?.setPushPreferences(currentPrefs.copy(mutedSessionIds = currentPrefs.mutedSessionIds - sid))
                                }) { Text("Remove") }
                            },
                        )
                    }
                    RowDivider(16.dp)
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newMutedId,
                            onValueChange = { newMutedId = it.take(200) },
                            modifier = Modifier.weight(1f),
                            label = { Text("Session id to mute") },
                            singleLine = true,
                        )
                        TextButton(onClick = {
                            val cleaned = PushPreferencesWire.cleanMutedSessions(currentPrefs.mutedSessionIds + newMutedId)
                            if (cleaned.isNotEmpty()) services?.setPushPreferences(currentPrefs.copy(mutedSessionIds = cleaned.toSet()))
                            newMutedId = ""
                        }) { Text("Add") }
                    }
                }
            }

            ListGroup(title = "Per-host push status") {
                if (hosts.isEmpty()) ListRow(title = "No paired hosts", enabled = false)
                hosts.forEach { host ->
                    val status = pushStates?.value?.get(host.id)
                    RowDivider(16.dp)
                    ListRow(
                        title = host.alias + if (host.id == services?.hosts?.activeId) " (Active)" else "",
                        subtitle = status?.detail,
                        value = status?.let { s ->
                            s.state.name.lowercase() + if (s.preferencesSynced) " · prefs synced" else ""
                        } ?: "pending",
                    )
                }
            }
        }
    }
}

private fun formatMinute(minute: Int): String = "%02d:%02d".format(minute / 60, minute % 60)
