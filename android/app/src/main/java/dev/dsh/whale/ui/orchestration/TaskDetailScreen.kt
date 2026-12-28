package dev.dsh.whale.ui.orchestration

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
import dev.dsh.whale.ui.components.ButtonLabel
import dev.dsh.whale.ui.components.ButtonTone
import dev.dsh.whale.ui.components.GroupLabel
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.ListGroup
import dev.dsh.whale.ui.components.ListRow
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.RowDivider
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.SwitchRow
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.session.relativeTimeText
import dev.dsh.whale.ui.theme.WhaleTheme
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class DetailConfirm {
    SETTLE,
    ARCHIVE_OR_RESTORE,
    DELETE,
    RESET_VERIFICATION,
    DISCARD_EDITS,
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
    backEnabled: Boolean = true,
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
    var editing by remember(task.id) { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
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
                editing = false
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

    val editPatch = if (labelsDirty) textPatch.copy(tags = buildTagUpdate(task.tags, labelSelection)) else textPatch
    val dirty = !editPatch.isEmpty
    fun leaveEditor() {
        if (dirty) pendingConfirm = DetailConfirm.DISCARD_EDITS else editing = false
    }
    BackHandler(enabled = backEnabled && editing) { leaveEditor() }

    Surface(modifier = modifier.fillMaxSize(), color = WhaleTheme.colors.canvas) {
        Column(Modifier.fillMaxSize().navigationBarsPadding()) {
            DetailTopBar(
                title = stringResource(if (editing) R.string.orch_edit_task else R.string.orch_task_title),
                onClose = { if (editing) leaveEditor() else onClose() },
                closeShowsBackArrow = closeShowsBackArrow && !editing,
                actions = {
                    if (!editing) {
                        IconAction(WhaleIcons.Edit, stringResource(R.string.orch_edit_task), { editing = true }, enabled = !busy)
                        Box {
                            IconAction(WhaleIcons.More, stringResource(R.string.orch_more_actions), { overflowOpen = true })
                            TaskOverflowMenu(
                                task = task,
                                expanded = overflowOpen,
                                busy = busy,
                                onDismiss = { overflowOpen = false },
                                onCopyPrompt = { clipboard.setText(AnnotatedString(task.prompt)) },
                                onRecordOutcome = { showRecordOutcome = true },
                                onConfirm = { pendingConfirm = it },
                            )
                        }
                    }
                },
            )
            Column(
                modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                val storeError = boardState.errorMessage
                localWriteError?.let { message ->
                    HostErrorBanner(
                        text = message,
                        hostCode = localWriteCode,
                        onDismiss = {
                            localWriteError = null
                            localWriteCode = null
                            failedCommand = null
                            boardStore.clearError()
                        },
                        onRetry = if (failedCommand != null && !busy) ({ retryFailed() }) else null,
                    )
                }
                if (storeError != null && storeError != localWriteError) {
                    HostErrorBanner(text = storeError, hostCode = boardState.lastHostFailure?.code, onDismiss = { boardStore.clearError() })
                }

                if (editing) {
                    TaskEditor(
                        title = titleDraft, onTitle = { titleDraft = it },
                        prompt = promptDraft, onPrompt = { promptDraft = it },
                        description = descriptionDraft, onDescription = { descriptionDraft = it },
                        workspace = workspaceDraft, onWorkspace = { workspaceDraft = it },
                        labels = labelSelection, onLabels = { labelSelection = it },
                        candidates = BoardRules.tagCandidates(boardState.snapshot),
                        enabled = !busy,
                    )
                } else {
                    TaskHeadline(task = task, busy = busy, onMove = { column -> perform(BoardAction.Move(task.id, column)) })
                    if (task.description.isNotBlank()) FoldedMarkdown(stringResource(R.string.orch_description), task.description)
                    if (task.prompt.isBlank()) {
                        Text(stringResource(R.string.orch_no_prompt), style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textFaint)
                    } else {
                        FoldedMarkdown(stringResource(R.string.orch_prompt), task.prompt)
                    }

                    ListGroup(title = stringResource(R.string.orch_run_settings), footer = stringResource(R.string.orch_targets_catalog_hint)) {
                        PermissionSelectField(
                            current = task.permission,
                            choices = boardState.permissionChoices,
                            sessionDefault = boardState.sessionDefaultPermission,
                            enabled = !busy,
                            onPick = { picked -> perform(BoardAction.Update(task.id, BoardTaskPatch(permission = picked.orEmpty()))) },
                        )
                        RowDivider(49.dp)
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
                                val patch = if (option == null) BoardTaskPatch(model = "")
                                    else BoardRules.modelPatch(option.provider, option.model)
                                perform(BoardAction.Update(task.id, patch))
                            },
                        )
                        RowDivider(49.dp)
                        EffortSelectField(
                            qualifiedModel = task.model,
                            currentEffort = task.reasoningEffort,
                            boardState = boardState,
                            enabled = !busy,
                            onPick = { effort -> perform(BoardAction.Update(task.id, BoardTaskPatch(reasoningEffort = effort.orEmpty()))) },
                        )
                        RowDivider()
                        ExecutionTogglesBlock(
                            reuseSession = task.reuseSession,
                            teamRun = task.teamRun,
                            goalRun = task.goalRun,
                            skipVerification = task.skipVerification,
                            teamRunAvailable = boardState.teamRunAvailable,
                            goalRunEnabled = boardState.goalRunEnabled,
                            enabled = !busy,
                            onReuseChange = { perform(BoardAction.Update(task.id, BoardTaskPatch(reuseSession = it))) },
                            onTeamRunChange = { perform(BoardAction.Update(task.id, BoardTaskPatch(teamRun = it))) },
                            onGoalRunChange = { perform(BoardAction.Update(task.id, BoardTaskPatch(goalRun = it))) },
                            onSkipVerificationChange = { on -> perform(BoardAction.Update(task.id, BoardTaskPatch(skipVerification = on))) },
                        )
                    }

                    val schedule = task.schedule
                    ListGroup(title = stringResource(R.string.orch_schedule)) {
                        ListRow(
                            title = stringResource(if (schedule == null) R.string.orch_set_schedule else R.string.orch_change_schedule),
                            icon = WhaleIcons.Schedule,
                            value = if (schedule == null) stringResource(R.string.orch_schedule_none) else null,
                            enabled = !busy,
                            chevron = true,
                            onClick = { showScheduleSheet = true },
                        )
                        if (schedule != null) {
                            RowDivider()
                            ScheduleSummaryBlock(schedule = schedule, hostTimeZone = boardState.scheduler?.timeZone, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                            RowDivider()
                            SwitchRow(
                                title = stringResource(R.string.orch_scheduled_runs),
                                checked = schedule.enabled,
                                onCheckedChange = { on -> perform(BoardAction.SetSchedule(task.id, BoardSchedulePatch.enabled(on))) },
                                enabled = !busy,
                            )
                        }
                    }

                    SubtaskGroup(
                        ancestors = ancestors,
                        children = children,
                        childCounts = childCounts,
                        refusal = BoardRules.subtaskRefusal(task, boardState.maxSubtaskDepth, boardState.snapshot?.tasks),
                        busy = busy,
                        onOpenTask = onOpenTask,
                        onCreate = { onCreateSubtask(task.id) },
                    )

                    ReviewSectionCard(task = task, busy = busy, onResetVerification = { pendingConfirm = DetailConfirm.RESET_VERIFICATION })

                    ListGroup(title = stringResource(R.string.orch_execution_history)) {
                        if (task.executions.isEmpty()) {
                            Text(
                                stringResource(R.string.orch_no_executions), style = MaterialTheme.typography.bodySmall,
                                color = WhaleTheme.colors.textFaint, modifier = Modifier.padding(16.dp),
                            )
                        }
                        task.executions.asReversed().forEachIndexed { index, execution ->
                            if (index > 0) RowDivider()
                            ExecutionHistoryRow(execution = execution, onOpenSession = onOpenSession)
                        }
                    }

                    ListGroup(title = stringResource(R.string.orch_card_info)) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                            KeyValueRow(stringResource(R.string.orch_created), formatBoardStamp(task.createdAt) ?: stringResource(R.string.orch_unknown))
                            KeyValueRow(stringResource(R.string.orch_updated), formatBoardStamp(task.updatedAt ?: task.createdAt) ?: stringResource(R.string.orch_unknown))
                            if (task.isArchived) KeyValueRow(stringResource(R.string.orch_archived), formatBoardStamp(task.archivedAt) ?: stringResource(R.string.orch_yes))
                            task.workspaceId?.takeIf { it.isNotBlank() }?.let { KeyValueRow(stringResource(R.string.orch_workspace), it, monospaceValue = true) }
                            KeyValueRow(stringResource(R.string.orch_card_id), task.id, monospaceValue = true)
                        }
                    }
                }
            }

            TaskActionBar(
                task = task,
                editing = editing,
                busy = busy,
                canSave = dirty && titleDraft.trim().isNotEmpty(),
                onSave = { perform(BoardAction.Update(task.id, editPatch)) },
                onCancel = { leaveEditor() },
                onLaunch = { perform(it) },
                onSettle = { pendingConfirm = DetailConfirm.SETTLE },
                onOpenSession = onOpenSession,
            )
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
            DetailConfirm.DISCARD_EDITS -> {
                title = stringResource(R.string.orch_discard_title)
                message = stringResource(R.string.orch_discard_message)
                confirmLabel = stringResource(R.string.orch_discard)
            }
        }
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = {
                QuietButton(
                    onClick = {
                        pendingConfirm = null
                        val action = when (confirm) {
                            DetailConfirm.DISCARD_EDITS -> {
                                reseedFromStore()
                                editing = false
                                return@QuietButton
                            }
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
                        color = if (confirm != DetailConfirm.ARCHIVE_OR_RESTORE && confirm != DetailConfirm.RESET_VERIFICATION) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                    )
                }
            },
            dismissButton = {
                QuietButton(onClick = { pendingConfirm = null }) { Text(stringResource(if (confirm == DetailConfirm.DISCARD_EDITS) R.string.orch_keep_editing else R.string.orch_cancel)) }
            },
        )
    }
}

