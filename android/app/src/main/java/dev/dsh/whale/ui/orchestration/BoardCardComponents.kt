package dev.dsh.whale.ui.orchestration

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardAction
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardState
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.TeamMirrorLink
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.MenuCaption
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.MetaTag
import dev.dsh.whale.ui.components.SecondaryButton
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.plainPreview
import dev.dsh.whale.ui.session.relativeTimeText
import dev.dsh.whale.ui.theme.WhaleTheme

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BoardTaskCard(
    task: BoardTask,
    boardState: BoardState,
    showsSubtasks: Boolean,
    childCount: Int,
    applying: Boolean,
    onOpen: () -> Unit,
    onPerform: (BoardAction) -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = WhaleTheme.colors
    var menuOpen by remember { mutableStateOf(false) }
    val launchAction = BoardRules.launch(task)
    val parentTitle = task.parentId?.let { pid -> boardState.snapshot?.task(pid)?.title }
    val teamLink = TeamMirrorLink.of(task)
    val preview = remember(task.description, task.prompt) { plainPreview(task.description.ifBlank { task.prompt }) }
    val lastError = task.latestExecution?.error?.takeIf { it.isNotBlank() && task.column == BoardColumn.FAILED }
    val facts = listOfNotNull(
        relativeTimeText((task.updatedAt ?: task.createdAt)?.toDouble()),
        task.model?.let { qualified -> boardState.modelOptions.firstOrNull { it.id == qualified }?.name ?: qualified.substringAfterLast('/') },
        task.reasoningEffort?.takeIf { it.isNotBlank() },
        if (childCount > 0) {
            if (childCount == 1) stringResource(R.string.orch_subtask_count_one) else stringResource(R.string.orch_subtask_count_other, childCount)
        } else null,
    )
    Surface(
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).combinedClickable(
            onClickLabel = stringResource(R.string.orch_open_details),
            onLongClickLabel = stringResource(R.string.orch_card_actions),
            onLongClick = { menuOpen = true },
            onClick = onOpen,
        ),
        shape = RoundedCornerShape(16.dp),
        color = colors.card,
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (task.isArchived || task.hasOpenExecution || task.isSubtask || teamLink != null || task.teamRun || task.goalRun) {
                Row(
                    Modifier.padding(end = 8.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (task.hasOpenExecution) StatusPill(stringResource(R.string.orch_running), colors.running, live = true)
                    if (task.isArchived) MetaTag(stringResource(R.string.orch_archived), icon = WhaleIcons.Archive)
                    if (task.isSubtask) MetaTag(stringResource(R.string.orch_subtask_badge), icon = WhaleIcons.Subtask)
                    teamLink?.reference?.let { ref -> MetaTag(ref, emphasized = true) }
                    if (task.teamRun) MetaTag(stringResource(R.string.orch_team_run_badge))
                    if (task.goalRun) MetaTag(stringResource(R.string.orch_goal_badge))
                }
            }
            Row(verticalAlignment = Alignment.Top) {
                Text(
                    text = task.title.ifBlank { stringResource(R.string.orch_untitled_card) },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(top = 3.dp),
                )
                Box {
                    IconAction(WhaleIcons.More, stringResource(R.string.orch_card_actions), { menuOpen = true }, size = 32.dp, iconSize = 18.dp, tint = colors.textFaint)
                    BoardCardMenu(task, menuOpen, applying, { menuOpen = false }, onOpen, onPerform, onOpenSession)
                }
            }
            if (!parentTitle.isNullOrBlank() && !showsSubtasks) {
                Text(
                    stringResource(R.string.orch_under_parent, parentTitle), style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 8.dp),
                )
            }
            if (lastError != null) {
                Text(lastError, style = MaterialTheme.typography.bodySmall, color = colors.danger, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 8.dp))
            } else if (preview.isNotEmpty()) {
                Text(preview, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(end = 8.dp))
            }
            if (task.tags.isNotEmpty()) {
                Row(Modifier.padding(end = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    task.tags.forEach { tag -> MetaTag(tag.name) }
                }
            }
            task.schedule?.let { schedule ->
                val on = scheduleStateKind(schedule) == ScheduleStateKind.ON
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(WhaleIcons.Schedule, contentDescription = null, tint = if (on) colors.success else colors.textFaint, modifier = Modifier.size(14.dp))
                    Text(
                        listOf(boardScheduleSummaryText(schedule), boardScheduleStateText(schedule)).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    facts.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = colors.textFaint,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (launchAction != null) {
                    SecondaryButton(onClick = { onPerform(launchAction) }, enabled = !applying, compact = true) {
                        Icon(WhaleIcons.Run, contentDescription = null, tint = if (applying) colors.textFaint else colors.accent, modifier = Modifier.padding(end = 6.dp).size(14.dp))
                        Text(boardLaunchLabel(task))
                    }
                } else if (task.isArchived) {
                    SecondaryButton(onClick = { onPerform(BoardAction.Restore(task.id)) }, enabled = !applying, compact = true) { Text(stringResource(R.string.orch_restore)) }
                }
            }
        }
    }
}

