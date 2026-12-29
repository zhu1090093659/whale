package dev.dsh.whale.ui.ops

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.AndroidServices
import dev.dsh.whale.R
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.ops.DeviceSummary
import dev.dsh.whale.ops.DiagnosticsOpsState
import dev.dsh.whale.ops.DiagnosticsOpsStore
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SegmentedTabs
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

enum class DiagnosticsTab { OVERVIEW, DEVICES, PLUGINS }

enum class DiagnosticsRevokeEffect { SELF_REVOKED_CLEANED_UP, OTHER_DEVICE_REFRESHED, NOT_REVOKED }

/** Removes the current host's local pairing (Vault + HostLedger) exactly like HostOverviewSettings. */
internal fun forgetActivePairedHostAfterSelfRevoke(services: AndroidServices?): Boolean {
    val activeId = services?.hosts?.activeId ?: return false
    services.forgetPairedHost(activeId, deleteCloudVault = true)
    return true
}

/**
 * One single-attempt revoke. Only explicit host `revoked:true` triggers follow-up: current device runs local
 * pairing cleanup via [onSelfRevoked]; non-current device only refreshes the device list. Failure/timeout never cleans up.
 */
internal suspend fun performDiagnosticsRevoke(
    target: DeviceSummary,
    store: DiagnosticsOpsStore,
    onSelfRevoked: () -> Unit,
): DiagnosticsRevokeEffect {
    val revoked = store.revokeDevice(target.deviceId)
    if (!revoked) return DiagnosticsRevokeEffect.NOT_REVOKED
    return if (target.isCurrent) {
        onSelfRevoked()
        DiagnosticsRevokeEffect.SELF_REVOKED_CLEANED_UP
    } else {
        store.loadDevices()
        DiagnosticsRevokeEffect.OTHER_DEVICE_REFRESHED
    }
}

@Composable
fun DiagnosticsOpsScreen(
    store: DiagnosticsOpsStore,
    onBack: (() -> Unit)? = null,
    initialTab: DiagnosticsTab = DiagnosticsTab.OVERVIEW,
    onSelfRevokeCleanup: (() -> Unit)? = null,
    hostName: String? = null,
) {
    OpsPageFrame(title = hostName ?: stringResource(R.string.ops_host_diagnostics_devices), onBack = onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            DiagnosticsOpsBody(
                store = store,
                initialTab = initialTab,
                onSelfRevokeCleanup = onSelfRevokeCleanup,
                onExitAfterSelfRevoke = onBack,
            )
        }
    }
}

@Composable
fun DiagnosticsOpsSheet(
    store: DiagnosticsOpsStore,
    onDismiss: () -> Unit,
    initialTab: DiagnosticsTab = DiagnosticsTab.OVERVIEW,
    onSelfRevokeCleanup: (() -> Unit)? = null,
) {
    OpsSheetFrame(title = stringResource(R.string.ops_diagnostics_devices), onClose = onDismiss) {
        DiagnosticsOpsBody(
            store = store,
            initialTab = initialTab,
            onSelfRevokeCleanup = onSelfRevokeCleanup,
            onExitAfterSelfRevoke = onDismiss,
        )
    }
}

