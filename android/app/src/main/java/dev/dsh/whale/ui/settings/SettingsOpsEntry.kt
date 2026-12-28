package dev.dsh.whale.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.ops.DiagnosticsOpsStore
import dev.dsh.whale.ops.FileOpsStore
import dev.dsh.whale.ops.JobOpsStore
import dev.dsh.whale.ops.ScheduleOpsStore
import dev.dsh.whale.ops.TerminalOpsStore
import dev.dsh.whale.ui.ops.DiagnosticsOpsScreen
import dev.dsh.whale.ui.ops.forgetActivePairedHostAfterSelfRevoke
import dev.dsh.whale.ui.ops.FileOpsScreen
import dev.dsh.whale.ui.ops.JobOpsScreen
import dev.dsh.whale.ui.ops.ScheduleOpsScreen
import dev.dsh.whale.ui.ops.TerminalOpsScreen
import dev.dsh.whale.ui.ops.rememberBridgeOpsTransport

enum class SettingsOpsDestination { SCHEDULES, JOBS, FILES, TERMINALS, DIAGNOSTICS, OVERVIEW, PUSH }

@Composable
internal fun SettingsOpsDestinationContent(
    destination: SettingsOpsDestination,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when (destination) {
        SettingsOpsDestination.OVERVIEW -> {
            MultiHostOverviewSettingsScreen(onBack = onBack, modifier = modifier)
            return
        }
        SettingsOpsDestination.PUSH -> {
            PushPreferencesSettingsScreen(onBack = onBack, modifier = modifier)
            return
        }
        else -> Unit
    }
    val transport = rememberBridgeOpsTransport()
    LaunchedEffect(transport) { if (transport == null) onBack() }
    if (transport == null) return
    when (destination) {
        SettingsOpsDestination.SCHEDULES -> {
            val store = remember { ScheduleOpsStore(transport) }
            DisposableEffect(store) { onDispose { store.close() } }
            Box(modifier) { ScheduleOpsScreen(store = store, onBack = onBack) }
        }
        SettingsOpsDestination.JOBS -> {
            val store = remember { JobOpsStore(transport) }
            DisposableEffect(store) { onDispose { store.close() } }
            Box(modifier) { JobOpsScreen(store = store, onBack = onBack) }
        }
        SettingsOpsDestination.FILES -> {
            val store = remember { FileOpsStore(transport) }
            DisposableEffect(store) { onDispose { store.closePreview() } }
            Box(modifier) { FileOpsScreen(store = store, onBack = onBack) }
        }
        SettingsOpsDestination.TERMINALS -> {
            val store = remember { TerminalOpsStore(transport) }
            DisposableEffect(store) { onDispose { store.close() } }
            Box(modifier) { TerminalOpsScreen(store = store, onBack = onBack) }
        }
        SettingsOpsDestination.OVERVIEW, SettingsOpsDestination.PUSH -> Unit
        SettingsOpsDestination.DIAGNOSTICS -> {
            val store = remember { DiagnosticsOpsStore(transport) }
            val context = LocalContext.current
            val services = remember(context) { (context.applicationContext as? WhaleApplication)?.services }
            Box(modifier) {
                DiagnosticsOpsScreen(
                    store = store,
                    onBack = onBack,
                    onSelfRevokeCleanup = { forgetActivePairedHostAfterSelfRevoke(services) },
                )
            }
        }
    }
}