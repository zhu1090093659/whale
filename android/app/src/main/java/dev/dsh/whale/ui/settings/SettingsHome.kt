package dev.dsh.whale.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.ui.components.IconTile
import dev.dsh.whale.ui.components.InitialAvatar
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PageHeader
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.SwitchRow
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme

enum class SettingsPage {
    HOME, CONNECTION, ACCOUNT, PLAN, VAULT, SERVERS;

    /** Pages drawn by the account route, which must stay composed between them to keep a pending sign-in alive. */
    val isAccount: Boolean get() = this == ACCOUNT || this == PLAN || this == VAULT || this == SERVERS
}

internal data class SettingsHomeState(
    val signedIn: Boolean = false,
    val name: String? = null,
    val email: String? = null,
    val tier: String? = null,
    val linkLabel: String = "",
    val linkColor: Color = Color.Unspecified,
    val linkBusy: Boolean = false,
    val hosts: List<PairedHost> = emptyList(),
    val activeHostId: String? = null,
    val serverConfigured: Boolean = true,
    val version: String = "",
    val autoCheckUpdates: Boolean = true,
    val updateChecking: Boolean = false,
    val updateAvailableVersion: String? = null,
    val updateReadyToInstall: Boolean = false,
)

/** One list for everything that used to sit behind two nested rows of tabs. Rows state the current value; pages change it. */
@Composable
internal fun SettingsHome(
    state: SettingsHomeState,
    onOpen: (SettingsPage) -> Unit,
    onSelectHost: (PairedHost) -> Unit,
    onOpenPrivacy: () -> Unit,
    modifier: Modifier = Modifier,
    onCheckUpdates: () -> Unit = {},
    onToggleAutoUpdate: (Boolean) -> Unit = {},
) {
    val colors = WhaleTheme.colors
    var opsDestination by rememberSaveable { mutableStateOf<SettingsOpsDestination?>(null) }
    if (opsDestination != null) {
        BackHandler(enabled = true) { opsDestination = null }
        SettingsOpsDestinationContent(
            destination = opsDestination!!,
            onBack = { opsDestination = null },
            modifier = modifier,
        )
        return
    }
    Column(modifier.fillMaxSize().background(colors.canvas)) {
        PageHeader(title = stringResource(R.string.settings_title))
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 680.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                SectionCard(onClick = { onOpen(SettingsPage.ACCOUNT) }) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (state.signedIn) InitialAvatar(state.name ?: state.email ?: "W", size = 50.dp) else IconTile(WhaleIcons.Person, size = 50.dp)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                if (state.signedIn) state.name ?: state.email.orEmpty() else stringResource(R.string.settings_sign_in_title),
                                style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            val detail = if (state.signedIn) state.email.takeIf { state.name != null } else stringResource(R.string.settings_sign_in_detail)
                            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        if (state.signedIn && state.tier != null) MetaTag(state.tier, emphasized = true)
                        Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(17.dp))
                    }
                }

                ListGroup(
                    title = stringResource(R.string.settings_group_host),
                    footer = if (state.hosts.size > 1) stringResource(R.string.settings_switch_host_hint) else null,
                ) {
                    ListRow(
                        title = stringResource(R.string.settings_connection_and_pairing),
                        icon = WhaleIcons.Link,
                        chevron = true,
                        onClick = { onOpen(SettingsPage.CONNECTION) },
                        trailing = { StatusPill(state.linkLabel, state.linkColor, live = state.linkBusy) },
                    )
                    state.hosts.forEach { host ->
                        val active = host.id == state.activeHostId
                        RowDivider(49.dp)
                        ListRow(
                            title = host.alias,
                            subtitle = host.origin,
                            monoSubtitle = true,
                            icon = WhaleIcons.Host,
                            iconHue = if (active) colors.accent else null,
                            onClick = { if (active) onOpen(SettingsPage.CONNECTION) else onSelectHost(host) },
                            trailing = if (active) ({ Icon(WhaleIcons.Check, contentDescription = stringResource(R.string.settings_active_host), tint = colors.accent, modifier = Modifier.size(19.dp)) }) else null,
                        )
                    }
                    if (state.hosts.isEmpty()) {
                        RowDivider(49.dp)
                        ListRow(
                            title = stringResource(R.string.settings_pair_new), subtitle = stringResource(R.string.no_paired_hosts),
                            icon = WhaleIcons.QrCode, iconHue = colors.accent, chevron = true, onClick = { onOpen(SettingsPage.CONNECTION) },
                        )
                    }
                }

                ListGroup(
                    title = stringResource(R.string.ops_multi_host_push),
                    footer = "Aggregate approvals/questions across paired hosts; per-host push registration and preferences.",
                ) {
                    ListRow(stringResource(R.string.ops_multi_host_inbox), subtitle = stringResource(R.string.ops_cross_host_approvals_questions_and_failures_with), icon = WhaleIcons.Tasks, chevron = true, onClick = { opsDestination = SettingsOpsDestination.OVERVIEW })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.ops_push_notification_preferences), subtitle = stringResource(R.string.ops_per_host_push_registration_status_tier_quiet_hou), icon = WhaleIcons.Info, chevron = true, onClick = { opsDestination = SettingsOpsDestination.PUSH })
                }

                ListGroup(
                    title = stringResource(R.string.ops_agent_operations),
                    footer = "Jobs output/stop, read-only files, interactive terminals and schedules are also in a session's menu.",
                ) {
                    ListRow(stringResource(R.string.ops_scheduled_tasks), subtitle = stringResource(R.string.ops_host_schedule_crud_run_history_and_conflict_chec), icon = WhaleIcons.Schedule, chevron = true, onClick = { opsDestination = SettingsOpsDestination.SCHEDULES })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.ops_jobs_output), subtitle = stringResource(R.string.ops_cursor_follow_job_output_and_stop_jobs), icon = WhaleIcons.Jobs, chevron = true, onClick = { opsDestination = SettingsOpsDestination.JOBS })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.ops_workspace_files), subtitle = stringResource(R.string.ops_read_only_directory_search_and_preview), icon = WhaleIcons.Folder, chevron = true, onClick = { opsDestination = SettingsOpsDestination.FILES })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.ops_terminals_2), subtitle = stringResource(R.string.ops_interactive_full_duplex_shell_attachments), icon = WhaleIcons.Command, chevron = true, onClick = { opsDestination = SettingsOpsDestination.TERMINALS })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.ops_diagnostics_devices_plugins), subtitle = stringResource(R.string.ops_link_readiness_revoke_paired_devices_plugin_inve), icon = WhaleIcons.Server, chevron = true, onClick = { opsDestination = SettingsOpsDestination.DIAGNOSTICS })
                }

                ListGroup(title = stringResource(R.string.settings_group_account)) {
                    ListRow(stringResource(R.string.settings_plan), icon = WhaleIcons.Plan, value = state.tier, chevron = true, onClick = { onOpen(SettingsPage.PLAN) })
                    RowDivider(49.dp)
                    ListRow(stringResource(R.string.settings_vault), icon = WhaleIcons.Vault, chevron = true, onClick = { onOpen(SettingsPage.VAULT) })
                    RowDivider(49.dp)
                    ListRow(
                        stringResource(R.string.settings_servers), icon = WhaleIcons.Server,
                        value = if (state.serverConfigured) null else stringResource(R.string.settings_not_configured),
                        chevron = true, onClick = { onOpen(SettingsPage.SERVERS) },
                    )
                }

                ListGroup(title = stringResource(R.string.settings_group_about)) {
                    ListRow(stringResource(R.string.settings_open_source), icon = WhaleIcons.Legal, chevron = true, onClick = onOpenPrivacy)
                    RowDivider(49.dp)
                    SwitchRow(
                        title = stringResource(R.string.update_ui_auto_check_title),
                        subtitle = stringResource(R.string.update_ui_auto_check_subtitle),
                        checked = state.autoCheckUpdates,
                        onCheckedChange = onToggleAutoUpdate,
                        icon = WhaleIcons.Refresh,
                    )
                    RowDivider(49.dp)
                    val updateSubtitle = when {
                        state.updateReadyToInstall -> stringResource(R.string.update_ui_row_ready)
                        state.updateAvailableVersion != null -> stringResource(R.string.update_ui_row_available, state.updateAvailableVersion)
                        state.updateChecking -> stringResource(R.string.update_ui_row_checking)
                        else -> stringResource(R.string.update_ui_row_idle)
                    }
                    val updateHighlighted = state.updateAvailableVersion != null || state.updateReadyToInstall
                    ListRow(
                        stringResource(R.string.settings_version),
                        subtitle = updateSubtitle,
                        icon = if (updateHighlighted) WhaleIcons.Download else WhaleIcons.Info,
                        iconHue = if (updateHighlighted) colors.accent else null,
                        value = state.version,
                        chevron = true,
                        onClick = onCheckUpdates,
                    )
                }
            }
        }
    }
}
