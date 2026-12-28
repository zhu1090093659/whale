package dev.dsh.whale.ui.session

import androidx.compose.ui.res.stringResource
import dev.dsh.whale.R
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.JobOpsStore
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.ScheduleOpsStore
import dev.dsh.whale.ops.TerminalOpsStore
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenuItem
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
fun SessionOpsToolbarMenuItems(
    capabilities: Set<String>,
    onSelect: (SessionOpsTool) -> Unit,
) {
    val tools = availableSessionOpsTools(capabilities)
    if (tools.isEmpty()) return
    MenuDivider()
    tools.forEach { tool ->
        when (tool) {
            SessionOpsTool.JOBS -> WhaleMenuItem(stringResource(R.string.ops_job_output_and_stop), { onSelect(tool) }, icon = WhaleIcons.Jobs)
            SessionOpsTool.FILES -> WhaleMenuItem(stringResource(R.string.ops_workspace_files_read_only), { onSelect(tool) }, icon = WhaleIcons.Folder)
            SessionOpsTool.TERMINALS -> WhaleMenuItem(stringResource(R.string.ops_menu_terminals), { onSelect(tool) }, icon = WhaleIcons.Command)
            SessionOpsTool.SCHEDULES -> WhaleMenuItem(stringResource(R.string.ops_menu_scheduled_tasks), { onSelect(tool) }, icon = WhaleIcons.Schedule)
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