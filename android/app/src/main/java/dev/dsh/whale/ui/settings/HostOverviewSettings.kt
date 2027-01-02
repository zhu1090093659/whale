package dev.dsh.whale.ui.settings

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import dev.dsh.whale.MainActivity
import dev.dsh.whale.R
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.host.HostPushPreferences
import dev.dsh.whale.host.HostTodoItem
import dev.dsh.whale.host.PushPreferenceTier
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.ops.DiagnosticsOpsStore
import dev.dsh.whale.platform.FcmAvailability
import dev.dsh.whale.platform.FcmRegistration
import dev.dsh.whale.platform.PreferenceStatus
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SwitchRow
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.ops.ClockDialog
import dev.dsh.whale.ui.ops.DiagnosticsOpsScreen
import dev.dsh.whale.ui.ops.OpsErrorBanner
import dev.dsh.whale.ui.ops.OpsMenu
import dev.dsh.whale.ui.ops.OpsPageFrame
import dev.dsh.whale.ui.ops.OpsRefresh
import dev.dsh.whale.ui.ops.SessionChoiceSheet
import dev.dsh.whale.ui.ops.formatMinute
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
internal fun MultiHostOverviewSettingsScreen(
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    management: Boolean = false,
    onOpenSettings: (SettingsPage) -> Unit = {},
) {
    val context = LocalContext.current
    val services = (context.applicationContext as? WhaleApplication)?.services
    val scope = rememberCoroutineScope()
    val revision by services?.hosts?.revision?.collectAsState() ?: remember { mutableStateOf(0L) }
    val overview by services?.hostOverview?.collectAsState() ?: remember { mutableStateOf(null) }
    val pushStates by services?.hostPushStatuses?.collectAsState() ?: remember { mutableStateOf(emptyMap()) }
    val hosts = remember(revision) { services?.hosts?.hosts.orEmpty() }
    val activeId = remember(revision) { services?.hosts?.activeId }

    var renameTarget by remember { mutableStateOf<PairedHost?>(null) }
    var forgetTarget by remember { mutableStateOf<PairedHost?>(null) }
    var revokePhoneTarget by remember { mutableStateOf<PairedHost?>(null) }
    var healthHost by remember { mutableStateOf<PairedHost?>(null) }

    val scroll = rememberScrollState()
    var refreshing by remember { mutableStateOf(false) }
    healthHost?.let { host ->
        BackHandler { healthHost = null }
        val transport = remember(host.id) { services?.transportForHost(host.id) }
        val link = transport?.link?.collectAsState()?.value
        if (transport == null || link !is LinkState.Live || !link.paired) {
            OpsPageFrame(host.alias, { healthHost = null }, modifier) {
                EmptyState(stringResource(R.string.ops_offline), stringResource(R.string.ops_link_not_live), icon = WhaleIcons.Offline)
            }
        } else {
            val store = remember(transport) { DiagnosticsOpsStore(transport) }
            Box(modifier) {
                DiagnosticsOpsScreen(store, onBack = { healthHost = null }, hostName = host.alias,
                    onSelfRevokeCleanup = { services?.forgetPairedHost(host.id, deleteCloudVault = true) })
            }
        }
        return
    }

    OpsPageFrame(
        title = stringResource(if (management) R.string.host_manage else R.string.ops_multi_host_inbox), onBack = onBack, modifier = modifier,
        actions = {
            if (management) IconAction(WhaleIcons.Add, stringResource(R.string.host_add), {
                onOpenSettings(if (hosts.isEmpty()) SettingsPage.CONNECTION else SettingsPage.ADD_HOST)
            })
            OpsRefresh(services != null && !refreshing) {
                val svc = services ?: return@OpsRefresh
                refreshing = true
                scope.launch {
                    try {
                        if (activeId != null) svc.refreshHostSummary(activeId)
                        svc.hostRuntime.refreshAllNonActive()
                    } finally { refreshing = false }
                }
            }
        },
    ) {
        val summary = overview
        if (services == null || summary == null) {
            OpsErrorBanner(stringResource(R.string.ops_multi_host_services_unavailable))
            return@OpsPageFrame
        }
        if (hosts.isEmpty()) {
            EmptyState(stringResource(R.string.ops_no_paired_hosts), stringResource(R.string.ops_pair_hint), icon = WhaleIcons.Host)
            return@OpsPageFrame
        }
        val colors = WhaleTheme.colors
        val active by services.session.state.collectAsState()
        val pool by services.hostRuntime.poolSummaries.collectAsState()
        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (management) SectionCard {
                ListRow(stringResource(R.string.settings_connection_and_pairing), icon = WhaleIcons.Link,
                    chevron = true, onClick = { onOpenSettings(SettingsPage.CONNECTION) })
            } else SectionCard {
                Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    listOf(
                        "${summary.liveHostCount}/${summary.hostCount}" to R.string.ops_online_hosts,
                        summary.runningCount.toString() to R.string.ops_running,
                        summary.waitingCount.toString() to R.string.ops_waiting,
                        summary.failureCount.toString() to R.string.ops_failures,
                    ).forEach { (value, label) ->
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(value, style = MaterialTheme.typography.titleLarge, color = when {
                                label == R.string.ops_failures && summary.failureCount > 0 -> colors.danger
                                label == R.string.ops_waiting && summary.waitingCount > 0 -> colors.accent
                                else -> colors.text
                            })
                            Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = colors.textMuted)
                        }
                    }
                }
            }
            if (!management) ListGroup(title = stringResource(R.string.ops_inbox_items)) {
                if (summary.todos.isEmpty()) {
                    ListRow(stringResource(R.string.ops_no_pending_approvals_questions_or_host_failures),
                        icon = WhaleIcons.Check, iconHue = colors.success)
                }
                summary.todos.forEachIndexed { index, todo ->
                    if (index > 0) RowDivider(49.dp)
                    val url = todo.deepLinkUrl
                    val kind = stringResource(when (todo.kind) {
                        HostTodoItem.Kind.APPROVAL -> R.string.ops_approval
                        HostTodoItem.Kind.QUESTION -> R.string.ops_question
                        HostTodoItem.Kind.FAILED_JOB -> R.string.ops_job_failed
                        HostTodoItem.Kind.HOST_FAILURE -> R.string.ops_offline
                    })
                    val failed = todo.kind == HostTodoItem.Kind.FAILED_JOB || todo.kind == HostTodoItem.Kind.HOST_FAILURE
                    ListRow(
                        title = todo.title.take(120).ifBlank { todo.targetId },
                        subtitle = listOfNotNull(kind, todo.detail.takeIf { todo.kind == HostTodoItem.Kind.APPROVAL }, todo.hostAlias).joinToString(" · "),
                        icon = if (failed) WhaleIcons.Warning else WhaleIcons.Todos,
                        iconHue = if (failed) colors.warning else colors.accent, chevron = url != null,
                        onClick = if (url == null) null else ({
                            val activity = context.findActivity() as? MainActivity
                            if (activity != null) activity.openDeepLinkString(url)
                            else scope.launch {
                                services.openSessionOnHost(todo.hostId, todo.sessionId.orEmpty(), todo.approvalId, todo.questionKey)
                            }
                        }),
                    )
                }
            }
            if (!management && summary.runningRows.isNotEmpty()) {
                ListGroup(title = stringResource(R.string.ops_running)) {
                    summary.runningRows.forEachIndexed { index, row ->
                        if (index > 0) RowDivider(49.dp)
                        val url = row.deepLinkUrl
                        val host = hosts.firstOrNull { it.id == row.hostId }
                        ListRow(title = row.title.ifBlank { row.sessionId }, icon = WhaleIcons.Jobs, iconHue = colors.accent,
                            subtitle = host?.displayName(summary.byHost[row.hostId]?.hostTag), chevron = url != null,
                            onClick = if (url == null) null else ({
                                val activity = context.findActivity() as? MainActivity
                                if (activity != null) activity.openDeepLinkString(url)
                                else scope.launch { services.openSessionOnHost(row.hostId, row.sessionId) }
                            }))
                    }
                }
            }

            ListGroup(title = stringResource(R.string.settings_group_host),
                footer = stringResource(if (management) R.string.host_names_hint else R.string.ops_multi_host_intro)) {
                hosts.forEachIndexed { index, host ->
                    if (index > 0) RowDivider(49.dp)
                    val isActive = host.id == activeId
                    val online = if (isActive) (active.link as? LinkState.Live)?.paired == true else pool[host.id]?.isLive == true
                    val push = pushStates[host.id]
                    val name = host.displayName(services.hosts.hostTag(host.id))
                    ListRow(
                        title = name, icon = WhaleIcons.Host, iconHue = if (isActive) colors.accent else null,
                        subtitle = listOfNotNull(
                            stringResource(R.string.standalone_provider_label).takeIf { host.relayProvider == "standalone-v1" },
                            host.configuredOrigin().takeIf { management || host.alias != name || host.relayProvider == "standalone-v1" },
                            stringResource(if (online) R.string.ops_online else R.string.ops_offline), pushLabel(push)).joinToString(" · "),
                        onClick = { healthHost = host },
                        trailing = {
                            if (isActive) MetaTag(stringResource(R.string.ops_current), emphasized = true)
                            OpsMenu { dismiss ->
                                MenuCaption(host.origin)
                                WhaleMenuItem(stringResource(R.string.host_rename), { dismiss(); renameTarget = host }, icon = WhaleIcons.Edit)
                                if (!isActive) WhaleMenuItem(stringResource(R.string.ops_switch_to_this_host), {
                                    dismiss(); services.selectHost(host.id)
                                }, icon = WhaleIcons.Switch)
                                WhaleMenuItem(stringResource(R.string.ops_host_diagnostics_devices), { dismiss(); healthHost = host }, icon = WhaleIcons.Permission)
                                WhaleMenuItem(stringResource(R.string.ops_refresh_summary), {
                                    dismiss(); scope.launch { services.refreshHostSummary(host.id) }
                                }, icon = WhaleIcons.Refresh)
                                MenuDivider()
                                WhaleMenuItem(stringResource(R.string.ops_forget_on_this_phone_only), { dismiss(); forgetTarget = host },
                                    danger = true, icon = WhaleIcons.Unlink)
                                WhaleMenuItem(stringResource(R.string.ops_revoke_this_phone_on_host), { dismiss(); revokePhoneTarget = host },
                                    danger = true, icon = WhaleIcons.Permission)
                            }
                        },
                    )
                }
            }
        }
    }

    renameTarget?.let { host ->
        var name by remember(host.id) { mutableStateOf(host.displayName(services?.hosts?.hostTag(host.id))) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.host_rename)) },
            text = { WhaleTextField(name, { name = it.take(64) }, singleLine = true,
                label = { Text(stringResource(R.string.host_name)) }, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    services?.hosts?.rename(host.id, name.trim())
                    renameTarget = null
                }) { Text(stringResource(R.string.ops_save)) }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    forgetTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { forgetTarget = null },
            title = { Text(stringResource(R.string.ops_forget_q, target.alias)) },
            text = { Text(stringResource(R.string.ops_removes_the_local_token_and_pool_link_from_this_)) },
            confirmButton = {
                TextButton(onClick = {
                    services?.forgetPairedHost(target.id)
                    forgetTarget = null
                }) { Text(stringResource(R.string.ops_forget_on_this_phone_only), color = WhaleTheme.colors.danger) }
            },
            dismissButton = { TextButton(onClick = { forgetTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    val unavailableWord = stringResource(R.string.ops_unavailable_word)
    val notSentWord = stringResource(R.string.ops_not_sent)
    revokePhoneTarget?.let { target ->
        var revokeError by remember(target.id) { mutableStateOf<String?>(null) }
        var revoking by remember(target.id) { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!revoking) revokePhoneTarget = null },
            title = { Text(stringResource(R.string.ops_revoke_host_q, target.alias)) },
            text = { Text(stringResource(R.string.ops_revoke_phone_body, target.deviceId) + (revokeError ?: "")) },
            confirmButton = {
                TextButton(enabled = !revoking, onClick = {
                    revoking = true
                    scope.launch {
                        val result = services?.revokeDeviceOnHost(target.id, target.deviceId) ?: (false to unavailableWord)
                        if (result.first) {
                            services?.forgetPairedHost(target.id, deleteCloudVault = true)
                            revokePhoneTarget = null
                        } else {
                            revoking = false
                            revokeError = context.getString(R.string.ops_revoke_failed, result.second ?: notSentWord)
                        }
                    }
                }) { Text(stringResource(R.string.ops_revoke_remotely), color = WhaleTheme.colors.danger) }
            },
            dismissButton = { TextButton(enabled = !revoking, onClick = { revokePhoneTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }
}

@Composable
private fun pushLabel(status: PreferenceStatus?): String = stringResource(when (status) {
    PreferenceStatus.SYNCED -> R.string.ops_prefs_ok
    PreferenceStatus.UNSUPPORTED -> R.string.ops_push_unsupported
    PreferenceStatus.FAILED -> R.string.ops_push_failed
    PreferenceStatus.OFFLINE, null -> R.string.ops_prefs_pending
})

@Composable
internal fun PushPreferencesSettingsScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    val services = (LocalContext.current.applicationContext as? WhaleApplication)?.services
    OpsPageFrame(title = stringResource(R.string.ops_push_notification_prefs), onBack = onBack, modifier = modifier) {
        if (services == null) {
            OpsErrorBanner(stringResource(R.string.ops_multi_host_services_unavailable))
            return@OpsPageFrame
        }
        val prefs by services.pushPreferences.collectAsState()
        val pushStates by services.hostPushStatuses.collectAsState()
        val cloud by services.fcmPush.availability.collectAsState()
        val registrations by services.fcmPush.registrations.collectAsState()
        val notificationsAllowed = NotificationManagerCompat.from(LocalContext.current).areNotificationsEnabled()
        val session by services.session.state.collectAsState()
        val pool by services.hostRuntime.poolSummaries.collectAsState()
        val revision by services.hosts.revision.collectAsState()
        val hosts = remember(revision) { services.hosts.hosts }
        val titles = remember(session.sessions, session.titles, pool) {
            buildMap {
                pool.values.forEach { host -> host.sessions.forEach { put(it.sessionId, it.title) } }
                session.sessions.forEach { put(it.id, session.titles[it.id] ?: it.title) }
            }
        }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            NotificationOptions(prefs, titles, services::setPushPreferences)
            ListGroup(title = stringResource(R.string.ops_per_host_push_status),
                footer = stringResource(when {
                    !notificationsAllowed -> R.string.ops_notifications_disabled
                    cloud == FcmAvailability.NO_PLAY_SERVICES -> R.string.ops_fcm_no_services
                    cloud == FcmAvailability.REQUESTING -> R.string.ops_fcm_starting
                    cloud == FcmAvailability.TOKEN_FAILED -> R.string.ops_fcm_token_failed
                    cloud == FcmAvailability.READY -> R.string.ops_prefs_synced_footer
                    else -> R.string.ops_notification_delivery_footer
                }),
            ) {
                if (hosts.isEmpty()) ListRow(title = stringResource(R.string.ops_no_paired_hosts), enabled = false)
                hosts.forEachIndexed { index, host ->
                    if (index > 0) RowDivider(49.dp)
                    val status = pushStates[host.id]
                    val active = host.id == services.hosts.activeId
                    val online = if (active) session.isLiveAndPaired else pool[host.id]?.isLive == true
                    val delivery = if (cloud == FcmAvailability.READY && notificationsAllowed) stringResource(when {
                        !online -> R.string.ops_offline
                        registrations[host.id] == FcmRegistration.REGISTERED -> R.string.ops_fcm_registered
                        registrations[host.id] == FcmRegistration.UNSUPPORTED -> R.string.ops_fcm_unsupported
                        registrations[host.id] == FcmRegistration.FAILED -> R.string.ops_fcm_failed
                        else -> R.string.ops_fcm_pending
                    }) else null
                    ListRow(title = host.displayName(services.hosts.hostTag(host.id)), icon = WhaleIcons.Host,
                        subtitle = listOfNotNull(delivery, pushLabel(status)).joinToString(" · "),
                        trailing = { if (active) MetaTag(stringResource(R.string.ops_current), emphasized = true) })
                }
            }
        }
    }
}

@Composable
internal fun NotificationOptions(prefs: HostPushPreferences, titles: Map<String, String>, onChange: (HostPushPreferences) -> Unit) {
    val quiet = prefs.quietHours
    var editStart by remember { mutableStateOf<Boolean?>(null) }
    var chooseSession by remember { mutableStateOf(false) }
    var visibleCount by remember { mutableStateOf(8) }
    val muted = prefs.mutedSessionIds
    val colors = WhaleTheme.colors
    ListGroup(title = stringResource(R.string.ops_notification_tier)) {
        PushPreferenceTier.entries.forEachIndexed { index, tier ->
            if (index > 0) RowDivider()
            val selected = prefs.tier == tier
            ListRow(
                title = stringResource(if (tier == PushPreferenceTier.ALL) R.string.ops_all_session_notifications else R.string.ops_decisions_only),
                onClick = { if (!selected) onChange(prefs.copy(tier = tier)) },
                modifier = Modifier.semantics { this.selected = selected },
                trailing = { if (selected) Icon(WhaleIcons.Check, null, tint = colors.accent) },
            )
        }
    }
    val quietHint = when {
        quiet.enabled && quiet.startMinute == quiet.endMinute -> R.string.ops_quiet_equal
        else -> R.string.ops_quiet_hint
    }
    ListGroup(title = stringResource(R.string.ops_quiet_hours_non_decision_events), footer = stringResource(quietHint)) {
        SwitchRow(stringResource(R.string.ops_enable_quiet_hours), quiet.enabled,
            onCheckedChange = { onChange(prefs.copy(quietHours = quiet.copy(enabled = it))) },
            icon = WhaleIcons.Queued,
        )
        if (quiet.enabled) {
            RowDivider(49.dp)
            ListRow(stringResource(R.string.ops_start), value = formatMinute(quiet.startMinute), chevron = true, onClick = { editStart = true })
            RowDivider()
            ListRow(stringResource(R.string.ops_end), chevron = true, onClick = { editStart = false },
                value = if (quiet.endMinute < quiet.startMinute) stringResource(R.string.ops_next_day, formatMinute(quiet.endMinute))
                    else formatMinute(quiet.endMinute))
        }
    }
    editStart?.let { start ->
        ClockDialog(if (start) quiet.startMinute else quiet.endMinute, { editStart = null }) { minute ->
            editStart = null
            onChange(prefs.copy(quietHours = if (start) quiet.copy(startMinute = minute) else quiet.copy(endMinute = minute)))
        }
    }
    ListGroup(title = stringResource(R.string.ops_muted_count, muted.size), footer = stringResource(R.string.ops_mute_hint)) {
        val full = muted.size >= PushPreferencesWire.MAX_MUTED_SESSIONS
        ListRow(stringResource(if (full) R.string.ops_mute_limit else R.string.ops_mute_session), enabled = !full,
            onClick = { chooseSession = true }, icon = WhaleIcons.Add, iconHue = colors.accent, chevron = !full)
        muted.sorted().take(visibleCount).forEach { id ->
            RowDivider(49.dp)
            ListRow(titles[id]?.takeIf { it.isNotBlank() } ?: id, icon = WhaleIcons.Session,
                trailing = {
                    QuietButton(onClick = { onChange(prefs.copy(mutedSessionIds = muted - id)) }) {
                        Text(stringResource(R.string.ops_unmute))
                    }
                })
        }
        if (muted.size > visibleCount) {
            RowDivider(49.dp)
            ListRow(stringResource(R.string.ops_load_more), icon = WhaleIcons.Down, onClick = { visibleCount += 24 })
        }
    }
    if (chooseSession) SessionChoiceSheet({ chooseSession = false }, excluded = muted) { option ->
        chooseSession = false
        if (muted.size < PushPreferencesWire.MAX_MUTED_SESSIONS) {
            val cleaned = PushPreferencesWire.cleanMutedSessions(muted + option.id)
            if (cleaned.size > muted.size) onChange(prefs.copy(mutedSessionIds = cleaned.toSet()))
        }
    }
}