@Composable
private fun TaskOverflowMenu(
    task: BoardTask,
    expanded: Boolean,
    busy: Boolean,
    onDismiss: () -> Unit,
    onCopyPrompt: () -> Unit,
    onRecordOutcome: () -> Unit,
    onConfirm: (DetailConfirm) -> Unit,
) {
    WhaleMenu(expanded = expanded, onDismissRequest = onDismiss) {
        WhaleMenuItem(stringResource(R.string.orch_copy_prompt), { onDismiss(); onCopyPrompt() }, icon = WhaleIcons.Copy)
        WhaleMenuItem(stringResource(R.string.orch_record_external_outcome), { onDismiss(); onRecordOutcome() }, icon = WhaleIcons.Review, enabled = !busy)
        WhaleMenuItem(
            stringResource(if (task.isArchived) R.string.orch_restore else R.string.orch_archive),
            { onDismiss(); onConfirm(DetailConfirm.ARCHIVE_OR_RESTORE) },
            icon = if (task.isArchived) WhaleIcons.Restore else WhaleIcons.Archive, enabled = !busy,
        )
        MenuDivider()
        WhaleMenuItem(stringResource(R.string.orch_delete), { onDismiss(); onConfirm(DetailConfirm.DELETE) }, icon = WhaleIcons.Delete, enabled = !busy, danger = true)
    }
}