@Composable
private fun DiagnosticsOpsBody(
    store: DiagnosticsOpsStore,
    initialTab: DiagnosticsTab,
    onSelfRevokeCleanup: (() -> Unit)?,
    onExitAfterSelfRevoke: (() -> Unit)?,
) {
    val state by store.state.collectAsState()
    val context = LocalContext.current
    val services = remember(context) { (context.applicationContext as? WhaleApplication)?.services }
    val scope = rememberCoroutineScope()
    val colors = WhaleTheme.colors
    var tab by remember(initialTab) { mutableStateOf(initialTab) }
    var confirmRevoke by remember { mutableStateOf<DeviceSummary?>(null) }

    LaunchedEffect(Unit) { store.refreshAll() }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SegmentedTabs(listOf(stringResource(R.string.ops_overview), stringResource(R.string.ops_devices), stringResource(R.string.ops_plugins)),
                tab.ordinal, { tab = DiagnosticsTab.entries[it] }, Modifier.weight(1f))
            OpsRefresh(!state.readinessLoading && !state.devicesLoading && !state.pluginsLoading && !state.linkLoading) {
                scope.launch { store.refreshAll() }
            }
        }

        when (tab) {
            DiagnosticsTab.OVERVIEW -> DiagnosticsOverview(state)

            DiagnosticsTab.DEVICES -> {
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OpsNoticeBanner(state.revokeNotice, onDismiss = { store.clearFeedback() })
                    OpsErrorBanner(state.revokeError, onDismiss = { store.clearFeedback() })
                    if (state.selfRevoked) {
                        OpsErrorBanner(stringResource(R.string.ops_this_device_was_revoked_on_the_host_local_pairin))
                    }
                    when {
                        state.devicesAvailability.isUnavailable -> {
                            val code = (state.devicesAvailability as? OpsAvailability.Unavailable)?.code ?: "host.ops.v1"
                            OpsUnavailableCard(stringResource(R.string.ops_paired_devices), code, onRetry = { scope.launch { store.loadDevices() } })
                        }
                        state.devicesLoading && state.devices.isEmpty() -> OpsLoadingRow(stringResource(R.string.ops_loading_paired_devices))
                        state.devices.isEmpty() -> EmptyState(title = stringResource(R.string.ops_no_paired_devices_listed), detail = state.devicesError ?: stringResource(R.string.ops_no_paired_devices_detail))
                        else -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(state.devices, key = { it.deviceId }) { dev ->
                                SectionCard {
                                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Text(dev.shortFingerprint.ifEmpty { dev.deviceId.take(12) }, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                            if (dev.isCurrent) MetaTag(stringResource(R.string.ops_this_phone), emphasized = true)
                                        }
                                        Text(stringResource(R.string.ops_created_last_seen, formatOpsTime(dev.createdAt), formatOpsTime(dev.lastSeenAt)), style = MaterialTheme.typography.labelSmall, color = colors.textMuted)
                                        val pushLine = dev.pushPlatform?.let { platform -> stringResource(R.string.ops_push_registered, platform) + (dev.pushEnvironment?.let { env -> " ($env)" } ?: "") } ?: stringResource(R.string.ops_push_not_registered)
                                        Text(pushLine, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                            SecondaryButton(
                                                onClick = { confirmRevoke = dev },
                                                enabled = state.revokingId == null,
                                                tone = ButtonTone.Danger, compact = true,
                                            ) { Text(stringResource(if (state.revokingId == dev.deviceId) R.string.ops_revoking else R.string.ops_revoke_access)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            DiagnosticsTab.PLUGINS -> {
                val plugins = state.plugins
                Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OpsErrorBanner(state.pluginsError)
                    when {
                        state.pluginsAvailability.isUnavailable -> {
                            val code = (state.pluginsAvailability as? OpsAvailability.Unavailable)?.code ?: "diagnostics.v1"
                            OpsUnavailableCard(stringResource(R.string.ops_plugin_inventory), code, onRetry = { scope.launch { store.loadPlugins() } })
                        }
                        plugins == null && state.pluginsError != null -> Unit
                        plugins == null || state.pluginsLoading -> OpsLoadingRow(stringResource(R.string.ops_loading_plugin_inventory))
                        else -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            item(key = "plugins-summary") {
                                Text(
                                    stringResource(R.string.ops_plugins_summary, plugins.entries.size, plugins.activeCount) + (plugins.managementAvailable?.let { " · " + stringResource(R.string.ops_plugins_management, stringResource(if (it) R.string.ops_yes else R.string.ops_no)) } ?: ""),
                                    style = MaterialTheme.typography.bodySmall, color = colors.textMuted,
                                )
                            }
                            items(plugins.entries, key = { it.entryId }) { entry ->
                                ListRow(
                                    modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(colors.card),
                                    title = entry.title ?: entry.moduleName,
                                    subtitle = entry.diagnostic ?: entry.moduleName.takeIf { entry.title != null && entry.title != it },
                                    icon = WhaleIcons.Tool,
                                    trailing = {
                                        StatusPill(
                                            label = when {
                                                entry.diagnostic != null || entry.fiberPhase == "failed" -> stringResource(R.string.ops_status_failed)
                                                !entry.enabled -> stringResource(R.string.ops_status_disabled)
                                                entry.fiberPhase == "active" -> stringResource(R.string.ops_status_active)
                                                else -> stringResource(R.string.ops_status_inactive)
                                            },
                                            color = when {
                                                entry.diagnostic != null || entry.fiberPhase == "failed" -> colors.danger
                                                !entry.enabled -> colors.textFaint
                                                else -> colors.success
                                            },
                                        )
                                    },
                                )
                            }
                            if (plugins.presets.isNotEmpty()) {
                                item(key = "presets-header") {
                                    Text(stringResource(R.string.ops_agent_preset_compositions), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                                }
                                items(plugins.presets, key = { it.id }) { group ->
                                    SectionCard {
                                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Text(group.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                                if (group.isDefault) MetaTag(stringResource(R.string.ops_default_2))
                                                MetaTag(stringResource(R.string.ops_rows_count, group.rows.size))
                                            }
                                            group.broken?.let { Text(stringResource(R.string.ops_composition_error, it), color = colors.danger, style = MaterialTheme.typography.bodySmall) }
                                            group.rows.take(40).forEach { row ->
                                                Text("• ${row.moduleName} [${row.enabledLabel}${row.fiberPhase?.let { ", $it" } ?: ""}]", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = colors.textMuted)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    confirmRevoke?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmRevoke = null },
            title = { Text(stringResource(if (target.isCurrent) R.string.ops_revoke_this_phone_q else R.string.ops_revoke_this_device_q)) },
            text = {
                Text(
                    if (target.isCurrent)
                        stringResource(R.string.ops_revoke_self_body)
                    else stringResource(R.string.ops_revoke_other_body)
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRevoke = null
                    scope.launch {
                        performDiagnosticsRevoke(target, store, onSelfRevoked = {
                            if (onSelfRevokeCleanup != null) onSelfRevokeCleanup()
                            else forgetActivePairedHostAfterSelfRevoke(services)
                            onExitAfterSelfRevoke?.invoke()
                        })
                    }
                }) { Text(stringResource(R.string.ops_revoke), color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmRevoke = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }
}

@Composable
private fun DiagnosticsOverview(state: DiagnosticsOpsState) {
    val colors = WhaleTheme.colors
    var details by remember { mutableStateOf(false) }
    val readiness = state.readiness
    val link = state.link
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OpsErrorBanner(state.linkError)
        when {
            state.linkAvailability.isUnavailable -> OpsUnavailableCard(stringResource(R.string.ops_link_bridge),
                (state.linkAvailability as OpsAvailability.Unavailable).code)
            link != null -> ListGroup {
                ListRow(
                    title = link.hostTag?.takeIf { it.isNotBlank() } ?: link.server,
                    subtitle = stringResource(if (link.paired) R.string.ops_paired else R.string.ops_not_paired),
                    icon = WhaleIcons.Host, iconHue = colors.accent,
                    trailing = {
                        val gateway = when {
                            !link.gatewayOk -> stringResource(R.string.ops_gateway_error)
                            link.gatewayLatencyMs < 0 -> stringResource(R.string.ops_gateway_ok)
                            else -> stringResource(R.string.ops_gateway_ms, link.gatewayLatencyMs)
                        }
                        StatusPill(gateway, if (link.gatewayOk) colors.success else colors.danger)
                    },
                )
                RowDivider(49.dp)
                ListRow(stringResource(R.string.ops_push_registration), icon = WhaleIcons.Notifications,
                    value = stringResource(if (link.pushEnabled) R.string.ops_on else R.string.ops_off))
                RowDivider(49.dp)
                ListRow(stringResource(R.string.ops_technical_details), icon = WhaleIcons.Options,
                    onClick = { details = !details }, trailing = { Icon(if (details) WhaleIcons.Up else WhaleIcons.Down, null) })
                if (details) {
                    RowDivider(49.dp)
                    val uptime = link.uptimeMs?.let { stringResource(R.string.ops_uptime, it / 3600000, it / 60000 % 60) }
                    ListRow(title = "${link.server} · v${link.proto}.${link.minor}",
                        subtitle = listOfNotNull(uptime, link.pushMode, link.gatewayErrorCode).joinToString(" · "))
                    link.endpoints.forEach { (name, mounted) ->
                        RowDivider()
                        ListRow(name, value = stringResource(if (mounted) R.string.ops_mounted else R.string.ops_off))
                    }
                }
            }
            state.linkError == null -> OpsLoadingRow(stringResource(R.string.ops_checking_link_diagnostics))
        }
        OpsErrorBanner(state.readinessError)
        when {
            state.readinessAvailability.isUnavailable -> OpsUnavailableCard(stringResource(R.string.ops_host_readiness),
                (state.readinessAvailability as OpsAvailability.Unavailable).code)
            readiness != null -> ListGroup(
                title = stringResource(R.string.ops_host_readiness),
                trailing = {
                    val available = readiness.domains.count { it.available }
                    val complete = available == readiness.domains.size
                    val label = when {
                        !readiness.ready -> stringResource(R.string.ops_needs_attention)
                        !complete -> stringResource(R.string.ops_available_count, available, readiness.domains.size)
                        else -> stringResource(R.string.ops_ready)
                    }
                    StatusPill(label, if (readiness.ready && complete) colors.success else colors.warning)
                },
            ) {
                readiness.domains.sortedBy { it.available }.forEachIndexed { index, domain ->
                    if (index > 0) RowDivider()
                    val flags = domain.flags.filterKeys { it != "available" }
                    val subtitle = if (details) {
                        val yes = stringResource(R.string.ops_yes)
                        val no = stringResource(R.string.ops_no)
                        (listOfNotNull(domain.name, domain.mode) + flags.map { (k, v) -> "$k: ${if (v) yes else no}" }).joinToString(" · ")
                    } else if (domain.name == "jobs") {
                        listOfNotNull(
                            stringResource(R.string.ops_stop_unsupported).takeIf { flags["kill"] == false },
                            stringResource(R.string.ops_no_output_support).takeIf { flags["output"] == false },
                        ).joinToString(" · ")
                    } else null
                    ListRow(title = domainTitle(domain.name), subtitle = subtitle, trailing = {
                        StatusPill(stringResource(if (domain.available) R.string.ops_status_available else R.string.ops_status_unavailable),
                            if (domain.available) colors.success else colors.warning)
                    })
                }
                if (readiness.domains.isEmpty()) ListRow(stringResource(R.string.ops_no_domains), enabled = false)
            }
            state.readinessError == null -> OpsLoadingRow(stringResource(R.string.ops_checking_host_readiness))
        }
    }
}

@Composable
private fun domainTitle(key: String): String = when (key) {
    "fileReferences" -> stringResource(R.string.ops_references)
    "fileUpload", "fileUploads" -> stringResource(R.string.ops_uploads)
    "files" -> stringResource(R.string.ops_workspace_files)
    "jobs" -> stringResource(R.string.ops_background_jobs)
    "plugins" -> stringResource(R.string.ops_plugins)
    "schedule" -> stringResource(R.string.ops_scheduled_tasks)
    "search" -> stringResource(R.string.ops_search)
    "session", "sessions" -> stringResource(R.string.ops_session_list)
    "terminal" -> stringResource(R.string.ops_terminals_2)
    "push" -> stringResource(R.string.ops_push_registration)
    "team" -> stringResource(R.string.ops_team)
    "board" -> stringResource(R.string.ops_board)
    else -> key
}
