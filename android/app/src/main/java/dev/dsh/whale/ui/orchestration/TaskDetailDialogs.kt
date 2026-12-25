@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardAction
import dev.dsh.whale.orchestration.BoardExternalResult
import dev.dsh.whale.orchestration.BoardNewTaskInput
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardScheduleRule
import dev.dsh.whale.orchestration.BoardState
import dev.dsh.whale.orchestration.BoardStore
import dev.dsh.whale.orchestration.BoardTag
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardWriteOutcome
import dev.dsh.whale.ui.components.SectionCard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private fun boardTagWithPrefix(boardStore: BoardStore, name: String): BoardTag {
    val existing = boardStore.snapshot?.tasks
        ?.firstNotNullOfOrNull { task -> task.tags.firstOrNull { it.name == name } }
    return existing ?: BoardTag(name = name)
}

@Composable
internal fun NewTaskSheet(
    boardStore: BoardStore,
    boardState: BoardState,
    parentId: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var title by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var permission by remember { mutableStateOf<String?>(null) }
    var model by remember { mutableStateOf<String?>(null) }
    var effort by remember { mutableStateOf<String?>(null) }
    var workspaceId by remember { mutableStateOf("") }
    var reuseSession by remember { mutableStateOf(false) }
    var teamRun by remember { mutableStateOf(false) }
    var goalRun by remember { mutableStateOf(false) }
    var skipVerification by remember { mutableStateOf(false) }
    var selectedTags by remember { mutableStateOf<Set<String>>(emptySet()) }
    var withSchedule by remember { mutableStateOf(false) }
    val scheduleDraft = remember { ScheduleDraftState(initial = null) }
    var showTargets by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var submitFailureCode by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(boardStore) {
        try {
            boardStore.loadOptions()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Store publishes read failures into boardState.errorMessage.
        }
    }

    val parentTitle = parentId?.let { boardStore.task(it)?.title ?: it }
    val canSubmit = !submitting && !boardState.applying &&
        title.trim().isNotEmpty() && prompt.trim().isNotEmpty()
    val catalogSelectionError = stringResource(R.string.orch_catalog_selection_error)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(if (parentId == null) R.string.orch_new_task else R.string.orch_new_subtask),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            if (parentTitle != null) {
                NoticeCard(stringResource(R.string.orch_lands_under, parentTitle))
            } else {
                Text(
                    text = stringResource(R.string.orch_new_card_backlog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            submitError?.let { message ->
                HostErrorBanner(
                    text = message,
                    hostCode = submitFailureCode,
                    onDismiss = {
                        submitError = null
                        submitFailureCode = null
                    },
                )
            }
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !submitting,
                singleLine = true,
                label = { Text(stringResource(R.string.orch_title)) },
                placeholder = { Text(stringResource(R.string.orch_task_title_hint)) },
            )
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !submitting,
                minLines = 3,
                maxLines = 10,
                label = { Text(stringResource(R.string.orch_prompt)) },
                placeholder = { Text(stringResource(R.string.orch_prompt_hint)) },
            )
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !submitting,
                minLines = 2,
                maxLines = 8,
                label = { Text(stringResource(R.string.orch_description_optional)) },
                placeholder = { Text(stringResource(R.string.orch_description_hint)) },
            )

            SectionCard {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SectionHeaderRow(
                        title = stringResource(R.string.orch_execution_targets_labels),
                        trailing = {
                            TextButton(
                                onClick = { showTargets = !showTargets },
                            ) {
                                Text(stringResource(if (showTargets) R.string.orch_hide else R.string.orch_show))
                            }
                        },
                    )
                    Text(
                        text = stringResource(R.string.orch_unset_targets_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (showTargets) {
                        PermissionSelectField(
                            current = permission,
                            choices = boardState.permissionChoices,
                            sessionDefault = boardState.sessionDefaultPermission,
                            enabled = !submitting,
                            onPick = { permission = it },
                        )
                        ModelSelectField(
                            qualifiedModel = model,
                            catalog = boardState.catalog,
                            modelOptions = boardState.modelOptions,
                            loadingOptions = boardState.loadingOptions,
                            enabled = !submitting,
                            onReloadCatalog = {
                                scope.launch {
                                    try {
                                        boardStore.loadOptions()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        // Surfaced through boardState.errorMessage.
                                    }
                                }
                            },
                            onPick = { option ->
                                model = option?.id
                                effort = null
                            },
                        )
                        EffortSelectField(
                            qualifiedModel = model,
                            currentEffort = effort,
                            boardState = boardState,
                            enabled = !submitting,
                            onPick = { effort = it },
                        )
                        OutlinedTextField(
                            value = workspaceId,
                            onValueChange = { workspaceId = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !submitting,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orch_workspace_id_optional)) },
                        )
                        ExecutionTogglesBlock(
                            reuseSession = reuseSession,
                            teamRun = teamRun,
                            goalRun = goalRun,
                            skipVerification = skipVerification,
                            teamRunAvailable = boardState.teamRunAvailable,
                            goalRunEnabled = boardState.goalRunEnabled,
                            enabled = !submitting,
                            onReuseChange = { reuseSession = it },
                            onTeamRunChange = { teamRun = it },
                            onGoalRunChange = { goalRun = it },
                            onSkipVerificationChange = { skipVerification = it },
                        )
                    }
                    Text(
                        text = stringResource(R.string.orch_labels),
                        style = MaterialTheme.typography.labelLarge,
                    )
                    TagPickerField(
                        candidates = BoardRules.tagCandidates(boardState.snapshot),
                        selectedNames = selectedTags,
                        enabled = !submitting,
                        onChange = { selectedTags = it },
                    )
                }
            }

            SectionCard {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    AppSwitchRow(
                        title = stringResource(R.string.orch_add_schedule_to_card),
                        checked = withSchedule,
                        onCheckedChange = { withSchedule = it },
                        enabled = !submitting,
                    )
                    if (withSchedule) {
                        ScheduleDraftFields(
                            draft = scheduleDraft,
                            hostTimeZone = boardState.scheduler?.timeZone,
                            enabled = !submitting,
                        )
                    }
                }
            }

            Button(
                onClick = {
                    if (!canSubmit) return@Button
                    scope.launch {
                        submitting = true
                        submitError = null
                        submitFailureCode = null
                        try {
                            var scheduleRule: BoardScheduleRule? = null
                            if (withSchedule) {
                                when (val built = scheduleDraft.toResult()) {
                                    is ScheduleDraftResult.Invalid -> {
                                        submitError = built.reason
                                        return@launch
                                    }
                                    is ScheduleDraftResult.Valid -> {
                                        scheduleRule = scheduleRuleFromPatch(built.patch)
                                    }
                                }
                            }
                            val effectiveEffort = effort?.takeIf { !model.isNullOrBlank() }
                            if (!BoardRules.isCatalogSelection(boardState.catalog, model, effectiveEffort)) {
                                submitError = catalogSelectionError
                                return@launch
                            }
                            val tagList = selectedTags
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .distinct()
                                .sorted()
                                .map { name -> boardTagWithPrefix(boardStore, name) }
                                .takeIf { it.isNotEmpty() }
                            val input = BoardNewTaskInput(
                                title = title.trim(),
                                description = description.trim(),
                                prompt = prompt.trim(),
                                parentId = parentId,
                                workspaceId = workspaceId.trim().takeIf { it.isNotEmpty() },
                                permission = permission,
                                model = model,
                                reasoningEffort = effectiveEffort,
                                reuseSession = reuseSession.takeIf { it },
                                teamRun = teamRun.takeIf { it },
                                goalRun = goalRun.takeIf { it },
                                skipVerification = skipVerification.takeIf { it },
                                tags = tagList,
                                schedule = scheduleRule,
                            )
                            when (
                                val outcome = boardStore.applyDetailed(
                                    BoardAction.createTask(input),
                                )
                            ) {
                                is BoardWriteOutcome.Applied -> onDismiss()
                                is BoardWriteOutcome.Refused -> {
                                    submitError = outcome.text
                                    submitFailureCode = outcome.failure.code
                                }
                                is BoardWriteOutcome.Failed -> {
                                    submitError = outcome.text
                                    submitFailureCode = null
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            submitError = error.message ?: error.javaClass.simpleName
                            submitFailureCode = null
                        } finally {
                            submitting = false
                        }
                    }
                },
                enabled = canSubmit,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    when {
                        submitting -> stringResource(R.string.orch_creating)
                        parentId == null -> stringResource(R.string.orch_create_task)
                        else -> stringResource(R.string.orch_create_subtask)
                    },
                )
            }
        }
    }
}

