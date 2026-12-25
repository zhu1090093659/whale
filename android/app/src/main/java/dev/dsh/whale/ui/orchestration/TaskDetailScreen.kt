@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardAction
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardCommand
import dev.dsh.whale.orchestration.BoardExecution
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardSchedulePatch
import dev.dsh.whale.orchestration.BoardStore
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.BoardTaskPatch
import dev.dsh.whale.orchestration.BoardWriteOutcome
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.StatusPill
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class DetailConfirm {
    SETTLE,
    ARCHIVE_OR_RESTORE,
    DELETE,
    RESET_VERIFICATION,
}

private fun parentChain(tasks: List<BoardTask>, task: BoardTask): List<BoardTask> {
    val byId = tasks.associateBy { it.id }
    val visited = HashSet<String>()
    val chain = ArrayList<BoardTask>()
    var cursor = task.parentId?.let { byId[it] }
    while (cursor != null && visited.add(cursor.id)) {
        chain.add(cursor)
        cursor = cursor.parentId?.let { byId[it] }
    }
    return chain.asReversed()
}

@Composable
internal fun TaskDetailContent(
    taskId: String,
    boardStore: BoardStore,
    onOpenSession: (String) -> Unit,
    onOpenTask: (String) -> Unit,
    onCreateSubtask: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    closeShowsBackArrow: Boolean = false,
) {
    val boardState by boardStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    val task = boardState.task(taskId)

    LaunchedEffect(boardStore, taskId) {
        try {
            boardStore.loadOptions()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Store records read failure in boardState.errorMessage.
        }
    }

    if (task == null) {
        Surface(
            modifier = modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(Modifier.fillMaxSize()) {
                DetailTopBar(
                    title = stringResource(R.string.orch_task_title),
                    onClose = onClose,
                    closeShowsBackArrow = closeShowsBackArrow,
                )
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    boardState.errorMessage?.let { error ->
                        HostErrorBanner(
                            text = error,
                            hostCode = boardState.lastHostFailure?.code,
                            onDismiss = { boardStore.clearError() },
                        )
                    }
                    EmptyStateWithAction(
                        title = stringResource(if (boardState.isLoaded) R.string.orch_card_gone else R.string.orch_reading_card),
                        detail = if (boardState.isLoaded) {
                            stringResource(R.string.orch_card_gone_detail)
                        } else {
                            stringResource(R.string.orch_waiting_board_snapshot)
                        },
                        actionLabel = stringResource(R.string.orch_reload_board),
                        onAction = {
                            scope.launch {
                                try {
                                    boardStore.load()
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    // Store publishes errorMessage.
                                }
                            }
                        },
                    )
                }
            }
        }
        return
    }

    var titleDraft by remember(task.id) { mutableStateOf(task.title) }
    var promptDraft by remember(task.id) { mutableStateOf(task.prompt) }
    var descriptionDraft by remember(task.id) { mutableStateOf(task.description) }
    var workspaceDraft by remember(task.id) { mutableStateOf(task.workspaceId.orEmpty()) }
    var seededTitle by remember(task.id) { mutableStateOf(task.title) }
    var seededPrompt by remember(task.id) { mutableStateOf(task.prompt) }
    var seededDesc by remember(task.id) { mutableStateOf(task.description) }
    var seededWorkspace by remember(task.id) { mutableStateOf(task.workspaceId.orEmpty()) }
    var labelSelection by remember(task.id) { mutableStateOf(task.tags.map { it.name }.toSet()) }
    var seededLabels by remember(task.id) { mutableStateOf(task.tags.map { it.name }.toSet()) }
    var seededCardId by remember(task.id) { mutableStateOf(task.id) }
    var previewText by remember(task.id) { mutableStateOf(false) }
    var moveMenuOpen by remember { mutableStateOf(false) }
    var showScheduleSheet by remember { mutableStateOf(false) }
    var showRecordOutcome by remember { mutableStateOf(false) }
    var pendingConfirm by remember { mutableStateOf<DetailConfirm?>(null) }
    var localWriting by remember { mutableStateOf(false) }
    var localWriteError by remember { mutableStateOf<String?>(null) }
    var localWriteCode by remember { mutableStateOf<String?>(null) }
    var failedCommand by remember { mutableStateOf<BoardCommand?>(null) }

    LaunchedEffect(task.id, task.title, task.prompt, task.description, task.workspaceId, task.tags) {
        // Keep untouched fields in sync with host updates without clobbering in-progress edits.
        val currentSeededId = seededCardId
        if (currentSeededId != task.id ||
            (titleDraft == seededTitle && promptDraft == seededPrompt && descriptionDraft == seededDesc && workspaceDraft == seededWorkspace)
        ) {
            titleDraft = task.title
            promptDraft = task.prompt
            descriptionDraft = task.description
            workspaceDraft = task.workspaceId.orEmpty()
            seededTitle = task.title
            seededPrompt = task.prompt
            seededDesc = task.description
            seededWorkspace = task.workspaceId.orEmpty()
        }
        if (currentSeededId != task.id || labelSelection == seededLabels) {
            val names = task.tags.map { it.name }.toSet()
            labelSelection = names
            seededLabels = names
        }
        seededCardId = task.id
    }

    fun reseedFromStore() {
        boardStore.task(taskId)?.let { fresh ->
            titleDraft = fresh.title
            promptDraft = fresh.prompt
            descriptionDraft = fresh.description
            workspaceDraft = fresh.workspaceId.orEmpty()
            seededTitle = fresh.title
            seededPrompt = fresh.prompt
            seededDesc = fresh.description
            seededWorkspace = fresh.workspaceId.orEmpty()
            val names = fresh.tags.map { it.name }.toSet()
            labelSelection = names
            seededLabels = names
        }
    }

    fun applyOutcome(outcome: BoardWriteOutcome, dismissOnSuccess: Boolean) {
        when (outcome) {
            is BoardWriteOutcome.Applied -> {
                failedCommand = null
                reseedFromStore()
                if (dismissOnSuccess) onClose()
            }
            is BoardWriteOutcome.Refused -> {
                localWriteError = outcome.text
                localWriteCode = outcome.failure.code
            }
            is BoardWriteOutcome.Failed -> {
                localWriteError = outcome.text
                localWriteCode = null
            }
        }
    }

    fun perform(action: BoardAction, dismissOnSuccess: Boolean = false) {
        if (localWriting || boardState.applying) return
        val command = BoardCommand(action = action)
        scope.launch {
            localWriting = true
            localWriteError = null
            localWriteCode = null
            failedCommand = null
            try {
                val outcome = boardStore.applyCommand(command)
                if (outcome is BoardWriteOutcome.Failed) failedCommand = command
                applyOutcome(outcome, dismissOnSuccess)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                localWriteError = error.message ?: error.javaClass.simpleName
                localWriteCode = null
            } finally {
                localWriting = false
            }
        }
    }

    fun retryFailed() {
        val command = failedCommand ?: return
        if (localWriting || boardState.applying) return
        scope.launch {
            localWriting = true
            localWriteError = null
            try {
                val outcome = boardStore.applyCommand(command)
                applyOutcome(outcome, dismissOnSuccess = false)
                if (outcome !is BoardWriteOutcome.Failed) failedCommand = null
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                localWriteError = error.message ?: error.javaClass.simpleName
            } finally {
                localWriting = false
            }
        }
    }

    val busy = localWriting || boardState.applying
    val baseTextPatch = buildTextUpdatePatch(task, titleDraft, promptDraft, descriptionDraft)
    val textPatch = baseTextPatch.copy(
        workspaceId = workspaceDraft.trim().takeIf { it != task.workspaceId.orEmpty() },
    )
    val labelsDirty = labelSelection != task.tags.map { it.name }.toSet()
    val allTasks = boardState.snapshot?.tasks.orEmpty()
    val ancestors = parentChain(allTasks, task)
    val children = allTasks.filter { it.parentId == task.id && !it.hidden }
    val childCounts = BoardRules.childCounts(boardState.snapshot)

    Surface(
        modifier = modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(Modifier.fillMaxSize()) {
            DetailTopBar(
                title = stringResource(R.string.orch_task_title),
                onClose = onClose,
                closeShowsBackArrow = closeShowsBackArrow,
                actions = {
                    val launch = BoardRules.launch(task)
                    if (launch != null) {
                        TextButton(
                            onClick = { perform(launch) },
                            enabled = !busy,
                        ) {
                            Text(BoardRules.launchTitle(task))
                        }
                    }
                },
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val storeError = boardState.errorMessage
                if (localWriteError != null) {
                    HostErrorBanner(
                        text = localWriteError!!,
                        hostCode = localWriteCode,
                        onDismiss = {
                            localWriteError = null
                            localWriteCode = null
                            failedCommand = null
                            boardStore.clearError()
                        },
                        onRetry = if (failedCommand != null && !busy) {
                            { retryFailed() }
                        } else {
                            null
                        },
                    )
                    if (storeError != null && storeError != localWriteError) {
                        Spacer(Modifier.height(8.dp))
                        HostErrorBanner(
                            text = storeError,
                            hostCode = boardState.lastHostFailure?.code,
                            onDismiss = { boardStore.clearError() },
                        )
                    }
                } else if (storeError != null) {
                    HostErrorBanner(
                        text = storeError,
                        hostCode = boardState.lastHostFailure?.code,
                        onDismiss = { boardStore.clearError() },
                    )
                }
                if (busy) {
                    BusyLabel(stringResource(R.string.orch_applying_board_change))
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            StatusPill(
                                label = task.column?.title ?: task.status,
                                color = columnAccentColor(task.column),
                            )
                            Spacer(Modifier.weight(1f))
                            Box {
                                TextButton(
                                    onClick = { moveMenuOpen = true },
                                    enabled = !busy,
                                ) { Text(stringResource(R.string.orch_move_to_ellipsis)) }
                                DropdownMenu(
                                    expanded = moveMenuOpen,
                                    onDismissRequest = { moveMenuOpen = false },
                                ) {
                                    BoardColumn.displayOrder.forEach { column ->
                                        DropdownMenuItem(
                                            text = { Text(column.title) },
                                            enabled = task.column != column && !busy,
                                            onClick = {
                                                moveMenuOpen = false
                                                perform(BoardAction.Move(task.id, column))
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        OutlinedTextField(
                            value = titleDraft,
                            onValueChange = { titleDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            isError = titleDraft.trim().isEmpty(),
                            label = { Text(stringResource(R.string.orch_title)) },
                        )
                        OutlinedTextField(
                            value = promptDraft,
                            onValueChange = { promptDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            minLines = 4,
                            maxLines = 12,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                            label = { Text(stringResource(R.string.orch_prompt)) },
                        )
                        OutlinedTextField(
                            value = descriptionDraft,
                            onValueChange = { descriptionDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            minLines = 2,
                            maxLines = 8,
                            label = { Text(stringResource(R.string.orch_description_optional)) },
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = {
                                    if (!textPatch.isEmpty && titleDraft.trim().isNotEmpty()) {
                                        perform(BoardAction.Update(task.id, textPatch))
                                    }
                                },
                                enabled = !busy && !textPatch.isEmpty && titleDraft.trim().isNotEmpty(),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(if (localWriting) stringResource(R.string.orch_saving) else stringResource(R.string.orch_save_changes))
                            }
                            OutlinedButton(
                                onClick = { previewText = !previewText },
                            ) {
                                Text(stringResource(if (previewText) R.string.orch_edit else R.string.orch_preview))
                            }
                        }
                        if (previewText) {
                            Surface(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    MarkdownText(
                                        markdown = listOf(descriptionDraft, promptDraft).filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { stringResource(R.string.orch_nothing_to_preview) },
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                        HorizontalThinRule()
                        KeyValueRow(stringResource(R.string.orch_created), formatBoardStamp(task.createdAt) ?: stringResource(R.string.orch_unknown))
                        KeyValueRow(stringResource(R.string.orch_updated), formatBoardStamp(task.updatedAt ?: task.createdAt) ?: stringResource(R.string.orch_unknown))
                        if (task.isArchived) {
                            KeyValueRow(stringResource(R.string.orch_archived), formatBoardStamp(task.archivedAt) ?: stringResource(R.string.orch_yes))
                        }
                        KeyValueRow(stringResource(R.string.orch_card_id), task.id, monospaceValue = true)
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_run))
                        val launch = BoardRules.launch(task)
                        if (launch != null) {
                            Button(
                                onClick = { perform(launch) },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Text(
                                    text = BoardRules.launchTitle(task),
                                    modifier = Modifier.padding(start = 8.dp),
                                )
                            }
                        }
                        BoardRules.launchRefusal(task)?.let { refusal ->
                            Text(
                                text = refusal,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (task.hasOpenExecution) {
                            OutlinedButton(
                                onClick = { pendingConfirm = DetailConfirm.SETTLE },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.orch_force_settle))
                            }
                            Text(
                                text = stringResource(R.string.orch_force_settle_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = { showRecordOutcome = true },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.orch_record_external_outcome))
                        }
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SectionHeaderRow(
                            title = stringResource(R.string.orch_execution_targets),
                            trailing = {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            try {
                                                boardStore.loadOptions()
                                            } catch (cancel: CancellationException) {
                                                throw cancel
                                            } catch (_: Exception) {
                                                // Store publishes errorMessage.
                                            }
                                        }
                                    },
                                    enabled = !boardState.loadingOptions,
                                ) {
                                    Text(stringResource(if (boardState.loadingOptions) R.string.orch_loading else R.string.orch_reload_catalog))
                                }
                            },
                        )
                        PermissionSelectField(
                            current = task.permission,
                            choices = boardState.permissionChoices,
                            sessionDefault = boardState.sessionDefaultPermission,
                            enabled = !busy,
                            onPick = { picked ->
                                perform(BoardAction.Update(task.id, BoardTaskPatch(permission = picked.orEmpty())))
                            },
                        )
                        ModelSelectField(
                            qualifiedModel = task.model,
                            catalog = boardState.catalog,
                            modelOptions = boardState.modelOptions,
                            loadingOptions = boardState.loadingOptions,
                            enabled = !busy,
                            onReloadCatalog = {
                                scope.launch {
                                    try {
                                        boardStore.loadOptions()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        // Store publishes errorMessage.
                                    }
                                }
                            },
                            onPick = { option ->
                                val patch = if (option == null) {
                                    BoardTaskPatch(model = "", reasoningEffort = "")
                                } else {
                                    BoardTaskPatch(model = option.id, reasoningEffort = "")
                                }
                                perform(BoardAction.Update(task.id, patch))
                            },
                        )
                        EffortSelectField(
                            qualifiedModel = task.model,
                            currentEffort = task.reasoningEffort,
                            boardState = boardState,
                            enabled = !busy,
                            onPick = { effort ->
                                perform(BoardAction.Update(task.id, BoardTaskPatch(reasoningEffort = effort.orEmpty())))
                            },
                        )
                        ExecutionTogglesBlock(
                            reuseSession = task.reuseSession,
                            teamRun = task.teamRun,
                            goalRun = task.goalRun,
                            skipVerification = task.skipVerification,
                            teamRunAvailable = boardState.teamRunAvailable,
                            goalRunEnabled = boardState.goalRunEnabled,
                            enabled = !busy,
                            onReuseChange = {
                                perform(BoardAction.Update(task.id, BoardTaskPatch(reuseSession = it)))
                            },
                            onTeamRunChange = {
                                perform(BoardAction.Update(task.id, BoardTaskPatch(teamRun = it)))
                            },
                            onGoalRunChange = {
                                perform(BoardAction.Update(task.id, BoardTaskPatch(goalRun = it)))
                            },
                            onSkipVerificationChange = { on ->
                                perform(BoardAction.Update(task.id, BoardTaskPatch(skipVerification = on)))
                            },
                        )
                        OutlinedTextField(
                            value = workspaceDraft,
                            onValueChange = { workspaceDraft = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !busy,
                            singleLine = true,
                            label = { Text(stringResource(R.string.orch_workspace_override_optional)) },
                            supportingText = { Text(stringResource(R.string.orch_workspace_override_support)) },
                        )
                        Text(
                            text = stringResource(R.string.orch_targets_catalog_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_schedule))
                        val schedule = task.schedule
                        if (schedule != null) {
                            ScheduleSummaryBlock(
                                schedule = schedule,
                                hostTimeZone = boardState.scheduler?.timeZone,
                            )
                            AppSwitchRow(
                                title = stringResource(R.string.orch_scheduled_runs),
                                checked = schedule.enabled,
                                onCheckedChange = { on ->
                                    perform(BoardAction.SetSchedule(task.id, BoardSchedulePatch.enabled(on)))
                                },
                                enabled = !busy,
                            )
                        } else {
                            Text(
                                text = stringResource(R.string.orch_no_schedule),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        OutlinedButton(
                            onClick = { showScheduleSheet = true },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(if (schedule == null) R.string.orch_set_schedule else R.string.orch_change_schedule))
                        }
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_labels))
                        TagPickerField(
                            candidates = BoardRules.tagCandidates(boardState.snapshot),
                            selectedNames = labelSelection,
                            enabled = !busy,
                            onChange = { labelSelection = it },
                        )
                        Button(
                            onClick = {
                                val update = buildTagUpdate(task.tags, labelSelection)
                                perform(BoardAction.Update(task.id, BoardTaskPatch(tags = update)))
                            },
                            enabled = !busy && labelsDirty,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.orch_save_labels))
                        }
                        Text(
                            text = stringResource(R.string.orch_labels_candidates_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_subtasks))
                        if (ancestors.isNotEmpty()) {
                            Row(
                                modifier = Modifier.horizontalScroll(rememberScrollState()),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                ancestors.forEach { ancestor ->
                                    TextButton(onClick = { onOpenTask(ancestor.id) }) {
                                        Text(
                                            text = ancestor.title.ifBlank { stringResource(R.string.orch_untitled) },
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                                Text(
                                    text = stringResource(R.string.orch_this_card),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                        if (children.isEmpty()) {
                            Text(
                                text = stringResource(R.string.orch_no_subtasks),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            children.forEach { child ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = true, onClick = { onOpenTask(child.id) })
                                        .background(
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                                            RoundedCornerShape(10.dp),
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    StatusDot(columnAccentColor(child.column))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = child.title.ifBlank { stringResource(R.string.orch_untitled_subtask) },
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (child.isArchived) {
                                            Text(
                                                text = stringResource(R.string.orch_archived),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    val count = childCounts[child.id] ?: 0
                                    if (count > 0) MetaBadge(count.toString())
                                    Icon(
                                        imageVector = Icons.Default.KeyboardArrowRight,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        val subtaskRefusal = BoardRules.subtaskRefusal(
                            task,
                            boardState.maxSubtaskDepth,
                            boardState.snapshot?.tasks,
                        )
                        if (subtaskRefusal != null) {
                            Text(
                                text = subtaskRefusal,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            OutlinedButton(
                                onClick = { onCreateSubtask(task.id) },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(stringResource(R.string.orch_new_subtask))
                            }
                        }
                    }
                }

                ReviewSectionCard(
                    task = task,
                    busy = busy,
                    onResetVerification = { pendingConfirm = DetailConfirm.RESET_VERIFICATION },
                )

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_execution_history))
                        if (task.executions.isEmpty()) {
                            Text(
                                text = stringResource(R.string.orch_no_executions),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            task.executions.asReversed().forEach { execution ->
                                ExecutionHistoryRow(
                                    execution = execution,
                                    onOpenSession = onOpenSession,
                                )
                                HorizontalThinRule()
                            }
                        }
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_remove_section))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = { pendingConfirm = DetailConfirm.ARCHIVE_OR_RESTORE },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(if (task.isArchived) R.string.orch_restore else R.string.orch_archive))
                            }
                            Button(
                                onClick = { pendingConfirm = DetailConfirm.DELETE },
                                enabled = !busy,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                ),
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(R.string.orch_delete))
                            }
                        }
                        Text(
                            text = stringResource(R.string.orch_archive_delete_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (showScheduleSheet) {
        ScheduleEditorSheet(
            task = task,
            boardStore = boardStore,
            onDismiss = { showScheduleSheet = false },
        )
    }
    if (showRecordOutcome) {
        RecordOutcomeSheet(
            task = task,
            boardStore = boardStore,
            onDismiss = { showRecordOutcome = false },
        )
    }

    val confirm = pendingConfirm
    if (confirm != null) {
        val title: String
        val message: String
        val confirmLabel: String
        when (confirm) {
            DetailConfirm.DELETE -> {
                title = stringResource(R.string.orch_confirm_delete_title)
                message = stringResource(R.string.orch_confirm_delete_message)
                confirmLabel = stringResource(R.string.orch_delete)
            }
            DetailConfirm.ARCHIVE_OR_RESTORE -> {
                title = stringResource(if (task.isArchived) R.string.orch_confirm_restore_title else R.string.orch_confirm_archive_title)
                message = stringResource(if (task.isArchived) R.string.orch_confirm_restore_message else R.string.orch_confirm_archive_message)
                confirmLabel = stringResource(if (task.isArchived) R.string.orch_restore else R.string.orch_archive)
            }
            DetailConfirm.SETTLE -> {
                title = stringResource(R.string.orch_confirm_settle_title)
                message = stringResource(R.string.orch_confirm_settle_message)
                confirmLabel = stringResource(R.string.orch_force_settle)
            }
            DetailConfirm.RESET_VERIFICATION -> {
                title = stringResource(R.string.orch_confirm_reset_verification_title)
                message = stringResource(R.string.orch_confirm_reset_verification_message)
                confirmLabel = stringResource(R.string.orch_reset_verification)
            }
        }
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirm = null
                        val action = when (confirm) {
                            DetailConfirm.DELETE -> BoardAction.Delete(task.id)
                            DetailConfirm.ARCHIVE_OR_RESTORE ->
                                if (task.isArchived) BoardAction.Restore(task.id) else BoardAction.Archive(task.id)
                            DetailConfirm.SETTLE -> BoardAction.Settle(task.id)
                            DetailConfirm.RESET_VERIFICATION -> BoardAction.ResetVerification(task.id)
                        }
                        perform(action, dismissOnSuccess = confirm == DetailConfirm.DELETE)
                    },
                ) {
                    Text(
                        text = confirmLabel,
                        color = if (confirm == DetailConfirm.DELETE || confirm == DetailConfirm.SETTLE) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text(stringResource(R.string.orch_cancel)) }
            },
        )
    }
}

@Composable
private fun HorizontalThinRule() {
    Spacer(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
    )
}

@Composable
private fun ReviewSectionCard(
    task: BoardTask,
    busy: Boolean,
    onResetVerification: () -> Unit,
) {
    SectionCard {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            SectionHeaderRow(title = stringResource(R.string.orch_review))
            val execution = task.latestExecution
            val verification = execution?.verification
            when {
                execution == null -> Text(
                    text = stringResource(R.string.orch_card_not_run),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                verification == null -> Text(
                    text = stringResource(R.string.orch_no_acceptance_record),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                else -> {
                    if (verification.isInFlight) {
                        StatusPill(stringResource(R.string.orch_verifying), runningColor())
                    }
                    verification.applicability?.takeIf { it.isNotBlank() }?.let {
                        KeyValueRow(stringResource(R.string.orch_applicability), it)
                    }
                    verification.contract?.let { contract ->
                        KeyValueRow(stringResource(R.string.orch_acceptance), stringResource(if (contract.enabled) R.string.orch_enabled else R.string.orch_disabled))
                        contract.threshold?.let { threshold ->
                            KeyValueRow(stringResource(R.string.orch_threshold), String.format(Locale.ROOT, "%.2f", threshold))
                        }
                        contract.preset?.takeIf { it.isNotBlank() }?.let { KeyValueRow(stringResource(R.string.orch_preset), it) }
                        contract.modelSource?.takeIf { it.isNotBlank() }?.let {
                            KeyValueRow(stringResource(R.string.orch_model_source), it, monospaceValue = true)
                        }
                        contract.route?.let { route ->
                            KeyValueRow(
                                stringResource(R.string.orch_judge),
                                route.qualifiedModel + (route.reasoningEffort?.let { " · $it" } ?: ""),
                                monospaceValue = true,
                            )
                        }
                        contract.requestedEffort?.takeIf { it.isNotBlank() }?.let {
                            KeyValueRow(stringResource(R.string.orch_requested_effort), it)
                        }
                    }
                    verification.failedReason?.takeIf { it.isNotBlank() }?.let { reason ->
                        SelectionContainer {
                            Text(
                                text = reason,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        verification.failedAt?.let { at ->
                            KeyValueRow(stringResource(R.string.orch_failed_at), formatBoardStamp(at) ?: stringResource(R.string.orch_unknown))
                        }
                    }
                    if (verification.attempts.isEmpty()) {
                        Text(
                            text = stringResource(R.string.orch_no_acceptance_attempts),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        verification.attempts.forEachIndexed { index, attempt ->
                            val outcomeText: String
                            val outcomeColor = when {
                                !attempt.error.isNullOrBlank() -> {
                                    outcomeText = stringResource(R.string.orch_no_verdict, attempt.error.orEmpty())
                                    warningColor()
                                }
                                !attempt.invalidReason.isNullOrBlank() -> {
                                    outcomeText = stringResource(R.string.orch_invalid_reason, attempt.invalidReason.orEmpty())
                                    MaterialTheme.colorScheme.error
                                }
                                attempt.passed -> {
                                    outcomeText = stringResource(R.string.orch_passed)
                                    okColor()
                                }
                                else -> {
                                    outcomeText = stringResource(R.string.orch_failed)
                                    MaterialTheme.colorScheme.error
                                }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.orch_attempt_stage, index + 1, attempt.stage),
                                        style = MaterialTheme.typography.labelLarge,
                                        modifier = Modifier.weight(1f),
                                    )
                                    StatusPill(outcomeText, outcomeColor)
                                }
                                Text(
                                    text = stringResource(R.string.orch_score_baseline, attempt.score, attempt.baseline),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                formatBoardStamp(attempt.at)?.let { stamp ->
                                    Text(
                                        text = stamp,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            OutlinedButton(
                onClick = onResetVerification,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.orch_reset_verification))
            }
            Text(
                text = stringResource(R.string.orch_verdict_host_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ExecutionHistoryRow(
    execution: BoardExecution,
    onOpenSession: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            StatusPill(
                label = if (execution.isOpen) "running" else (execution.result ?: "settled"),
                color = executionResultColor(execution.isOpen, execution.result),
            )
            if (execution.isExternal) MetaBadge(stringResource(R.string.orch_external_badge))
            Spacer(Modifier.weight(1f))
        }
        val unknownStamp = stringResource(R.string.orch_unknown_lower)
        val startedStamp = formatBoardStamp(execution.startedAt) ?: unknownStamp
        val endedStamp = execution.endedAt?.let { endedAt ->
            stringResource(R.string.orch_ended_suffix, formatBoardStamp(endedAt) ?: unknownStamp)
        }.orEmpty()
        Text(
            text = stringResource(R.string.orch_started_at, startedStamp) + endedStamp,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        execution.initiatedBy?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = stringResource(R.string.orch_started_by, it),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        execution.error?.takeIf { it.isNotBlank() }?.let { error ->
            SelectionContainer {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        execution.summary?.text?.takeIf { it.isNotBlank() }?.let { summary ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
            ) {
                MarkdownText(
                    markdown = summary,
                    modifier = Modifier.padding(10.dp),
                )
            }
        }
        val sessionId = execution.sessionId?.takeIf { it.isNotBlank() }
        if (sessionId != null) {
            Text(
                text = sessionId,
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            OutlinedButton(
                onClick = { onOpenSession(sessionId) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = Icons.Default.OpenInNew,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Text(stringResource(R.string.orch_open_session), modifier = Modifier.padding(start = 6.dp))
            }
        }
    }
}
