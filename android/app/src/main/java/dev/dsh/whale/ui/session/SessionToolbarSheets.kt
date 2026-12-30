package dev.dsh.whale.ui.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.JobOpsStore
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.ScheduleOpsStore
import dev.dsh.whale.ops.TerminalOpsStore
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SegmentedTabs
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.ops.FileOpsSheet
import dev.dsh.whale.ui.ops.JobOpsSheet
import dev.dsh.whale.ui.ops.ScheduleOpsSheet
import dev.dsh.whale.ui.ops.TerminalOpsSheet
import dev.dsh.whale.ui.ops.rememberBridgeOpsTransport

enum class SessionOpsTool { JOBS, FILES, TERMINALS, SCHEDULES }

/** Tools surfaced in SessionDetail overflow menu, strictly gated on negotiated (and non-withdrawn) capabilities. */
fun availableSessionOpsTools(capabilities: Set<String>): List<SessionOpsTool> = buildList {
    if (OpsCapability.JOBS_OUTPUT in capabilities || OpsCapability.JOBS_KILL in capabilities) add(SessionOpsTool.JOBS)
    if (OpsCapability.FILES_READ in capabilities) add(SessionOpsTool.FILES)
    if (OpsCapability.TERMINAL in capabilities) add(SessionOpsTool.TERMINALS)
    if (OpsCapability.SCHEDULE in capabilities) add(SessionOpsTool.SCHEDULES)
}

@Composable
internal fun SessionMenuSheet(
    onDismiss: () -> Unit,
    chat: @Composable () -> Unit,
    tools: @Composable () -> Unit,
    manage: @Composable () -> Unit,
) {
    var tab by remember { mutableIntStateOf(0) }
    WhaleSheet(onDismissRequest = onDismiss) {
        SessionSheetTitle(stringResource(R.string.session_menu_cd), onDismiss)
        SegmentedTabs(
            labels = listOf(stringResource(R.string.session_menu_chat), stringResource(R.string.session_menu_tools),
                stringResource(R.string.session_menu_manage)),
            selectedIndex = tab, onSelect = { tab = it },
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        key(tab) {
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(16.dp)) {
                ListGroup {
                    when (tab) {
                        0 -> chat()
                        1 -> tools()
                        else -> manage()
                    }
                }
            }
        }
    }
}

@Composable
internal fun SessionSheetTitle(title: String, onDismiss: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 56.dp), contentAlignment = Alignment.Center) {
        Text(title, Modifier.padding(horizontal = 76.dp), style = MaterialTheme.typography.titleMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        QuietButton(onClick = onDismiss, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 8.dp)) {
            Text(stringResource(R.string.session_activity_done))
        }
    }
}

@Composable
fun SessionOpsToolbarMenuItems(
    capabilities: Set<String>,
    onSelect: (SessionOpsTool) -> Unit,
) {
    val tools = availableSessionOpsTools(capabilities)
    if (tools.isEmpty()) return
    RowDivider()
    tools.forEach { tool ->
        when (tool) {
            SessionOpsTool.JOBS -> ListRow(stringResource(R.string.ops_job_output_and_stop), onClick = { onSelect(tool) }, icon = WhaleIcons.Jobs)
            SessionOpsTool.FILES -> ListRow(stringResource(R.string.ops_workspace_files_read_only), onClick = { onSelect(tool) }, icon = WhaleIcons.Folder)
            SessionOpsTool.TERMINALS -> ListRow(stringResource(R.string.ops_menu_terminals), onClick = { onSelect(tool) }, icon = WhaleIcons.Command)
            SessionOpsTool.SCHEDULES -> ListRow(stringResource(R.string.ops_menu_scheduled_tasks), onClick = { onSelect(tool) }, icon = WhaleIcons.Schedule)
        }
    }
}

/** Hosts the modal sheets for [SessionOpsTool]; bridges come from the shared BridgeClient (single WebSocket). */
@Composable
fun SessionOpsToolbarSheets(
    activeTool: SessionOpsTool?,
    sessionId: String,
    onDismiss: () -> Unit,
) {
    val tool = activeTool ?: return
    val transport = rememberBridgeOpsTransport() ?: return
    key(tool, sessionId) {
        when (tool) {
            SessionOpsTool.JOBS -> {
                val store = remember { JobOpsStore(transport) }
                DisposableEffect(store) { onDispose { store.close() } }
                JobOpsSheet(store = store, fixedSessionId = sessionId, onDismiss = onDismiss)
            }
            SessionOpsTool.FILES -> {
                val store = remember { FileOpsStore(transport) }
                DisposableEffect(store) { onDispose { store.closePreview() } }
                FileOpsSheet(store = store, fixedSessionId = sessionId, onDismiss = onDismiss)
            }
            SessionOpsTool.TERMINALS -> {
                val store = remember { TerminalOpsStore(transport) }
                DisposableEffect(store) { onDispose { store.close() } }
                TerminalOpsSheet(store = store, sessionId = sessionId, onDismiss = onDismiss)
            }
            SessionOpsTool.SCHEDULES -> {
                val store = remember { ScheduleOpsStore(transport) }
                DisposableEffect(store) { onDispose { store.close() } }
                ScheduleOpsSheet(store = store, initialSessionId = sessionId, onDismiss = onDismiss)
            }
        }
    }
}