@Composable
private fun BoardCardMenu(
    task: BoardTask,
    expanded: Boolean,
    applying: Boolean,
    onDismiss: () -> Unit,
    onOpen: () -> Unit,
    onPerform: (BoardAction) -> Unit,
    onOpenSession: (String) -> Unit,
) {
    WhaleMenu(expanded = expanded, onDismissRequest = onDismiss) {
        WhaleMenuItem(stringResource(R.string.orch_open_details), { onDismiss(); onOpen() }, icon = WhaleIcons.External)
        task.latestExecution?.sessionId?.takeIf { it.isNotBlank() }?.let { sessionId ->
            WhaleMenuItem(stringResource(R.string.orch_open_session), { onDismiss(); onOpenSession(sessionId) }, icon = WhaleIcons.Session)
        }
        MenuCaption(stringResource(R.string.orch_move_title))
        BoardColumn.displayOrder.forEach { column ->
            WhaleMenuItem(
                boardColumnLabel(column),
                { onDismiss(); if (task.column != column) onPerform(BoardAction.Move(task.id, column)) },
                enabled = !applying, checked = task.column == column,
            )
        }
        MenuDivider()
        WhaleMenuItem(
            stringResource(if (task.isArchived) R.string.orch_restore else R.string.orch_archive),
            { onDismiss(); onPerform(if (task.isArchived) BoardAction.Restore(task.id) else BoardAction.Archive(task.id)) },
            icon = if (task.isArchived) WhaleIcons.Restore else WhaleIcons.Archive, enabled = !applying,
        )
    }
}

@Composable
internal fun BoardLaneColumn(
    column: BoardColumn,
    tasks: List<BoardTask>,
    boardState: BoardState,
    showsSubtasks: Boolean,
    childCounts: Map<String, Int>,
    onOpenTask: (String) -> Unit,
    onPerform: (BoardAction) -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 32.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            StatusDot(columnAccentColor(column))
            Text(boardColumnLabel(column), style = MaterialTheme.typography.titleSmall, maxLines = 1)
            Text(tasks.size.toString(), style = MaterialTheme.typography.labelMedium, color = WhaleTheme.colors.textFaint)
        }
        BoardCardList(column, tasks, boardState, showsSubtasks, childCounts, boardState.applying, PaddingValues(bottom = 24.dp), onOpenTask, onPerform, onOpenSession, Modifier.weight(1f))
    }
}

/** One column's cards: a page of the phone pager, or a lane of the wide board. */
@Composable
internal fun BoardCardList(
    column: BoardColumn,
    tasks: List<BoardTask>,
    boardState: BoardState,
    showsSubtasks: Boolean,
    childCounts: Map<String, Int>,
    applying: Boolean,
    contentPadding: PaddingValues,
    onOpenTask: (String) -> Unit,
    onPerform: (BoardAction) -> Unit,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    LazyColumn(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = contentPadding) {
        if (tasks.isEmpty()) {
            item(key = "empty-${column.wire}") {
                EmptyState(
                    title = stringResource(R.string.orch_board_empty_column),
                    detail = stringResource(R.string.orch_no_column_cards, boardColumnLabel(column)),
                    modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                )
            }
        }
        items(tasks, key = { it.id }) { task ->
            BoardTaskCard(
                task = task, boardState = boardState, showsSubtasks = showsSubtasks, childCount = childCounts[task.id] ?: 0,
                applying = applying, onOpen = { onOpenTask(task.id) }, onPerform = onPerform, onOpenSession = onOpenSession,
                modifier = Modifier.animateItem(),
            )
        }
    }
}