@Composable
private fun TaskHeadline(task: BoardTask, busy: Boolean, onMove: (BoardColumn) -> Unit) {
    val colors = WhaleTheme.colors
    var moveOpen by remember { mutableStateOf(false) }
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box {
                val hue = columnAccentColor(task.column)
                Row(
                    Modifier.clip(CircleShape).background(colors.soft(hue))
                        .clickable(enabled = !busy, onClickLabel = stringResource(R.string.orch_move_to_ellipsis), role = Role.DropdownList) { moveOpen = true }
                        .heightIn(min = 32.dp).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    StatusDot(hue, size = 7.dp, live = task.hasOpenExecution)
                    Text(task.column?.let { boardColumnLabel(it) } ?: task.status, style = MaterialTheme.typography.labelLarge, color = hue)
                    Icon(WhaleIcons.Down, contentDescription = null, tint = hue, modifier = Modifier.size(15.dp))
                }
                WhaleMenu(expanded = moveOpen, onDismissRequest = { moveOpen = false }) {
                    MenuCaption(stringResource(R.string.orch_move_title))
                    BoardColumn.displayOrder.forEach { column ->
                        WhaleMenuItem(
                            boardColumnLabel(column),
                            { moveOpen = false; if (task.column != column) onMove(column) },
                            enabled = !busy, checked = task.column == column,
                        )
                    }
                }
            }
            if (busy) BusyLabel(stringResource(R.string.orch_applying))
            else relativeTimeText((task.updatedAt ?: task.createdAt)?.toDouble())?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = colors.textFaint) }
        }
        SelectionContainer { Text(task.title.ifBlank { stringResource(R.string.orch_untitled_card) }, style = MaterialTheme.typography.headlineSmall) }
        if (task.tags.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                task.tags.forEach { tag -> MetaTag(tag.name, icon = WhaleIcons.Label) }
            }
        }
    }
}