@Composable
internal fun ScheduleEditorSheet(
    task: BoardTask,
    boardStore: BoardStore,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val boardState by boardStore.state.collectAsState()
    val draft = remember(task.id) { ScheduleDraftState(task.schedule) }
    var submitting by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var submitFailureCode by remember { mutableStateOf<String?>(null) }

    val actionLabel = when (draft.kind) {
        ScheduleDraftKind.DAILY -> stringResource(R.string.orch_arm_daily)
        ScheduleDraftKind.WEEKLY -> stringResource(R.string.orch_arm_weekly)
        ScheduleDraftKind.ONCE -> stringResource(R.string.orch_arm_once)
        ScheduleDraftKind.CRON -> stringResource(R.string.orch_save_cron_schedule)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.orch_schedule),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.orch_schedule_editor_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            submitError?.let { message ->
                HostErrorBanner(
                    text = message,
                    hostCode = submitFailureCode,
                    onDismiss = {
                        submitError = null
                        submitFailureCode = null
                    },
                )
            }
            ScheduleDraftFields(
                draft = draft,
                hostTimeZone = boardState.scheduler?.timeZone,
                enabled = !submitting && !boardState.applying,
            )
            Button(
                onClick = {
                    if (submitting || boardState.applying) return@Button
                    scope.launch {
                        submitError = null
                        submitFailureCode = null
                        when (val built = draft.toResult()) {
                            is ScheduleDraftResult.Invalid -> submitError = built.reason
                            is ScheduleDraftResult.Valid -> {
                                submitting = true
                                try {
                                    when (
                                        val outcome = boardStore.applyDetailed(
                                            BoardAction.SetSchedule(task.id, built.patch),
                                        )
                                    ) {
                                        is BoardWriteOutcome.Applied -> onDismiss()
                                        is BoardWriteOutcome.Refused -> {
                                            submitError = outcome.text
                                            submitFailureCode = outcome.failure.code
                                        }
                                        is BoardWriteOutcome.Failed -> {
                                            submitError = outcome.text
                                            submitFailureCode = null
                                        }
                                    }
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (error: Exception) {
                                    submitError = error.message ?: error.javaClass.simpleName
                                    submitFailureCode = null
                                } finally {
                                    submitting = false
                                }
                            }
                        }
                    }
                },
                enabled = !submitting && !boardState.applying,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (submitting) stringResource(R.string.orch_applying) else actionLabel)
            }
        }
    }
}

