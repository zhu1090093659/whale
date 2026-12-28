package dev.dsh.whale.ui.settings

import android.app.Activity
import dev.dsh.whale.R
import androidx.compose.ui.res.stringResource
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
        title = stringResource(R.string.ops_multi_host_inbox),
        onBack = onBack,
        modifier = modifier,
        actions = {
            TextButton(onClick = {
                val svc = services ?: return@TextButton
                scope.launch {
                    if (activeId != null) svc.refreshHostSummary(activeId)
                    svc.hostRuntime.refreshAllNonActive()
                }
            }) { Text(stringResource(R.string.ops_refresh)) }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                stringResource(R.string.ops_multi_host_intro),

                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val summary = overview
            if (services == null || summary == null) {
                Text(stringResource(R.string.ops_multi_host_services_unavailable))
            } else {
                Text(
                    stringResource(R.string.ops_hosts_summary, summary.hostCount, summary.liveHostCount, summary.runningCount, summary.waitingCount),
                    style = MaterialTheme.typography.titleSmall,
                )
                hosts.forEach { host ->
                    val isActive = host.id == activeId
                    val hostSummary = services.hostRuntime.poolSummaries.value[host.id]
                    ListGroup(
                        title = host.alias + if (isActive) " " + stringResource(R.string.ops_active_suffix) else "",
                        footer = stringResource(R.string.ops_link_footer, if (isActive) stringResource(R.string.ops_main_store) else hostSummary?.linkWord ?: stringResource(R.string.ops_connecting)) +
                            (services.hosts.hostTag(host.id)?.let { " · " + stringResource(R.string.ops_tag, it) } ?: ""),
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
                            title = stringResource(R.string.ops_push_registration),
                            subtitle = push?.detail,
                            value = push?.let { it.state.name + if (it.preferencesSynced) " · " + stringResource(R.string.ops_prefs_ok) else "" } ?: "—",
                        )
                        val hostTodos = summary.todos.filter { it.hostId == host.id }
                        if (hostTodos.isEmpty()) {
                            RowDivider(16.dp)
                            ListRow(title = stringResource(R.string.ops_no_pending_approvals_questions_or_host_failures), enabled = false)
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
                            ListRow(title = stringResource(R.string.ops_switch_to_this_host), icon = WhaleIcons.Switch, onClick = { services.selectHost(host.id) })
                        }
                        RowDivider(16.dp)
                        ListRow(title = stringResource(R.string.ops_refresh_summary), icon = WhaleIcons.Refresh, onClick = {
                            scope.launch { services.refreshHostSummary(host.id) }
                        })
                        RowDivider(16.dp)
                        ListRow(title = stringResource(R.string.ops_readiness_devices), icon = WhaleIcons.Permission, chevron = true, onClick = { healthHost = host })
                        RowDivider(16.dp)
                        ListRow(
                            title = stringResource(R.string.ops_forget_on_this_phone_only), subtitle = stringResource(R.string.ops_local_token_removal_only_does_not_revoke_device_),
                            danger = true, icon = WhaleIcons.Unlink, onClick = { forgetTarget = host },
                        )
                        RowDivider(16.dp)
                        ListRow(
                            title = stringResource(R.string.ops_revoke_this_phone_on_host), subtitle = stringResource(R.string.ops_sends_devices_revoke_to_the_host_once_and_remove),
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
            title = { Text(stringResource(R.string.ops_unpair) + target.alias + "?") },
            text = { Text(stringResource(R.string.ops_removes_the_local_token_and_pool_link_from_this_)) },
            confirmButton = {
                TextButton(onClick = {
                    services?.forgetPairedHost(target.id)
                    forgetTarget = null
                }) { Text(stringResource(R.string.ops_unpair_2)) }
            },
            dismissButton = { TextButton(onClick = { forgetTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    val unavailableWord = stringResource(R.string.ops_unavailable_word)
    val notSentWord = stringResource(R.string.ops_not_sent)
    revokePhoneTarget?.let { target ->
        var revokeError by remember(target.id) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { revokePhoneTarget = null },
            title = { Text(stringResource(R.string.ops_revoke_this_phone_on) + target.alias + "?") },
            text = { Text(stringResource(R.string.ops_revoke_phone_body, target.deviceId) + (revokeError ?: "")) },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        val result = services?.revokeDeviceOnHost(target.id, target.deviceId) ?: (false to unavailableWord)
                        if (result.first) {
                            services?.forgetPairedHost(target.id, deleteCloudVault = true)
                            revokePhoneTarget = null
                        } else {
                            revokeError = context.getString(R.string.ops_revoke_failed, result.second ?: notSentWord)
                        }
                    }
                }) { Text(stringResource(R.string.ops_revoke_remotely)) }
            },
            dismissButton = { TextButton(onClick = { revokePhoneTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }
}

@Composable
private fun HostReadinessAndDevicesContent(host: PairedHost, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val services = (context.applicationContext as? WhaleApplication)?.services
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    val checkingWord = stringResource(R.string.ops_checking)
    var readinessText by remember { mutableStateOf(checkingWord) }
    var readinessDetail by remember { mutableStateOf<List<String>>(emptyList()) }
    var devices by remember { mutableStateOf<List<DeviceSummary>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var revokeTarget by remember { mutableStateOf<DeviceSummary?>(null) }

    suspend fun loadAll() {
        val svc = services ?: run { loading = false; return }
        val transport = svc.transportForHost(host.id)
        if (transport == null || transport.link.value !is LinkState.Live) {
            loading = false
            readinessText = context.getString(R.string.ops_link_not_live)
            return
        }
        val report = HostReadinessGate.check(transport, linkIsLive = true)
        readinessText = report.summary
        readinessDetail = report.blockers.map { context.getString(R.string.ops_blocker, it) } + report.warnings.map { context.getString(R.string.ops_note, it) }
        val ops = DiagnosticsOpsStore(transport)
        ops.loadDevices()
        devices = ops.state.value.devices
        loading = false
    }

    LaunchedEffect(host.id) { loadAll() }

    OpsPageFrame(title = stringResource(R.string.ops_readiness_and_devices, host.alias), onBack = onBack, modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ListGroup(title = stringResource(R.string.ops_host_readiness)) {
                ListRow(title = if (loading) checkingWord else readinessText, subtitle = message, icon = WhaleIcons.Check)
                readinessDetail.forEach { row -> RowDivider(16.dp); ListRow(title = row) }
            }
            ListGroup(title = stringResource(R.string.ops_paired_devices), footer = stringResource(R.string.ops_revocation_footer)) {
                if (devices.isEmpty()) ListRow(title = stringResource(R.string.ops_no_devices_listed_or_devices_list_unsupported), enabled = false)
                devices.forEach { device ->
                    RowDivider(16.dp)
                    ListRow(
                        title = device.deviceId + if (device.isCurrent) " " + stringResource(R.string.ops_this_device_suffix) else "",
                        subtitle = device.fingerprint.take(16),
                        value = device.pushPlatform,
                    )
                    TextButton(onClick = { revokeTarget = device }, modifier = Modifier.padding(start = 16.dp)) {
                        Text(stringResource(R.string.ops_revoke), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    val unavailableWord = stringResource(R.string.ops_unavailable_word)
    val unknownWord = stringResource(R.string.ops_unknown_word)
    revokeTarget?.let { device ->
        AlertDialog(
            onDismissRequest = { revokeTarget = null },
            title = { Text(stringResource(R.string.ops_revoke_2) + device.deviceId + "?") },
            text = { Text(if (device.isCurrent) stringResource(R.string.ops_revoke_this_phone_on_body, host.alias) else stringResource(R.string.ops_revoke_device_body, host.alias)) },
            confirmButton = {
                TextButton(onClick = {
                    revokeTarget = null
                    scope.launch {
                        val result = services?.revokeDeviceOnHost(host.id, device.deviceId) ?: (false to unavailableWord)
                        message = if (result.first) context.getString(R.string.ops_revoked_device, device.deviceId) else context.getString(R.string.ops_revoke_failed, result.second ?: unknownWord)
                        if (result.first) {
                            if (device.isCurrent) {
                                services?.forgetPairedHost(host.id, deleteCloudVault = true)
                                onBack()
                            } else loadAll()
                        }
                    }
                }) { Text(stringResource(R.string.ops_revoke)) }
            },
            dismissButton = { TextButton(onClick = { revokeTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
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
    OpsPageFrame(title = stringResource(R.string.ops_push_notification_prefs), onBack = onBack, modifier = modifier) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            val fcmNotConfigured = !BuildConfig.FCM_CONFIGURED || mainPushState?.value is PushRegistrationState.FirebaseNotConfigured
            ListGroup(
                title = stringResource(R.string.ops_delivery_mode),
                footer = if (fcmNotConfigured)
                    stringResource(R.string.ops_fcm_not_configured_footer)
                else stringResource(R.string.ops_prefs_synced_footer)
            ) {
                val mainState = mainPushState?.value
                ListRow(
                    title = stringResource(R.string.ops_remote_push_status),
                    value = when {
                        fcmNotConfigured -> stringResource(R.string.ops_fcm_off)
                        mainState is PushRegistrationState.Registered -> stringResource(R.string.ops_registered)
                        else -> mainState?.javaClass?.simpleName ?: stringResource(R.string.ops_idle)
                    },
                    icon = WhaleIcons.Info,
                )
            }

            if (currentPrefs != null && services != null) {
                ListGroup(title = stringResource(R.string.ops_notification_tier)) {
                    ListRow(
                        title = stringResource(R.string.ops_all_session_notifications),
                        trailing = { if (currentPrefs.tier == PushPreferenceTier.ALL) Text("✓") },
                        onClick = { services?.setPushPreferences(currentPrefs.copy(tier = PushPreferenceTier.ALL)) },
                    )
                    RowDivider(16.dp)
                    ListRow(
                        title = stringResource(R.string.ops_decisions_only),
                        subtitle = stringResource(R.string.ops_only_approvals_and_questions_bypass_filtering),
                        trailing = { if (currentPrefs.tier == PushPreferenceTier.DECISIONS) Text("✓") },
                        onClick = { services?.setPushPreferences(currentPrefs.copy(tier = PushPreferenceTier.DECISIONS)) },
                    )
                }

                ListGroup(title = stringResource(R.string.ops_quiet_hours_non_decision_events)) {
                    SwitchRow(
                        title = stringResource(R.string.ops_enable_quiet_hours),
                        checked = currentPrefs.quietHours.enabled,
                        onCheckedChange = { enabled ->
                            services?.setPushPreferences(currentPrefs.copy(quietHours = currentPrefs.quietHours.copy(enabled = enabled)))
                        },
                    )
                    RowDivider(16.dp)
                    ListRow(
                        title = stringResource(R.string.ops_start),
                        value = formatMinute(currentPrefs.quietHours.startMinute),
                        subtitle = stringResource(R.string.ops_tap_for_30_min_overnight_windows_such_as_22_00_0),
                        onClick = {
                            val next = (currentPrefs.quietHours.startMinute + 30) % 1440
                            services?.setPushPreferences(currentPrefs.copy(quietHours = currentPrefs.quietHours.copy(startMinute = next)))
                        },
                    )
                    RowDivider(16.dp)
                    ListRow(
                        title = stringResource(R.string.ops_end),
                        value = formatMinute(currentPrefs.quietHours.endMinute),
                        onClick = {
                            val next = (currentPrefs.quietHours.endMinute + 30) % 1440
                            services?.setPushPreferences(currentPrefs.copy(quietHours = currentPrefs.quietHours.copy(endMinute = next)))
                        },
                    )
                }

                ListGroup(title = stringResource(R.string.ops_muted_sessions) + currentPrefs.mutedSessionIds.size + "/512)") {
                    currentPrefs.mutedSessionIds.sorted().take(50).forEach { sid ->
                        RowDivider(16.dp)
                        ListRow(
                            title = sid,
                            trailing = {
                                TextButton(onClick = {
                                    services?.setPushPreferences(currentPrefs.copy(mutedSessionIds = currentPrefs.mutedSessionIds - sid))
                                }) { Text(stringResource(R.string.ops_remove)) }
                            },
                        )
                    }
                    RowDivider(16.dp)
                    Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = newMutedId,
                            onValueChange = { newMutedId = it.take(200) },
                            modifier = Modifier.weight(1f),
                            label = { Text(stringResource(R.string.ops_session_id_to_mute)) },
                            singleLine = true,
                        )
                        TextButton(onClick = {
                            val cleaned = PushPreferencesWire.cleanMutedSessions(currentPrefs.mutedSessionIds + newMutedId)
                            if (cleaned.isNotEmpty()) services?.setPushPreferences(currentPrefs.copy(mutedSessionIds = cleaned.toSet()))
                            newMutedId = ""
                        }) { Text(stringResource(R.string.ops_add)) }
                    }
                }
            }

            ListGroup(title = stringResource(R.string.ops_per_host_push_status)) {
                if (hosts.isEmpty()) ListRow(title = stringResource(R.string.ops_no_paired_hosts), enabled = false)
                hosts.forEach { host ->
                    val status = pushStates?.value?.get(host.id)
                    RowDivider(16.dp)
                    ListRow(
                        title = host.alias + if (host.id == services?.hosts?.activeId) " " + stringResource(R.string.ops_active_suffix) else "",
                        subtitle = status?.detail,
                        value = status?.let { s ->
                            s.state.name.lowercase() + if (s.preferencesSynced) " · " + stringResource(R.string.ops_prefs_ok) else ""
                        } ?: stringResource(R.string.ops_pending),
                    )
                }
            }
        }
    }
}

private fun formatMinute(minute: Int): String = "%02d:%02d".format(minute / 60, minute % 60)