private val FoldedTextHeight = 220.dp

/** Long prompts open folded: the settings below stay one flick away, and the text is never cut without saying so. */
@Composable
private fun FoldedMarkdown(title: String, markdown: String) {
    var expanded by remember(markdown) { mutableStateOf(false) }
    var overflows by remember(markdown) { mutableStateOf(false) }
    val limit = with(androidx.compose.ui.platform.LocalDensity.current) { FoldedTextHeight.roundToPx() }
    val card = WhaleTheme.colors.card
    ListGroup(title = title) {
        Box {
            Box(
                Modifier.fillMaxWidth().then(if (expanded) Modifier else Modifier.heightIn(max = FoldedTextHeight + 28.dp)).clipToBounds(),
            ) {
                MarkdownText(
                    markdown = markdown,
                    modifier = Modifier.wrapContentHeight(Alignment.Top, unbounded = true).fillMaxWidth()
                        .onSizeChanged { overflows = it.height > limit + 40 }.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
            if (overflows && !expanded) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(72.dp).background(Brush.verticalGradient(listOf(card.copy(alpha = 0f), card))))
        }
        if (overflows) {
            Row(
                Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }.heightIn(min = 44.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) { Text(stringResource(if (expanded) R.string.orch_show_less else R.string.orch_show_full_text), style = MaterialTheme.typography.labelLarge, color = WhaleTheme.colors.accent) }
        }
    }
}

@Composable
private fun TaskEditor(
    title: String, onTitle: (String) -> Unit,
    prompt: String, onPrompt: (String) -> Unit,
    description: String, onDescription: (String) -> Unit,
    workspace: String, onWorkspace: (String) -> Unit,
    labels: Set<String>, onLabels: (Set<String>) -> Unit,
    candidates: List<String>,
    enabled: Boolean,
) {
    WhaleTextField(title, onTitle, Modifier.fillMaxWidth(), enabled = enabled, maxLines = 3, isError = title.trim().isEmpty(), label = { Text(stringResource(R.string.orch_title)) })
    WhaleTextField(
        prompt, onPrompt, Modifier.fillMaxWidth(), enabled = enabled, minLines = 6, maxLines = 18,
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        label = { Text(stringResource(R.string.orch_prompt)) },
    )
    WhaleTextField(description, onDescription, Modifier.fillMaxWidth(), enabled = enabled, minLines = 3, maxLines = 12, label = { Text(stringResource(R.string.orch_description_optional)) })
    Column {
        GroupLabel(stringResource(R.string.orch_labels))
        TagPickerField(candidates = candidates, selectedNames = labels, enabled = enabled, onChange = onLabels)
        Text(
            stringResource(R.string.orch_labels_candidates_hint), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal),
            color = WhaleTheme.colors.textFaint, modifier = Modifier.padding(top = 8.dp),
        )
    }
    WhaleTextField(
        workspace, onWorkspace, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
        label = { Text(stringResource(R.string.orch_workspace_override_optional)) },
        supportingText = { Text(stringResource(R.string.orch_workspace_override_support)) },
    )
}

