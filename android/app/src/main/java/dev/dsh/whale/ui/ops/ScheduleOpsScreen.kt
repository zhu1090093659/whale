package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.core.array
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.ScheduleActiveFilter
import dev.dsh.whale.ops.ScheduleOpsStore
import dev.dsh.whale.ops.SchedulePatchInput
import dev.dsh.whale.ops.ScheduleTargetInput
import dev.dsh.whale.ops.ScheduleTask
import dev.dsh.whale.ops.ScheduleTimingInput
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.theme.WhaleTheme
import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.launch

@Composable
fun ScheduleOpsSheet(store: ScheduleOpsStore, initialSessionId: String? = null, onDismiss: () -> Unit) {
    OpsSheetFrame(title = "Scheduled tasks", onClose = onDismiss) {
        ScheduleOpsContent(store = store, initialSessionId = initialSessionId)
    }
}

@Composable
fun ScheduleOpsScreen(store: ScheduleOpsStore, onBack: (() -> Unit)? = null, initialSessionId: String? = null) {
    OpsPageFrame(title = "Scheduled tasks", onBack = onBack) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp)) {
            ScheduleOpsContent(store = store, initialSessionId = initialSessionId)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleOpsContent(store: ScheduleOpsStore, initialSessionId: String?) {
    val state by store.state.collectAsState()
    val scope = rememberCoroutineScope()
    val colors = WhaleTheme.colors
    var showEditor by remember { mutableStateOf(false) }
    var editingTask by remember { mutableStateOf<ScheduleTask?>(null) }
    var deleteTarget by remember { mutableStateOf<ScheduleTask?>(null) }
    var confirmDeleteInactive by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { store.load() }
    BackHandler(enabled = showHistory && state.historyTaskId != null) {
        showHistory = false
        store.clearHistory()
    }

    if (showHistory && state.historyTaskId != null) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuietButton(onClick = { showHistory = false; store.clearHistory() }) { Text("‹ Schedules") }
                Text("Delivery history", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            OpsErrorBanner(state.historyNotice, onDismiss = null)
            if (state.history.isEmpty() && !state.historyLoading) {
                EmptyState(title = "No deliveries yet", detail = state.historyNotice ?: "Recorded deliveries for this schedule appear here.")
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.history, key = { it.messageId }) { rec ->
                        SectionCard {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Delivered ${rec.deliveredAt}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text("Scheduled ${rec.scheduledAt} · to ${rec.targetSessionId}", style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = colors.textMuted)
                                rec.prompt?.takeIf { it.isNotBlank() }?.let {
                                    Text(it.take(180), style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (state.historyNextBefore != null) {
                        item(key = "load-earlier") {
                            SecondaryButton(onClick = { scope.launch { store.loadHistory(state.historyTaskId!!, reset = false) } }, enabled = !state.historyLoading, modifier = Modifier.fillMaxWidth()) {
                                Text(if (state.historyLoading) "Loading…" else "Load earlier deliveries")
                            }
                        }
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().horizontalScrollRow(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ScheduleActiveFilter.entries.forEach { filter ->
                FilterPill(selected = state.filter == filter, onClick = { scope.launch { store.load(filter) } }, label = {
                    Text(when (filter) { ScheduleActiveFilter.ALL -> "All"; ScheduleActiveFilter.ACTIVE -> "Active"; ScheduleActiveFilter.INACTIVE -> "Inactive" })
                })
            }
            Spacer(Modifier.weight(1f))
            PrimaryButton(onClick = { editingTask = null; showEditor = true }, enabled = !state.availability.isUnavailable, compact = true) { Text("+ New") }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SecondaryButton(onClick = { scope.launch { store.refresh(silent = false) } }, enabled = !state.loading && !state.availability.isUnavailable, compact = true) { Text("Refresh") }
            SecondaryButton(onClick = { confirmDeleteInactive = true }, enabled = !state.mutationInFlight && !state.availability.isUnavailable, compact = true) { Text("Delete inactive") }
        }

        OpsErrorBanner(state.errorMessage, onDismiss = { store.clearFeedback() })
        OpsNoticeBanner(state.noticeMessage, onDismiss = { store.clearFeedback() })

        val conflict = state.conflict
        if (conflict != null) {
            SectionCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Schedule changed on another device", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = colors.warning)
                    val latest = conflict.latestTask
                    val conflictMsg = if (latest != null) {
                        "Host now has “${latest.title}” updated at ${latest.updatedAt ?: "—"}. Your ${if (conflict.isDelete) "delete" else "edit"} is not applied."
                    } else {
                        "Another device updated task ${conflict.taskId}. Your ${if (conflict.isDelete) "delete" else "edit"} is not applied."
                    }
                    Text(conflictMsg, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SecondaryButton(onClick = {
                            scope.launch {
                                store.view(conflict.taskId)
                                store.dismissConflict()
                                store.refresh(silent = true)
                            }
                        }, compact = true) { Text("Reload latest") }
                        PrimaryButton(onClick = { scope.launch { store.reapplyConflict() } }, enabled = latest != null && !state.mutationInFlight, compact = true) { Text("Reapply mine") }
                        QuietButton(onClick = { store.dismissConflict() }) { Text("Dismiss") }
                    }
                }
            }
        }

        if (state.availability.isUnavailable) {
            val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "schedule.v1"
            OpsUnavailableCard("Schedules", code, onRetry = { scope.launch { store.load() } })
        } else if (state.loading) {
            OpsLoadingRow("Loading schedules…")
        } else if (state.tasks.isEmpty()) {
            EmptyState(title = "No scheduled tasks", detail = "Schedules on this host are listed here. Use “+ New” to create one.")
        } else {
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.tasks, key = { it.id }) { task ->
                    SectionCard {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text(task.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(task.timingSummary, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                                }
                                StatusPill(task.status, if (task.isActive) colors.success else if (task.isPaused) colors.warning else colors.textMuted)
                            }
                            val targetLine = when (task.targetKind) {
                                "session" -> "Target session: ${task.targetSessionId ?: "—"}"
                                "new_once" -> "Target: one new session (reused)"
                                "new" -> "Target: new session per run"
                                else -> null
                            }
                            if (targetLine != null || task.updatedAt != null) {
                                Text(listOfNotNull(targetLine, task.updatedAt?.let { "updated $it" }).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = colors.textFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                QuietButton(onClick = { scope.launch { store.runNow(task) } }, enabled = !state.mutationInFlight) { Text("Run") }
                                if (task.isActive || task.isPaused) {
                                    QuietButton(onClick = { scope.launch { store.setPaused(task.isPaused, task) } }, enabled = !state.mutationInFlight) { Text(if (task.isPaused) "Resume" else "Pause") }
                                }
                                QuietButton(onClick = { editingTask = task; showEditor = true }, enabled = !state.mutationInFlight) { Text("Edit") }
                                QuietButton(onClick = {
                                    scope.launch {
                                        store.loadHistory(task.id, reset = true)
                                        showHistory = true
                                    }
                                }) { Text("History") }
                                QuietButton(onClick = { deleteTarget = task }, enabled = !state.mutationInFlight) { Text("Delete", color = colors.danger) }
                            }
                        }
                    }
                }
                if (state.hasMore) {
                    item(key = "schedule-more") {
                        SecondaryButton(onClick = { scope.launch { store.loadMore() } }, enabled = !state.loadingMore, modifier = Modifier.fillMaxWidth()) {
                            Text(if (state.loadingMore) "Loading…" else "Load more (${state.tasks.size}/${state.total})")
                        }
                    }
                }
            }
        }
    }

    if (showEditor) {
        ScheduleEditorDialog(
            existing = editingTask,
            initialSessionId = initialSessionId,
            onDismiss = { showEditor = false },
            onSubmit = { title, prompt, timing, target ->
                val current = editingTask
                scope.launch {
                    val ok = if (current == null) {
                        store.create(title, prompt, timing, target)
                    } else {
                        store.update(
                            current.id,
                            SchedulePatchInput(title = title, prompt = prompt, timing = timing, target = target),
                            expectedUpdatedAt = current.updatedAt,
                        )
                    }
                    if (ok) showEditor = false
                }
            },
        )
    }

    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete “${target.title}”?") },
            text = { Text("Deletes this schedule on the host with compare-and-swap against its updatedAt timestamp. Past delivery history is unaffected.") },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch { store.delete(target) }
                }) { Text("Delete", color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
        )
    }

    if (confirmDeleteInactive) {
        AlertDialog(
            onDismissRequest = { confirmDeleteInactive = false },
            title = { Text("Delete all inactive schedules?") },
            text = { Text("Calls schedule/deleteInactive once on the host to remove ended schedules.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteInactive = false
                    scope.launch { store.deleteInactive() }
                }) { Text("Delete inactive", color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteInactive = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Modifier.horizontalScrollRow(): Modifier = Modifier.horizontalScroll(rememberScrollState())

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ScheduleEditorDialog(
    existing: ScheduleTask?,
    initialSessionId: String?,
    onDismiss: () -> Unit,
    onSubmit: (String, String, ScheduleTimingInput, ScheduleTargetInput?) -> Unit,
) {
    val defaultZone = TimeZone.getDefault().id ?: "UTC"
    var title by remember { mutableStateOf(existing?.title ?: "") }
    var prompt by remember { mutableStateOf(existing?.prompt ?: "") }
    var timingKind by remember { mutableStateOf(existing?.kind?.takeIf { it in setOf("after", "at", "every", "daily", "weekly", "cron", "rrule") } ?: "every") }
    var secondsText by remember {
        val secs = existing?.everySeconds ?: if (timingKind == "after") 300 else 3600
        mutableStateOf(secs.toString())
    }
    var atText by remember { mutableStateOf(existing?.scheduledAt ?: Instant.now().plusSeconds(3600).toString()) }
    var timeText by remember { mutableStateOf(existing?.time ?: "09:00") }
    var zoneText by remember { mutableStateOf(existing?.timeZone ?: defaultZone) }
    var weekdays by remember { mutableStateOf(existing?.weekdays?.toSet()?.takeIf { it.isNotEmpty() } ?: setOf(1, 2, 3, 4, 5)) }
    var cronText by remember { mutableStateOf(existing?.expression ?: "0 9 * * 1-5") }
    var rruleText by remember { mutableStateOf(existing?.recordJson?.let { it["rrule"]?.toString()?.trim('"') } ?: "FREQ=DAILY") }
    var targetKind by remember {
        mutableStateOf(
            when (existing?.targetKind) {
                "session" -> "session"
                "new" -> "new"
                else -> if (initialSessionId != null) "session" else "new_once"
            }
        )
    }
    var targetSessionId by remember { mutableStateOf(existing?.targetSessionId ?: initialSessionId ?: "") }
    var localError by remember { mutableStateOf<String?>(null) }

    fun buildTiming(): ScheduleTimingInput? {
        val secs = secondsText.trim().toIntOrNull()
        return when (timingKind) {
            "after" -> secs?.let { ScheduleTimingInput.After(it) }
            "at" -> ScheduleTimingInput.AtRfc3339(atText.trim())
            "every" -> secs?.let { ScheduleTimingInput.Every(it) }
            "daily" -> ScheduleTimingInput.Daily(timeText.trim(), zoneText.trim())
            "weekly" -> ScheduleTimingInput.Weekly(timeText.trim(), zoneText.trim(), weekdays.sorted())
            "cron" -> ScheduleTimingInput.Cron(cronText.trim(), zoneText.trim())
            else -> ScheduleTimingInput.Rrule(rruleText.trim())
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "New schedule" else "Edit schedule") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title (1–120)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = prompt, onValueChange = { prompt = it }, label = { Text("Prompt") }, minLines = 3, modifier = Modifier.fillMaxWidth())

                Text("Timing", style = MaterialTheme.typography.labelLarge, color = WhaleTheme.colors.textMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("after", "at", "every", "daily", "weekly", "cron", "rrule").forEach { kind ->
                        FilterPill(selected = timingKind == kind, onClick = { timingKind = kind }, label = { Text(kind) })
                    }
                }
                when (timingKind) {
                    "after", "every" -> OutlinedTextField(
                        value = secondsText, onValueChange = { secondsText = it },
                        label = { Text(if (timingKind == "after") "Delay seconds (>0)" else "Interval seconds (>=60)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    "at" -> OutlinedTextField(value = atText, onValueChange = { atText = it }, label = { Text("RFC3339 instant (UTC)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    "daily" -> {
                        OutlinedTextField(value = timeText, onValueChange = { timeText = it }, label = { Text("Time HH:mm") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = zoneText, onValueChange = { zoneText = it }, label = { Text("Time zone (IANA)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    "weekly" -> {
                        OutlinedTextField(value = timeText, onValueChange = { timeText = it }, label = { Text("Time HH:mm") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = zoneText, onValueChange = { zoneText = it }, label = { Text("Time zone (IANA)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Text("Weekdays (1=Mon … 7=Sun)", style = MaterialTheme.typography.labelSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (day in 1..7) {
                                FilterPill(selected = day in weekdays, onClick = {
                                    weekdays = if (day in weekdays) weekdays - day else weekdays + day
                                }, label = { Text(day.toString()) })
                            }
                        }
                    }
                    "cron" -> {
                        OutlinedTextField(value = cronText, onValueChange = { cronText = it }, label = { Text("Cron (5 fields)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = zoneText, onValueChange = { zoneText = it }, label = { Text("Time zone (IANA)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    else -> OutlinedTextField(value = rruleText, onValueChange = { rruleText = it }, label = { Text("RRULE") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                Text("Target", style = MaterialTheme.typography.labelLarge, color = WhaleTheme.colors.textMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("session" to "Existing session", "new_once" to "New once (reused)", "new" to "New each run").forEach { (k, label) ->
                        FilterPill(selected = targetKind == k, onClick = { targetKind = k }, label = { Text(label) })
                    }
                }
                if (targetKind == "session") {
                    OutlinedTextField(value = targetSessionId, onValueChange = { targetSessionId = it }, label = { Text("Target sessionId") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }
                localError?.let { Text(it, color = WhaleTheme.colors.danger, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val timing = buildTiming()
                if (timing == null) { localError = "Seconds must be a number."; return@TextButton }
                val problem = timing.validationMessage()
                if (problem != null) { localError = problem; return@TextButton }
                if (title.trim().isEmpty() || title.length > 120) { localError = "Title must be 1–120 characters."; return@TextButton }
                if (prompt.trim().isEmpty()) { localError = "Prompt cannot be blank."; return@TextButton }
                val target = when (targetKind) {
                    "session" -> {
                        if (targetSessionId.isBlank()) { localError = "Enter a target sessionId."; return@TextButton }
                        ScheduleTargetInput.Session(targetSessionId.trim())
                    }
                    "new" -> ScheduleTargetInput.NewSession()
                    else -> ScheduleTargetInput.NewOnce()
                }
                localError = null
                onSubmit(title, prompt, timing, target)
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}