package dev.dsh.whale.ui.ops

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.ops.OpsAvailability
import dev.dsh.whale.ops.ScheduleActiveFilter
import dev.dsh.whale.ops.ScheduleOpsStore
import dev.dsh.whale.ops.SchedulePatchInput
import dev.dsh.whale.ops.ScheduleTargetInput
import dev.dsh.whale.ops.ScheduleTask
import dev.dsh.whale.ops.ScheduleTimingInput
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.FilterPill
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.SegmentedTabs
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.theme.WhaleTheme
import java.time.Instant
import java.util.TimeZone
import kotlinx.coroutines.launch

@Composable
fun ScheduleOpsSheet(store: ScheduleOpsStore, initialSessionId: String? = null, onDismiss: () -> Unit) {
    OpsSheetFrame(title = stringResource(R.string.ops_scheduled_tasks), onClose = onDismiss) {
        ScheduleOpsContent(store = store, initialSessionId = initialSessionId)
    }
}

@Composable
fun ScheduleOpsScreen(store: ScheduleOpsStore, onBack: (() -> Unit)? = null, initialSessionId: String? = null) {
    OpsPageFrame(title = stringResource(R.string.ops_scheduled_tasks), onBack = onBack) {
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
                QuietButton(onClick = { showHistory = false; store.clearHistory() }) { Text(stringResource(R.string.ops_schedules)) }
                Text(stringResource(R.string.ops_delivery_history), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            }
            OpsErrorBanner(state.historyNotice, onDismiss = null)
            if (state.history.isEmpty() && !state.historyLoading) {
                EmptyState(title = stringResource(R.string.ops_no_deliveries_yet), detail = state.historyNotice ?: stringResource(R.string.ops_no_deliveries_detail))
            } else {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.history, key = { it.messageId }) { rec ->
                        SectionCard {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(stringResource(R.string.ops_delivered_at, rec.deliveredAt), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(stringResource(R.string.ops_scheduled_to, rec.scheduledAt, rec.targetSessionId), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = colors.textMuted)
                                rec.prompt?.takeIf { it.isNotBlank() }?.let {
                                    Text(it.take(180), style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 4, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                    if (state.historyNextBefore != null) {
                        item(key = "load-earlier") {
                            SecondaryButton(onClick = { scope.launch { store.loadHistory(state.historyTaskId!!, reset = false) } }, enabled = !state.historyLoading, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(if (state.historyLoading) R.string.ops_generic_loading else R.string.ops_load_earlier_deliveries))
                            }
                        }
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SegmentedTabs(
            labels = ScheduleActiveFilter.entries.map { filter ->
                stringResource(when (filter) {
                    ScheduleActiveFilter.ALL -> R.string.ops_filter_all
                    ScheduleActiveFilter.ACTIVE -> R.string.ops_filter_active
                    ScheduleActiveFilter.INACTIVE -> R.string.ops_filter_inactive
                })
            },
            selectedIndex = state.filter.ordinal,
            onSelect = { scope.launch { store.load(ScheduleActiveFilter.entries[it]) } },
        )
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PrimaryButton(onClick = { editingTask = null; showEditor = true }, enabled = !state.availability.isUnavailable, compact = true) {
                ButtonLabel(stringResource(R.string.ops_new), WhaleIcons.Add)
            }
            Spacer(Modifier.weight(1f))
            OpsRefresh(!state.loading && !state.availability.isUnavailable) { scope.launch { store.refresh(silent = false) } }
            OpsMenu { dismiss ->
                WhaleMenuItem(stringResource(R.string.ops_delete_inactive), { dismiss(); confirmDeleteInactive = true },
                    icon = WhaleIcons.Delete, danger = true, enabled = !state.mutationInFlight && !state.availability.isUnavailable)
            }
        }

        OpsErrorBanner(state.errorMessage, onDismiss = { store.clearFeedback() })
        OpsNoticeBanner(state.noticeMessage, onDismiss = { store.clearFeedback() })

        val conflict = state.conflict
        if (conflict != null) {
            SectionCard {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.ops_schedule_changed_on_another_device), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = colors.warning)
                    val latest = conflict.latestTask
                    val conflictMsg = if (latest != null) {
                        stringResource(R.string.ops_conflict_updated, latest.title, latest.updatedAt ?: "—", stringResource(if (conflict.isDelete) R.string.ops_conflict_delete else R.string.ops_conflict_edit))
                    } else {
                        stringResource(R.string.ops_conflict_other_device, conflict.taskId, stringResource(if (conflict.isDelete) R.string.ops_conflict_delete else R.string.ops_conflict_edit))
                    }
                    Text(conflictMsg, style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SecondaryButton(onClick = {
                            scope.launch {
                                store.view(conflict.taskId)
                                store.dismissConflict()
                                store.refresh(silent = true)
                            }
                        }, compact = true) { Text(stringResource(R.string.ops_reload_latest)) }
                        PrimaryButton(onClick = { scope.launch { store.reapplyConflict() } }, enabled = latest != null && !state.mutationInFlight, compact = true) { Text(stringResource(R.string.ops_reapply_mine)) }
                        QuietButton(onClick = { store.dismissConflict() }) { Text(stringResource(R.string.ops_dismiss)) }
                    }
                }
            }
        }

        if (state.availability.isUnavailable) {
            val code = (state.availability as? OpsAvailability.Unavailable)?.code ?: "schedule.v1"
            OpsUnavailableCard(stringResource(R.string.ops_schedules), code, onRetry = { scope.launch { store.load() } })
        } else if (state.loading) {
            OpsLoadingRow(stringResource(R.string.ops_loading_schedules))
        } else if (state.tasks.isEmpty()) {
            EmptyState(title = stringResource(R.string.ops_no_scheduled_tasks), detail = stringResource(R.string.ops_no_scheduled_tasks_detail))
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
                                StatusPill(when { task.isPaused -> stringResource(R.string.ops_paused); task.isActive -> stringResource(R.string.ops_filter_active); else -> operationStatus(task.status) }, if (task.isActive) colors.success else if (task.isPaused) colors.warning else colors.textMuted)
                            }
                            val targetLine = when (task.targetKind) {
                                "session" -> stringResource(R.string.ops_target_session_line, task.targetSessionId ?: "—")
                                "new_once" -> stringResource(R.string.ops_target_new_once_line)
                                "new" -> stringResource(R.string.ops_target_new_line)
                                else -> null
                            }
                            if (targetLine != null || task.updatedAt != null) {
                                Text(listOfNotNull(targetLine, task.updatedAt?.let { stringResource(R.string.ops_updated_at, it) }).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = colors.textFaint, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                QuietButton(onClick = { scope.launch { store.runNow(task) } }, enabled = !state.mutationInFlight) { Text(stringResource(R.string.ops_run)) }
                                if (task.isActive || task.isPaused) {
                                    QuietButton(onClick = { scope.launch { store.setPaused(task.isPaused, task) } }, enabled = !state.mutationInFlight) { Text(stringResource(if (task.isPaused) R.string.ops_resume else R.string.ops_pause)) }
                                }
                                QuietButton(onClick = { editingTask = task; showEditor = true }, enabled = !state.mutationInFlight) { Text(stringResource(R.string.ops_edit)) }
                                OpsMenu { dismiss ->
                                    WhaleMenuItem(stringResource(R.string.ops_history), {
                                        dismiss()
                                        scope.launch { store.loadHistory(task.id, reset = true); showHistory = true }
                                    }, icon = WhaleIcons.Queued)
                                    WhaleMenuItem(stringResource(R.string.ops_delete), { dismiss(); deleteTarget = task },
                                        icon = WhaleIcons.Delete, danger = true, enabled = !state.mutationInFlight)
                                }
                            }
                        }
                    }
                }
                if (state.hasMore) {
                    item(key = "schedule-more") {
                        SecondaryButton(onClick = { scope.launch { store.loadMore() } }, enabled = !state.loadingMore, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(if (state.loadingMore) R.string.ops_generic_loading else R.string.ops_load_more_count, state.tasks.size, state.total))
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
            title = { Text(stringResource(R.string.ops_delete_schedule_q, target.title)) },
            text = { Text(stringResource(R.string.ops_deletes_this_schedule_on_the_host_with_compare_a)) },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch { store.delete(target) }
                }) { Text(stringResource(R.string.ops_delete), color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }

    if (confirmDeleteInactive) {
        AlertDialog(
            onDismissRequest = { confirmDeleteInactive = false },
            title = { Text(stringResource(R.string.ops_delete_all_inactive_schedules)) },
            text = { Text(stringResource(R.string.ops_calls_schedule_deleteinactive_once_on_the_host_t)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDeleteInactive = false
                    scope.launch { store.deleteInactive() }
                }) { Text(stringResource(R.string.ops_delete_inactive), color = colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteInactive = false }) { Text(stringResource(R.string.ops_cancel)) } },
        )
    }
}