/** The page's one decision, always under the thumb: run it, watch it, or save what was typed. */
@Composable
private fun TaskActionBar(
    task: BoardTask,
    editing: Boolean,
    busy: Boolean,
    canSave: Boolean,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onLaunch: (BoardAction) -> Unit,
    onSettle: () -> Unit,
    onOpenSession: (String) -> Unit,
) {
    val launch = BoardRules.launch(task)
    val sessionId = task.latestExecution?.sessionId?.takeIf { it.isNotBlank() }
    if (!editing && launch == null && sessionId == null && !task.hasOpenExecution) return
    Column(Modifier.fillMaxWidth().background(WhaleTheme.colors.canvas)) {
        RowDivider(0.dp)
        Row(
            Modifier.fillMaxWidth().imePadding().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (editing) {
                SecondaryButton(onClick = onCancel, enabled = !busy, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.orch_cancel)) }
                PrimaryButton(onClick = onSave, enabled = canSave && !busy, modifier = Modifier.weight(1f)) {
                    ButtonLabel(stringResource(if (busy) R.string.orch_saving else R.string.orch_save_changes), busy = busy)
                }
                return@Row
            }
            if (task.hasOpenExecution) SecondaryButton(onClick = onSettle, enabled = !busy, tone = ButtonTone.Danger, modifier = Modifier.weight(1f)) { ButtonLabel(stringResource(R.string.orch_force_settle), WhaleIcons.Stop) }
            if (sessionId != null) {
                val open: @Composable RowScope.() -> Unit = { ButtonLabel(stringResource(R.string.orch_open_session), WhaleIcons.Session) }
                if (launch == null) PrimaryButton(onClick = { onOpenSession(sessionId) }, modifier = Modifier.weight(1f), content = open)
                else SecondaryButton(onClick = { onOpenSession(sessionId) }, modifier = Modifier.weight(1f), content = open)
            }
            if (launch != null) PrimaryButton(onClick = { onLaunch(launch) }, enabled = !busy, modifier = Modifier.weight(1f)) { ButtonLabel(boardLaunchLabel(task), WhaleIcons.Run, busy = busy) }
        }
    }
}

