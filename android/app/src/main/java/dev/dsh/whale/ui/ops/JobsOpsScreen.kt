package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import dev.dsh.whale.R
import androidx.compose.ui.res.stringResource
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
import dev.dsh.whale.ops.SessionScopeOption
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
    OpsSheetFrame(title = stringResource(R.string.ops_jobs_output), onClose = onDismiss) {
        JobOpsBody(store = store, fixedSessionId = fixedSessionId)
    }
}

@Composable
fun JobOpsScreen(store: JobOpsStore, onBack: (() -> Unit)? = null, fixedSessionId: String? = null) {
    OpsPageFrame(title = stringResource(R.string.ops_jobs_output), onBack = onBack) {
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
    var chosenOption by remember { mutableStateOf<SessionScopeOption?>(null) }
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
                QuietButton(onClick = { store.closeOutput() }) { Text(stringResource(R.string.ops_jobs)) }
                Text(selected.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                StatusPill(selected.status.word, statusHue(selected.status.word), live = selected.isActive)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterPill(selected = state.following, enabled = !state.outputEof && !state.outputAvailability.isUnavailable, onClick = { store.setFollowing(!state.following) }, label = { Text(stringResource(if (state.following) R.string.ops_following else R.string.ops_follow)) })
                SecondaryButton(onClick = { scope.launch { store.reloadOutput() } }, enabled = !state.outputLoading && !state.outputAvailability.isUnavailable, compact = true) { Text(stringResource(R.string.ops_reload)) }
                SecondaryButton(onClick = { scope.launch { store.loadMoreOutput() } }, enabled = !state.outputEof && !state.outputLoadingMore && !state.outputLoading, compact = true) { Text(stringResource(if (state.outputLoadingMore) R.string.ops_reading else R.string.ops_load_more)) }
                PrimaryButton(
                    onClick = { confirmKill = true },
                    enabled = selected.isActive && !state.killInFlight && !state.killAvailability.isUnavailable,
                    tone = ButtonTone.Danger, compact = true,
                ) { Text(stringResource(if (state.killInFlight) R.string.ops_stopping else R.string.ops_stop_job)) }
            }
            Text(
                buildString {
                    append(stringResource(R.string.ops_byte_cursor, state.nextCursor ?: 0L))
                    if (state.outputEof) append(" · " + stringResource(R.string.ops_eof))
                    if (state.outputPages > 0) append(" · " + stringResource(R.string.ops_output_pages, state.outputPages))
                    if (state.killAvailability.isUnavailable) append(" · " + stringResource(R.string.ops_stop_unsupported))
                },
                style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
            )
            if (state.outputLossy || state.outputGap) {
                Text(stringResource(R.string.ops_some_output_bytes_were_skipped_or_dropped_by_the), style = MaterialTheme.typography.bodySmall, color = colors.warning)
            }
            OpsNoticeBanner(state.killNotice, onDismiss = { store.clearFeedback() })
            OpsErrorBanner(state.killError, onDismiss = { store.clearFeedback() })
            OpsErrorBanner(state.outputError, onDismiss = { store.clearFeedback() })
            if (state.outputAvailability.isUnavailable) {
                val code = (state.outputAvailability as? OpsAvailability.Unavailable)?.code ?: "jobs.output.v1"
                OpsUnavailableCard(stringResource(R.string.ops_job_output_streaming), code, onRetry = { scope.launch { store.reloadOutput() } })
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
                                state.outputLoading -> stringResource(R.string.ops_reading_job_output)
                                else -> stringResource(R.string.ops_no_output_yet)
                            },
                            fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = colors.text, softWrap = false,
                        )
                    }
                }
            }
        }
    } else if (fixedSessionId == null && chosenSessionId == null) {
        // Entry: the workspace list first, then this page's own tabs.
        val transport = rememberBridgeOpsTransport()
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OpsErrorBanner(state.rosterError, onDismiss = { store.clearFeedback() })
            Text(stringResource(R.string.ops_pick_a_workspace_to_see_its_jobs), style = MaterialTheme.typography.bodyMedium, color = colors.textMuted)
            if (transport != null) {
                WorkspaceScopePicker(
                    transport = transport,
                    onSelect = { opt ->
                        chosenOption = opt
                        chosenSessionId = opt.id
                        selectedTab = JobScope.SESSION
                    },
                )
            }
        }
    } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (fixedSessionId == null) {
                ScopeHeader(
                    title = chosenOption?.title ?: chosenSessionId.orEmpty(),
                    subtitle = chosenOption?.cwd,
                    onChange = { chosenOption = null; chosenSessionId = null },
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterPill(selected = selectedTab == JobScope.SESSION, enabled = chosenSessionId != null, onClick = { selectedTab = JobScope.SESSION }, label = { Text(stringResource(R.string.ops_this_session)) })
                FilterPill(selected = selectedTab == JobScope.UNOWNED, onClick = { selectedTab = JobScope.UNOWNED }, label = { Text(stringResource(R.string.ops_unowned)) })
                Spacer(Modifier.weight(1f))
                SecondaryButton(onClick = {
                    scope.launch { store.loadJobs(selectedTab, if (selectedTab == JobScope.SESSION) chosenSessionId else null) }
                }, enabled = !state.rosterLoading && !state.rosterAvailability.isUnavailable, compact = true) { Text(stringResource(R.string.ops_refresh)) }
            }
            OpsErrorBanner(state.rosterError, onDismiss = { store.clearFeedback() })
            if (state.rosterAvailability.isUnavailable) {
                val code = (state.rosterAvailability as? OpsAvailability.Unavailable)?.code ?: "jobs.v1"
                OpsUnavailableCard(stringResource(R.string.ops_background_jobs), code, onRetry = { scope.launch { store.loadJobs(selectedTab, chosenSessionId) } })
            } else if (state.rosterLoading) {
                OpsLoadingRow(stringResource(R.string.ops_loading_jobs))
            } else if (state.jobs.isEmpty()) {
                EmptyState(title = stringResource(R.string.ops_no_jobs_in_this_scope), detail = stringResource(R.string.ops_no_jobs_detail))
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
            title = { Text(stringResource(R.string.ops_stop_this_job_on_the_host)) },
            text = { Text(stringResource(R.string.ops_sends_one_stop_request_job_kill_to_the_host_it_i)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmKill = false
                    scope.launch { store.kill() }
                }) { Text(stringResource(R.string.ops_stop_job), color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmKill = false }) { Text(stringResource(R.string.ops_cancel)) } },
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