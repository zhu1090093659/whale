package dev.dsh.whale.ui.ops

import androidx.compose.foundation.horizontalScroll
import dev.dsh.whale.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalContext
import dev.dsh.whale.AndroidServices
import dev.dsh.whale.WhaleApplication
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.ops.DeviceSummary
import dev.dsh.whale.ops.DiagnosticsOpsStore
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SecondaryButton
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
) {
    OpsPageFrame(title = stringResource(R.string.ops_host_diagnostics_devices), onBack = onBack) {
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
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterPill(selected = tab == DiagnosticsTab.OVERVIEW, onClick = { tab = DiagnosticsTab.OVERVIEW }, label = { Text(stringResource(R.string.ops_overview)) })
            FilterPill(selected = tab == DiagnosticsTab.DEVICES, onClick = { tab = DiagnosticsTab.DEVICES }, label = { Text(stringResource(R.string.ops_devices)) })
            FilterPill(selected = tab == DiagnosticsTab.PLUGINS, onClick = { tab = DiagnosticsTab.PLUGINS }, label = { Text(stringResource(R.string.ops_plugins)) })
            SecondaryButton(onClick = { scope.launch { store.refreshAll() } }, compact = true) { Text(stringResource(R.string.ops_refresh_all)) }
        }

        when (tab) {
            DiagnosticsTab.OVERVIEW -> {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    item(key = "link-card") {
                        SectionCard {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(stringResource(R.string.ops_link_bridge), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                if (state.linkAvailability.isUnavailable) {
                                    Text(stringResource(R.string.ops_not_available_on_this_host, (state.linkAvailability as? OpsAvailability.Unavailable)?.code ?: "—"), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                } else state.link?.let { link ->
                                    Text("${link.server} · proto ${link.proto} / minor ${link.minor}${link.hostTag?.let { " · $it" } ?: ""}", style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                                    Text(stringResource(R.string.ops_link_summary, stringResource(if (link.paired) R.string.ops_yes else R.string.ops_no), link.pushMode, stringResource(if (link.pushEnabled) R.string.ops_on else R.string.ops_off), link.uptimeMs?.let { "${it / 1000}s" } ?: "—"), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        StatusPill(if (link.gatewayOk) stringResource(R.string.ops_gateway_ms, link.gatewayLatencyMs) else stringResource(R.string.ops_gateway_error), if (link.gatewayOk) colors.success else colors.danger)
                                        link.gatewayErrorCode?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = colors.danger) }
                                    }
                                    Text(stringResource(R.string.ops_endpoint_mount_flags), style = MaterialTheme.typography.labelSmall, color = colors.textFaint)
                                    FlowEndpointChips(link.endpoints)
                                } ?: OpsLoadingRow(stringResource(R.string.ops_checking_link_diagnostics))
                                state.linkError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.danger) }
                            }
                        }
                    }
                    item(key = "readiness-head") {
                        Text(stringResource(R.string.ops_domain_readiness_host_readiness), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                    if (state.readinessAvailability.isUnavailable) {
                        item(key = "readiness-unavailable") {
                            val code = (state.readinessAvailability as? OpsAvailability.Unavailable)?.code ?: "host.ops.v1"
                            OpsUnavailableCard(stringResource(R.string.ops_host_readiness), code, onRetry = { scope.launch { store.loadReadiness() } })
                        }
                    } else state.readiness?.let { r ->
                        items(r.domains, key = { it.name }) { domain ->
                            val yesWord = stringResource(R.string.ops_yes)
                            val noWord = stringResource(R.string.ops_no)
                            ListRow(
                                title = domain.name,
                                subtitle = domain.flags.filterKeys { it != "available" }.entries.joinToString(", ") { (k, v) -> "$k=${if (v) yesWord else noWord}" } + (domain.mode?.let { " mode=$it" } ?: ""),
                                trailing = { StatusPill(stringResource(if (domain.available) R.string.ops_status_available else R.string.ops_status_unavailable), if (domain.available) colors.success else colors.warning) },
                            )
                        }
                    } ?: item(key = "readiness-loading") { OpsLoadingRow(stringResource(R.string.ops_checking_host_readiness)) }
                }
            }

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
                        plugins == null || state.pluginsLoading -> OpsLoadingRow(stringResource(R.string.ops_loading_plugin_inventory))
                        else -> LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            item(key = "plugins-summary") {
                                Text(
                                    stringResource(R.string.ops_plugins_summary, plugins.entries.size, plugins.activeCount) + (plugins.managementAvailable?.let { " · " + stringResource(R.string.ops_plugins_management, it) } ?: ""),
                                    style = MaterialTheme.typography.bodySmall, color = colors.textMuted,
                                )
                            }
                            items(plugins.entries, key = { it.entryId }) { entry ->
                                val fiberNone = stringResource(R.string.ops_none)
                                val fiberLabel = stringResource(R.string.ops_fiber_phase, entry.fiberPhase ?: fiberNone)
                                ListRow(
                                    title = entry.title ?: entry.moduleName,
                                    subtitle = buildString {
                                        append(entry.moduleName)
                                        append(" · $fiberLabel")
                                        entry.diagnostic?.let { append(" · $it") }
                                    },
                                    icon = WhaleIcons.Tool,
                                    trailing = {
                                        StatusPill(
                                            label = when {
                                                entry.diagnostic != null || entry.fiberPhase == "failed" -> stringResource(R.string.ops_status_failed)
                                                !entry.enabled -> stringResource(R.string.ops_status_disabled)
                                                entry.fiberPhase == "active" -> stringResource(R.string.ops_status_active)
                                                else -> entry.fiberPhase ?: stringResource(R.string.ops_status_inactive)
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
private fun FlowEndpointChips(endpoints: Map<String, Boolean>) {
    val colors = WhaleTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        endpoints.entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { (name, mounted) ->
                    Text(
                        "$name: ${if (mounted) stringResource(R.string.ops_mounted) else stringResource(R.string.ops_off)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (mounted) colors.success else colors.textFaint,
                    )
                }
            }
        }
    }
}