@Composable
private fun SubtaskGroup(
    ancestors: List<BoardTask>,
    children: List<BoardTask>,
    childCounts: Map<String, Int>,
    refusal: String?,
    busy: Boolean,
    onOpenTask: (String) -> Unit,
    onCreate: () -> Unit,
) {
    ListGroup(title = stringResource(R.string.orch_subtasks), footer = refusal) {
        ancestors.forEachIndexed { index, ancestor ->
            if (index > 0) RowDivider(49.dp)
            ListRow(
                title = ancestor.title.ifBlank { stringResource(R.string.orch_untitled) },
                icon = WhaleIcons.Up, chevron = true, onClick = { onOpenTask(ancestor.id) },
            )
        }
        children.forEachIndexed { index, child ->
            if (index > 0 || ancestors.isNotEmpty()) RowDivider(49.dp)
            ListRow(
                title = child.title.ifBlank { stringResource(R.string.orch_untitled_subtask) },
                icon = WhaleIcons.Subtask,
                iconHue = columnAccentColor(child.column),
                value = listOfNotNull(
                    if (child.isArchived) stringResource(R.string.orch_archived) else child.column?.let { boardColumnLabel(it) },
                    childCounts[child.id]?.takeIf { it > 0 }?.toString(),
                ).joinToString(" · "),
                chevron = true,
                onClick = { onOpenTask(child.id) },
            )
        }
        if (children.isEmpty() && refusal != null && ancestors.isEmpty()) {
            Text(stringResource(R.string.orch_no_subtasks), style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textFaint, modifier = Modifier.padding(16.dp))
        }
        if (refusal == null) {
            if (children.isNotEmpty() || ancestors.isNotEmpty()) RowDivider(49.dp)
            ListRow(title = stringResource(R.string.orch_new_subtask), icon = WhaleIcons.Add, iconHue = WhaleTheme.colors.accent, enabled = !busy, onClick = onCreate)
        }
    }
}

@Composable
private fun ReviewSectionCard(
    task: BoardTask,
    busy: Boolean,
    onResetVerification: () -> Unit,
) {
    ListGroup(title = stringResource(R.string.orch_review), footer = stringResource(R.string.orch_verdict_host_hint)) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
                        StatusPill(stringResource(R.string.orch_verifying), WhaleTheme.colors.running)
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
                                    WhaleTheme.colors.warning
                                }
                                !attempt.invalidReason.isNullOrBlank() -> {
                                    outcomeText = stringResource(R.string.orch_invalid_reason, attempt.invalidReason.orEmpty())
                                    MaterialTheme.colorScheme.error
                                }
                                attempt.passed -> {
                                    outcomeText = stringResource(R.string.orch_passed)
                                    WhaleTheme.colors.success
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
            if (verification != null) SecondaryButton(onClick = onResetVerification, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.orch_reset_verification))
            }
        }
    }
}

@Composable
private fun ExecutionHistoryRow(execution: BoardExecution, onOpenSession: (String) -> Unit) {
    val colors = WhaleTheme.colors
    val sessionId = execution.sessionId?.takeIf { it.isNotBlank() }
    Column(
        Modifier.fillMaxWidth().then(
            if (sessionId != null) Modifier.clickable(onClickLabel = stringResource(R.string.orch_open_session), role = Role.Button) { onOpenSession(sessionId) } else Modifier,
        ).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusPill(executionResultLabel(execution), executionResultColor(execution.isOpen, execution.result), live = execution.isOpen)
            if (execution.isExternal) MetaTag(stringResource(R.string.orch_external_badge))
            Spacer(Modifier.weight(1f))
            relativeTimeText((execution.endedAt ?: execution.startedAt)?.toDouble())?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = colors.textFaint) }
            if (sessionId != null) Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(16.dp))
        }
        val unknownStamp = stringResource(R.string.orch_unknown_lower)
        val endedStamp = execution.endedAt?.let { stringResource(R.string.orch_ended_suffix, formatBoardStamp(it) ?: unknownStamp) }.orEmpty()
        val starter = execution.initiatedBy?.takeIf { it.isNotBlank() }?.let { " · " + stringResource(R.string.orch_started_by, it) }.orEmpty()
        Text(
            stringResource(R.string.orch_started_at, formatBoardStamp(execution.startedAt) ?: unknownStamp) + endedStamp + starter,
            style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
        )
        execution.error?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.danger) }
        execution.summary?.text?.takeIf { it.isNotBlank() }?.let { MarkdownText(markdown = it) }
    }
}
