@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.BoardAction
import dev.dsh.whale.orchestration.BoardColumn
import dev.dsh.whale.orchestration.BoardCronExpression
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.BoardState
import dev.dsh.whale.orchestration.BoardTask
import dev.dsh.whale.orchestration.TeamMirrorLink
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.StatusPill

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
    var menuOpen by remember { mutableStateOf(false) }
    val launchAction = BoardRules.launch(task)
    val parentTitle = task.parentId?.let { pid -> boardState.snapshot?.task(pid)?.title }
    val teamLink = TeamMirrorLink.of(task)
    val modelName = task.model?.let { qualified ->
        boardState.modelOptions.firstOrNull { it.id == qualified }?.name ?: qualified
    }
    val targetBits = listOfNotNull(
        modelName,
        task.reasoningEffort?.takeIf { it.isNotBlank() },
        task.permission?.takeIf { it.isNotBlank() }?.let { BoardRules.permissionName(it) },
    )
    Card(
        onClick = onOpen,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (task.isArchived || task.hasOpenExecution || task.isSubtask || teamLink != null || task.teamRun || task.goalRun) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (task.hasOpenExecution) {
                        StatusPill(stringResource(R.string.orch_running), runningColor())
                    }
                    if (task.isArchived) {
                        StatusPill(stringResource(R.string.orch_archived), MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (task.isSubtask) {
                        MetaBadge(stringResource(R.string.orch_subtask_badge))
                    }
                    teamLink?.reference?.let { ref -> MetaBadge(ref, emphasized = true) }
                    if (task.teamRun) MetaBadge(stringResource(R.string.orch_team_run_badge), emphasized = true)
                    if (task.goalRun) MetaBadge(stringResource(R.string.orch_goal_badge))
                }
            }
            Text(
                text = if (task.title.isBlank()) stringResource(R.string.orch_untitled_card) else task.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (!parentTitle.isNullOrBlank() && !showsSubtasks) {
                Text(
                    text = stringResource(R.string.orch_under_parent, parentTitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (task.description.isNotBlank()) {
                Text(
                    text = task.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (task.tags.isNotEmpty()) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    task.tags.forEach { tag -> MetaBadge(tag.name, emphasized = true) }
                }
            }
            task.schedule?.let { schedule ->
                val stateColor = if (scheduleStateKind(schedule) == ScheduleStateKind.ON) okColor() else MaterialTheme.colorScheme.onSurfaceVariant
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Schedule,
                        contentDescription = null,
                        tint = stateColor,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = BoardCronExpression.summaryText(schedule),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Text(
                        text = scheduleStateText(schedule),
                        style = MaterialTheme.typography.labelSmall,
                        color = stateColor,
                        maxLines = 1,
                    )
                }
            }
            if (targetBits.isNotEmpty()) {
                Text(
                    text = targetBits.joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (childCount > 0) {
                Text(
                    text = if (showsSubtasks) {
                        if (childCount == 1) stringResource(R.string.orch_subtask_count_one) else stringResource(R.string.orch_subtask_count_other, childCount)
                    } else {
                        if (childCount == 1) stringResource(R.string.orch_hidden_subtasks_one) else stringResource(R.string.orch_hidden_subtasks_other, childCount)
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            val lastError = task.latestExecution?.error?.takeIf { it.isNotBlank() }
            if (lastError != null && task.column == BoardColumn.FAILED) {
                Text(
                    text = lastError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (launchAction != null) {
                    Button(
                        onClick = { onPerform(launchAction) },
                        enabled = !applying,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 36.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = BoardRules.launchTitle(task),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                } else if (task.isArchived) {
                    TextButton(
                        onClick = { onPerform(BoardAction.Restore(task.id)) },
                        enabled = !applying,
                    ) {
                        Text(stringResource(R.string.orch_restore))
                    }
                }
                Spacer(Modifier.weight(1f))
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.orch_card_actions))
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = { menuOpen = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.orch_open_details)) },
                            onClick = {
                                menuOpen = false
                                onOpen()
                            },
                        )
                        BoardColumn.displayOrder.forEach { column ->
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.orch_move_to, column.title)) },
                                enabled = task.column != column && !applying,
                                onClick = {
                                    menuOpen = false
                                    onPerform(BoardAction.Move(task.id, column))
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(if (task.isArchived) R.string.orch_restore else R.string.orch_archive)) },
                            enabled = !applying,
                            onClick = {
                                menuOpen = false
                                onPerform(
                                    if (task.isArchived) BoardAction.Restore(task.id) else BoardAction.Archive(task.id),
                                )
                            },
                        )
                        val sessionId = task.latestExecution?.sessionId?.takeIf { it.isNotBlank() }
                        if (sessionId != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.orch_open_session)) },
                                onClick = {
                                    menuOpen = false
                                    onOpenSession(sessionId)
                                },
                            )
                        }
                    }
                }
            }
        }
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
    Column(
        modifier = modifier.fillMaxHeight(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            StatusDot(columnAccentColor(column))
            Text(
                text = column.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            MetaBadge(tasks.size.toString())
        }
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            if (tasks.isEmpty()) {
                item(key = "empty-${column.wire}") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                    ) {
                        Text(
                            text = stringResource(R.string.orch_no_column_cards, column.title.lowercase()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            } else {
                items(tasks, key = { it.id }) { task ->
                    BoardTaskCard(
                        task = task,
                        boardState = boardState,
                        showsSubtasks = showsSubtasks,
                        childCount = childCounts[task.id] ?: 0,
                        applying = boardState.applying,
                        onOpen = { onOpenTask(task.id) },
                        onPerform = onPerform,
                        onOpenSession = onOpenSession,
                    )
                }
            }
        }
    }
}
