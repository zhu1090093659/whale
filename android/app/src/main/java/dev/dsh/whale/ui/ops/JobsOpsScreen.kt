package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.ops.JobOpsStore
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

@Composable
fun JobOpsSheet(store: JobOpsStore, fixedSessionId: String? = null, onDismiss: () -> Unit) {
    OpsSheetFrame(title = "Jobs & output", onClose = onDismiss) {
        JobOpsBody(store = store, fixedSessionId = fixedSessionId)
    }
}

@Composable
fun JobOpsScreen(store: JobOpsStore, onBack: (() -> Unit)? = null, fixedSessionId: String? = null) {
    OpsPageFrame(title = "Jobs & output", onBack = onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            JobOpsBody(store = store, fixedSessionId = fixedSessionId)
        }
    }
}

@Composable
internal fun JobOpsBody(store: JobOpsStore, fixedSessionId: String? = null) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val colors = WhaleTheme.colors
    var chosenSessionId by remember(fixedSessionId) { mutableStateOf(fixedSessionId) }
    var selectedTab by remember(chosenSessionId) { mutableStateOf(if (chosenSessionId != null) JobScope.SESSION else JobScope.UNOWNED) }
    var confirmKill by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { store.preflight(); store.startObserving() }
    LaunchedEffect(selectedTab, chosenSessionId) {
        if (selectedTab == JobScope.SESSION) {
            if (chosenSessionId != null) store.loadJobs(JobScope.SESSION, chosenSessionId)
        } else {
            store.loadJobs(JobScope.UNOWNED, null)
        }
    }

    val selected = state.selectedJob
    BackHandler(enabled = selected != null) { store.closeOutput() }

    if (selected != null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { store.closeOutput() }) { Text("‹ Jobs") }
                Text(selected.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                StatusPill(selected.status.word, statusHue(selected.status.word), live = selected.isActive)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterPill(selected = state.following, enabled = !state.outputEof && !state.outputAvailability.isUnavailable, onClick = { store.setFollowing(!state.following) }, label = { Text(if (state.following) "Following" else "Follow") })
                SecondaryButton(onClick = { scope.launch { store.reloadOutput() } }, enabled = !state.outputLoading && !state.outputAvailability.isUnavailable, compact = true) { Text("Reload") }
                SecondaryButton(onClick = { scope.launch { store.loadMoreOutput() } }, enabled = !state.outputEof && !state.outputLoadingMore && !state.outputLoading, compact = true) { Text(if (state.outputLoadingMore) "Reading…" else "Load more") }
                PrimaryButton(
                    onClick = { confirmKill = true },
                    enabled = selected.isActive && !state.killInFlight && !state.killAvailability.isUnavailable,
                    tone = ButtonTone.Danger, compact = true,
                ) { Text(if (state.killInFlight) "Stopping…" else "Stop job") }
            }
            Text(
                buildString {
                    append("Byte cursor: ${state.nextCursor ?: 0L}")
                    if (state.outputEof) append(" · EOF")
                    if (state.outputPages > 0) append(" · ${state.outputPages} page(s)")
                    if (state.killAvailability.isUnavailable) append(" · Stop unsupported")
                },
                style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
            )
            if (state.outputLossy || state.outputGap) {
                Text("Some output bytes were skipped or dropped by the host ring; shown text is marked lossy.", style = MaterialTheme.typography.bodySmall, color = colors.warning)
            }
            OpsNoticeBanner(state.killNotice, onDismiss = { store.clearFeedback() })
            OpsErrorBanner(state.killError, onDismiss = { store.clearFeedback() })
            OpsErrorBanner(state.outputError, onDismiss = { store.clearFeedback() })
            if (state.outputAvailability.isUnavailable) {
                val code = (state.outputAvailability as? OpsAvailability.Unavailable)?.code ?: "jobs.output.v1"
                OpsUnavailableCard("Job output streaming", code, onRetry = { scope.launch { store.reloadOutput() } })
            } else {
                val vertical = rememberScrollState()
                val horizontal = rememberScrollState()
                LaunchedEffect(state.outputText, state.following) {
                    if (state.following) vertical.scrollTo(vertical.maxValue)
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().background(colors.card, RoundedCornerShape(12.dp))
                        .verticalScroll(vertical).horizontalScroll(horizontal).padding(12.dp)
                ) {
                    SelectionContainer {
                        Text(
                            text = when {
                                state.outputText.isNotEmpty() -> state.outputText
                                state.outputLoading -> "Reading job output…"
                                else -> "(no output yet)"
                            },
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.text, softWrap = false,
                        )
                    }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (fixedSessionId == null) {
                val transport = rememberBridgeOpsTransport()
                if (transport != null) {
                    SessionScopePicker(
                        transport = transport,
                        selectedSessionId = chosenSessionId,
                        onSelect = { opt ->
                            chosenSessionId = opt.id
                            selectedTab = JobScope.SESSION
                        },
                    )
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterPill(selected = selectedTab == JobScope.SESSION, enabled = chosenSessionId != null, onClick = { selectedTab = JobScope.SESSION }, label = { Text("This session") })
                FilterPill(selected = selectedTab == JobScope.UNOWNED, onClick = { selectedTab = JobScope.UNOWNED }, label = { Text("Unowned") })
                Spacer(Modifier.weight(1f))
                SecondaryButton(onClick = {
                    scope.launch { store.loadJobs(selectedTab, if (selectedTab == JobScope.SESSION) chosenSessionId else null) }
                }, enabled = !state.rosterLoading && !state.rosterAvailability.isUnavailable, compact = true) { Text("Refresh") }
            }
            OpsErrorBanner(state.rosterError, onDismiss = { store.clearFeedback() })
            if (state.rosterAvailability.isUnavailable) {
                val code = (state.rosterAvailability as? OpsAvailability.Unavailable)?.code ?: "jobs.v1"
                OpsUnavailableCard("Background jobs", code, onRetry = { scope.launch { store.loadJobs(selectedTab, chosenSessionId) } })
            } else if (state.rosterLoading) {
                OpsLoadingRow("Loading jobs…")
            } else if (state.jobs.isEmpty()) {
                EmptyState(title = "No jobs in this scope", detail = "Background jobs owned by this session (or unowned jobs) appear here while they run and after they settle.")
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.jobs, key = { it.id }) { job ->
                        SectionCard(onClick = { scope.launch { store.openJob(job, chosenSessionId) } }) {
                            ListRow(
                                title = job.title,
                                subtitle = listOf(job.kind, job.status.word).filter { it.isNotBlank() }.joinToString(" · "),
                                icon = WhaleIcons.Jobs,
                                chevron = true,
                                trailing = { StatusPill(job.status.word, statusHue(job.status.word), live = job.isActive) },
                            )
                        }
                    }
                }
            }
        }
    }

    if (confirmKill) {
        AlertDialog(
            onDismissRequest = { confirmKill = false },
            title = { Text("Stop this job on the host?") },
            text = { Text("Sends one stop request (job/kill) to the host. It is never retried automatically if the connection drops; check the job status afterwards.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmKill = false
                    scope.launch { store.kill() }
                }) { Text("Stop job", color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmKill = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun statusHue(word: String) = when (word) {
    "running" -> WhaleTheme.colors.running
    "stopping" -> WhaleTheme.colors.warning
    "completed" -> WhaleTheme.colors.success
    "killed", "failed" -> WhaleTheme.colors.danger
    else -> WhaleTheme.colors.textMuted
}