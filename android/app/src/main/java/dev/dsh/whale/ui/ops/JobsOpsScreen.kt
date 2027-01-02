package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.R
import dev.dsh.whale.ops.JobOpsStore
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.SessionScopeOption
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.CodeSection
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SegmentedTabs
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.session.FoldChevron
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.launch

internal fun jobSummary(title: String): String {
    val compact = title.replace(Regex("""\s+"""), " ")
    return if (compact.length <= 160) compact else compact.take(160).trimEnd { it.isHighSurrogate() } + "…"
}

@Composable
internal fun JobLabelDetail(job: JobView) {
    CodeSection(code = job.label.ifBlank { job.title }, wrap = true, maxHeight = 112.dp,
        title = stringResource(if (job.kind == "command") R.string.ops_command else R.string.session_background_job_label))
}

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
    var chosenOption by remember { mutableStateOf<SessionScopeOption?>(null) }
    val chosenSessionId = fixedSessionId ?: chosenOption?.id
    var selectedTab by remember { mutableStateOf(JobScope.SESSION) }
    val sessionId = chosenSessionId.takeIf { selectedTab == JobScope.SESSION }
    val picking = selectedTab == JobScope.SESSION && sessionId == null
    val list = remember(selectedTab, sessionId) { LazyListState() }
    var confirmKill by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { store.preflight(); store.startObserving() }
    LaunchedEffect(selectedTab, sessionId) {
        if (!picking) {
            store.loadJobs(selectedTab, sessionId)
        }
    }

    val selected = state.selectedJob
    BackHandler(enabled = fixedSessionId == null && !picking) {
        if (selectedTab == JobScope.UNOWNED) selectedTab = JobScope.SESSION else chosenOption = null
    }
    BackHandler(enabled = selected != null) { store.closeOutput() }

    if (selected != null) {
        var expanded by remember(selected.id) { mutableStateOf(true) }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { store.closeOutput() }) { Text(stringResource(R.string.ops_jobs)) }
                Row(Modifier.weight(1f).clickable { expanded = !expanded }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(remember(selected.title) { jobSummary(selected.title) }, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    FoldChevron(expanded, stringResource(if (expanded) R.string.session_code_show_less else R.string.ops_tap_to_expand))
                }
                StatusPill(operationStatus(selected.status.word), statusHue(selected.status.word), live = selected.isActive)
            }
            if (expanded) JobLabelDetail(selected)
            val canStop = selected.isActive && !state.outputSessionId.isNullOrBlank() && !state.killAvailability.isUnavailable
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (!state.outputEof && !state.outputAvailability.isUnavailable) {
                    FilterPill(selected = state.following, onClick = { store.setFollowing(!state.following) },
                        label = { Text(stringResource(if (state.following) R.string.ops_following else R.string.ops_follow)) })
                }
                Spacer(Modifier.weight(1f))
                OpsRefresh(!state.outputLoading && !state.outputAvailability.isUnavailable) { scope.launch { store.reloadOutput() } }
                if (canStop) SecondaryButton(onClick = { confirmKill = true }, enabled = !state.killInFlight,
                    tone = ButtonTone.Danger, compact = true,
                ) { Text(stringResource(if (state.killInFlight) R.string.ops_stopping else R.string.ops_stop_job)) }
            }
            if (selected.isActive && !canStop) {
                Text(stringResource(R.string.ops_stop_unsupported), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
            }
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
                LaunchedEffect(vertical.maxValue, state.following) {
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
                if (!state.outputEof && !state.following) {
                    SecondaryButton(onClick = { scope.launch { store.loadMoreOutput() } },
                        modifier = Modifier.fillMaxWidth(), enabled = !state.outputLoadingMore && !state.outputLoading,
                    ) { Text(stringResource(if (state.outputLoadingMore) R.string.ops_reading else R.string.ops_load_more)) }
                }
            }
        }
    } else {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SegmentedTabs(
                    listOf(stringResource(R.string.ops_this_session), stringResource(R.string.ops_unowned)),
                    selectedIndex = if (selectedTab == JobScope.SESSION) 0 else 1,
                    onSelect = { selectedTab = if (it == 0) JobScope.SESSION else JobScope.UNOWNED },
                    modifier = Modifier.weight(1f),
                )
                if (!picking) OpsRefresh(!state.rosterLoading && !state.rosterAvailability.isUnavailable) {
                    scope.launch { store.loadJobs(selectedTab, sessionId) }
                }
            }
            if (picking) {
                WorkspaceScopePicker(store.transport, { chosenOption = it })
                return@Column
            }
            if (selectedTab == JobScope.SESSION) chosenOption?.let { opt ->
                ScopeHeader(opt.displayTitle(), opt.cwd, { chosenOption = null })
            }
            OpsErrorBanner(state.rosterError, onDismiss = store::clearFeedback)
            if (state.rosterAvailability.isUnavailable) {
                val code = (state.rosterAvailability as? OpsAvailability.Unavailable)?.code ?: "jobs.v1"
                OpsUnavailableCard(stringResource(R.string.ops_background_jobs), code, onRetry = { scope.launch { store.loadJobs(selectedTab, sessionId) } })
            } else if (state.rosterLoading || state.scope != selectedTab || state.scopeSessionId != sessionId) {
                OpsLoadingRow(stringResource(R.string.ops_loading_jobs))
            } else if (state.jobs.isEmpty()) {
                if (state.rosterError == null) EmptyState(stringResource(R.string.ops_no_jobs_in_this_scope),
                    stringResource(if (selectedTab == JobScope.SESSION) R.string.ops_no_jobs_detail else R.string.ops_unowned_empty), icon = WhaleIcons.Jobs)
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.jobs, key = { it.id }) { job ->
                        SectionCard(onClick = { scope.launch { store.openJob(job, sessionId) } }) {
                            ListRow(
                                title = remember(job.title) { jobSummary(job.title) }, titleMaxLines = 2,
                                subtitle = when (job.kind) {
                                    "command" -> stringResource(R.string.ops_command)
                                    else -> job.kind.takeIf { it != job.title }
                                },
                                icon = WhaleIcons.Jobs,
                                chevron = true,
                                trailing = { StatusPill(operationStatus(job.status.word), statusHue(job.status.word), live = job.isActive) },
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
