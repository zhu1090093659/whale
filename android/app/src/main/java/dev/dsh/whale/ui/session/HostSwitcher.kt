package dev.dsh.whale.ui.session

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.PairedHost
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.host.HostAggregateSummary
import dev.dsh.whale.host.MultiHostOverview
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.components.groupedShape
import dev.dsh.whale.ui.theme.WhaleTheme

/** One bounded control so long relay names never push search and filters off the header. */
@Composable
internal fun HostChip(name: String, state: SessionState, attention: Int, onClick: () -> Unit) {
    val color = linkColor(state)
    val status = linkLabel(state)
    val description = stringResource(R.string.host_active_label, name, status)
    val action = stringResource(R.string.host_switch)
    BoxWithConstraints {
        val showStatus = maxWidth >= 250.dp && status.length <= 7
        Row(
            Modifier.widthIn(max = (maxWidth * 0.66f).coerceAtMost(240.dp)).heightIn(min = 44.dp)
                .clip(CircleShape).clickable(role = Role.Button, onClickLabel = action, onClick = onClick)
                .semantics { contentDescription = description }.padding(vertical = 6.dp)
                .background(WhaleTheme.colors.soft(color), CircleShape).padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StatusDot(color, size = 7.dp, live = state.link is LinkState.Connecting || state.link is LinkState.Retrying)
            Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge,
                color = WhaleTheme.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (showStatus) {
                Text(status, style = MaterialTheme.typography.labelSmall, color = color, maxLines = 1)
            }
            if (attention > 0) {
                val pending = stringResource(R.string.host_inbox_count, attention)
                Text(if (attention > 99) "99+" else attention.toString(), Modifier.semantics { contentDescription = pending },
                    color = WhaleTheme.colors.warning, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            }
            Icon(WhaleIcons.Down, contentDescription = null, tint = color, modifier = Modifier.size(15.dp))
        }
    }
}

@Composable
internal fun HostSwitcherSheet(
    hosts: List<PairedHost>,
    activeId: String?,
    overview: MultiHostOverview,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
    onInbox: () -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = WhaleTheme.colors
    val ordered = remember(hosts, activeId) { hosts.sortedByDescending { it.id == activeId } }
    val names = remember(hosts, overview.byHost) {
        hosts.associate { it.id to it.displayName(overview.byHost[it.id]?.hostTag) }
    }
    val duplicates = remember(names) { names.values.groupingBy { it }.eachCount().filterValues { it > 1 }.keys }
    WhaleSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.82f).dp)
                .padding(horizontal = 16.dp).padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.host_switch), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                QuietButton(onClick = { onDismiss(); onAdd() }) { ButtonLabel(stringResource(R.string.host_add), WhaleIcons.Add) }
                IconAction(WhaleIcons.Close, stringResource(R.string.ops_close_description), onDismiss, tint = colors.textMuted)
            }
            LazyColumn(Modifier.weight(1f, fill = false)) {
                itemsIndexed(ordered, key = { _, host -> host.id }) { index, host ->
                    val active = host.id == activeId
                    val name = names.getValue(host.id)
                    val summary = overview.byHost[host.id]
                    Column(Modifier.clip(groupedShape(index == 0, index == ordered.lastIndex)).background(colors.card)) {
                        if (index > 0) RowDivider(49.dp)
                        ListRow(
                            title = name, icon = WhaleIcons.Host, iconHue = if (active) colors.accent else null,
                            subtitle = listOfNotNull(host.origin.takeIf { name in duplicates }, hostStatus(summary)).joinToString("\n"),
                            onClick = { onDismiss(); if (!active) onSelect(host.id) },
                            trailing = {
                                if (active) Icon(WhaleIcons.Check, stringResource(R.string.settings_active_host),
                                    tint = colors.accent, modifier = Modifier.size(20.dp))
                            },
                        )
                    }
                }
            }
            SectionCard {
                ListRow(stringResource(R.string.ops_multi_host_inbox), icon = WhaleIcons.Empty, chevron = true,
                    onClick = { onDismiss(); onInbox() }, trailing = {
                        if (overview.todos.isNotEmpty()) {
                            val count = stringResource(R.string.host_inbox_count, overview.todos.size)
                            Text(overview.todos.size.toString(), Modifier.semantics { contentDescription = count }
                                .background(colors.accentSoft, CircleShape).padding(horizontal = 9.dp, vertical = 3.dp),
                                color = colors.accent, style = MaterialTheme.typography.labelMedium)
                        }
                    })
                RowDivider(49.dp)
                ListRow(stringResource(R.string.host_manage), icon = WhaleIcons.Settings, chevron = true,
                    onClick = { onDismiss(); onManage() })
            }
        }
    }
}

@Composable
private fun hostStatus(summary: HostAggregateSummary?): String {
    if (summary == null || !summary.isLive) return stringResource(when (summary?.linkWord) {
        null, "connecting" -> R.string.connection_state_connecting
        "retrying" -> R.string.connection_state_retrying
        "unpaired" -> R.string.connection_state_live_unpaired
        else -> R.string.ops_offline
    })
    return listOfNotNull(
        stringResource(R.string.ops_online),
        if (summary.runningCount > 0) stringResource(R.string.host_running, summary.runningCount) else null,
        if (summary.waitingCount > 0) stringResource(R.string.host_waiting, summary.waitingCount) else null,
        if (summary.failureCount > 0) stringResource(R.string.host_issues, summary.failureCount) else null,
    ).joinToString(" · ")
}