@Composable
private fun timingLabel(kind: String) = when (kind) {
    "after" -> stringResource(R.string.ops_after)
    "at" -> stringResource(R.string.ops_once)
    "every" -> stringResource(R.string.ops_interval)
    "daily" -> stringResource(R.string.ops_daily)
    "weekly" -> stringResource(R.string.ops_weekly)
    "cron" -> "Cron"
    else -> "RRULE"
}

@Composable
private fun ScheduleClock(time: String, onSet: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ListRow(stringResource(R.string.ops_at_time), icon = WhaleIcons.Queued, value = time, chevron = true, onClick = { open = true })
    if (open) {
        val minute = runCatching { java.time.LocalTime.parse(time).toSecondOfDay() / 60 }.getOrDefault(540)
        ClockDialog(minute, { open = false }) { onSet(formatMinute(it)); open = false }
    }
}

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
    var choosingSession by remember { mutableStateOf(false) }
    var sessionTitle by remember { mutableStateOf<String?>(null) }
    var targetSessionId by remember { mutableStateOf(existing?.targetSessionId ?: initialSessionId ?: "") }
    var localError by remember { mutableStateOf<String?>(null) }

    if (choosingSession) SessionChoiceSheet({ choosingSession = false }) {
        targetSessionId = it.id
        sessionTitle = it.title
        choosingSession = false
    }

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

    val errSeconds = stringResource(R.string.ops_err_seconds_number)
    val errTitle = stringResource(R.string.ops_err_title_length)
    val errPrompt = stringResource(R.string.ops_err_prompt_blank)
    val errTarget = stringResource(R.string.ops_err_target_session)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (existing == null) R.string.ops_new_schedule else R.string.ops_edit_schedule)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WhaleTextField(value = title, onValueChange = { title = it }, label = { Text(stringResource(R.string.ops_title_1_120)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                WhaleTextField(value = prompt, onValueChange = { prompt = it }, label = { Text(stringResource(R.string.ops_prompt)) }, minLines = 3, modifier = Modifier.fillMaxWidth())

                Text(stringResource(R.string.ops_timing), style = MaterialTheme.typography.labelLarge, color = WhaleTheme.colors.textMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("after", "at", "every", "daily", "weekly", "cron", "rrule").forEach { kind ->
                        FilterPill(selected = timingKind == kind, onClick = { timingKind = kind }, label = { Text(timingLabel(kind)) })
                    }
                }
                when (timingKind) {
                    "after", "every" -> WhaleTextField(
                        value = secondsText, onValueChange = { secondsText = it },
                        label = { Text(stringResource(if (timingKind == "after") R.string.ops_delay_seconds else R.string.ops_interval_seconds)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    "at" -> WhaleTextField(value = atText, onValueChange = { atText = it }, label = { Text(stringResource(R.string.ops_rfc3339_instant_utc)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    "daily" -> {
                        ScheduleClock(timeText) { timeText = it }
                        WhaleTextField(value = zoneText, onValueChange = { zoneText = it }, label = { Text(stringResource(R.string.ops_time_zone_iana)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    "weekly" -> {
                        ScheduleClock(timeText) { timeText = it }
                        WhaleTextField(value = zoneText, onValueChange = { zoneText = it }, label = { Text(stringResource(R.string.ops_time_zone_iana)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.ops_weekdays_1_mon_7_sun), style = MaterialTheme.typography.labelSmall)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (day in 1..7) {
                                FilterPill(selected = day in weekdays, onClick = {
                                    weekdays = if (day in weekdays) weekdays - day else weekdays + day
                                }, label = { Text(java.time.DayOfWeek.of(day).getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())) })
                            }
                        }
                    }
                    "cron" -> {
                        WhaleTextField(value = cronText, onValueChange = { cronText = it }, label = { Text(stringResource(R.string.ops_cron_5_fields)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        WhaleTextField(value = zoneText, onValueChange = { zoneText = it }, label = { Text(stringResource(R.string.ops_time_zone_iana)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    }
                    else -> WhaleTextField(value = rruleText, onValueChange = { rruleText = it }, label = { Text(stringResource(R.string.ops_rrule)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                }

                Text(stringResource(R.string.ops_target), style = MaterialTheme.typography.labelLarge, color = WhaleTheme.colors.textMuted)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf("session" to stringResource(R.string.ops_target_existing_session), "new_once" to stringResource(R.string.ops_target_new_once), "new" to stringResource(R.string.ops_target_new_each_run)).forEach { (k, label) ->
                        FilterPill(selected = targetKind == k, onClick = { targetKind = k }, label = { Text(label) })
                    }
                }
                if (targetKind == "session") {
                    ListRow(sessionTitle ?: targetSessionId.ifBlank { stringResource(R.string.ops_choose_session) },
                        icon = WhaleIcons.Session, chevron = true, onClick = { choosingSession = true })
                }
                localError?.let { Text(it, color = WhaleTheme.colors.danger, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val timing = buildTiming()
                if (timing == null) { localError = errSeconds; return@TextButton }
                val problem = timing.validationMessage()
                if (problem != null) { localError = problem; return@TextButton }
                if (title.trim().isEmpty() || title.length > 120) { localError = errTitle; return@TextButton }
                if (prompt.trim().isEmpty()) { localError = errPrompt; return@TextButton }
                val target = when (targetKind) {
                    "session" -> {
                        if (targetSessionId.isBlank()) { localError = errTarget; return@TextButton }
                        ScheduleTargetInput.Session(targetSessionId.trim())
                    }
                    "new" -> ScheduleTargetInput.NewSession()
                    else -> ScheduleTargetInput.NewOnce()
                }
                localError = null
                onSubmit(title, prompt, timing, target)
            }) { Text(stringResource(R.string.ops_save)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ops_cancel)) } },
    )
}