@Composable
internal fun RecordOutcomeSheet(
    task: BoardTask,
    boardStore: BoardStore,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val boardState by boardStore.state.collectAsState()
    var result by remember { mutableStateOf(BoardExternalResult.SUCCEEDED) }
    var initiatedBy by remember { mutableStateOf("") }
    var summary by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var submitError by remember { mutableStateOf<String?>(null) }
    var submitFailureCode by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .imePadding()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = stringResource(R.string.orch_record_external_outcome),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(R.string.orch_record_outcome_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            submitError?.let { message ->
                HostErrorBanner(
                    text = message,
                    hostCode = submitFailureCode,
                    onDismiss = {
                        submitError = null
                        submitFailureCode = null
                    },
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = result == BoardExternalResult.SUCCEEDED,
                    onClick = { result = BoardExternalResult.SUCCEEDED },
                    enabled = !submitting,
                    label = { Text(stringResource(R.string.orch_succeeded)) },
                )
                FilterChip(
                    selected = result == BoardExternalResult.FAILED,
                    onClick = { result = BoardExternalResult.FAILED },
                    enabled = !submitting,
                    label = { Text(stringResource(R.string.orch_failed)) },
                )
            }
            OutlinedTextField(
                value = initiatedBy,
                onValueChange = { initiatedBy = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !submitting,
                singleLine = true,
                label = { Text(stringResource(R.string.orch_initiated_by_required)) },
                placeholder = { Text(stringResource(R.string.orch_initiated_by_hint)) },
            )
            OutlinedTextField(
                value = summary,
                onValueChange = { summary = it },
                modifier = Modifier.fillMaxWidth(),
                enabled = !submitting,
                minLines = 2,
                maxLines = 6,
                label = { Text(stringResource(R.string.orch_summary_optional)) },
                placeholder = { Text(stringResource(R.string.orch_summary_hint)) },
            )
            Button(
                onClick = {
                    if (submitting || boardState.applying || initiatedBy.trim().isEmpty()) return@Button
                    scope.launch {
                        submitting = true
                        submitError = null
                        submitFailureCode = null
                        try {
                            when (
                                val outcome = boardStore.applyDetailed(
                                    BoardAction.RecordExternalOutcome(
                                        taskId = task.id,
                                        result = result,
                                        initiatedBy = initiatedBy.trim(),
                                        summary = summary.trim().takeIf { it.isNotEmpty() },
                                    ),
                                )
                            ) {
                                is BoardWriteOutcome.Applied -> onDismiss()
                                is BoardWriteOutcome.Refused -> {
                                    submitError = outcome.text
                                    submitFailureCode = outcome.failure.code
                                }
                                is BoardWriteOutcome.Failed -> {
                                    submitError = outcome.text
                                    submitFailureCode = null
                                }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (error: Exception) {
                            submitError = error.message ?: error.javaClass.simpleName
                            submitFailureCode = null
                        } finally {
                            submitting = false
                        }
                    }
                },
                enabled = !submitting && !boardState.applying && initiatedBy.trim().isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (submitting) stringResource(R.string.orch_recording) else stringResource(R.string.orch_record_outcome))
            }
        }
    }
}
