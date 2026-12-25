package dev.dsh.whale.ui.team

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.team.TeamHubException
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import dev.dsh.whale.team.TeamQuestion
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun teamErrorText(error: Throwable): String = when (error) {
    is TeamHubException -> error.userMessage
    is dev.dsh.whale.account.UserFacingError -> error.userMessage
    else -> error.message?.takeIf { it.isNotBlank() } ?: "The team request failed. Try again."
}

@Composable
internal fun teamStatusColor(kind: TeamIssueStatus?): Color = when (kind) {
    TeamIssueStatus.DONE -> MaterialTheme.colorScheme.primary
    TeamIssueStatus.FAILED, TeamIssueStatus.CANCELED -> MaterialTheme.colorScheme.error
    TeamIssueStatus.IN_REVIEW -> MaterialTheme.colorScheme.primary
    TeamIssueStatus.RUNNING -> MaterialTheme.colorScheme.primary
    TeamIssueStatus.WAITING_HOST -> MaterialTheme.colorScheme.tertiary
    TeamIssueStatus.ASSIGNED, TeamIssueStatus.TODO, null -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
internal fun TeamStatusBadge(statusLabel: String, kind: TeamIssueStatus?) {
    StatusPill(teamStatusLabelText(kind, statusLabel), teamStatusColor(kind))
}

@Composable
internal fun TeamBanner(
    text: String,
    error: Boolean = false,
    progress: Boolean = false,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (progress) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Text(
                localizedTeamText(text) ?: text,
                modifier = Modifier.weight(1f),
                color = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                style = MaterialTheme.typography.bodySmall,
            )
            if (onDismiss != null) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.team_ui_dismiss)) }
            }
        }
    }
}

@Composable
internal fun TeamInitialAvatar(name: String, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier.size(40.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name.trim().firstOrNull()?.uppercase() ?: "?",
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun TeamIssueCardRow(
    issue: TeamIssue,
    assigneeText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(issue.reference, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TeamStatusBadge(issue.statusLabel, issue.statusKind)
                Text(
                    TeamUiLogic.relativeTime(issue.updatedAtEpochMs),
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                issue.title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.team_ui_assignee_format, assigneeText),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun TeamQuestionCard(
    question: TeamQuestion,
    store: TeamHubStore,
    isWriting: Boolean,
    questionNotice: String?,
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    var selected by remember(question.id) { mutableStateOf<Set<String>>(emptySet()) }
    var custom by remember(question.id) { mutableStateOf("") }
    var submitting by remember(question.id) { mutableStateOf(false) }
    var localError by remember(question.id) { mutableStateOf<String?>(null) }
    val busy = isWriting || submitting
    val canSubmit = question.isOpen && !busy && TeamUiLogic.canSubmitAnswer(selected, custom)

    val borderModifier = if (highlighted) {
        modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(18.dp))
    } else modifier

    SectionCard(modifier = borderModifier) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusPill(stringResource(if (question.multiSelect) R.string.team_ui_multi_select else R.string.team_ui_question), MaterialTheme.colorScheme.primary)
                Text(
                    TeamUiLogic.relativeTime(question.createdAtEpochMs),
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(question.text, style = MaterialTheme.typography.titleSmall)

            if (question.isOpen) {
                question.options.forEach { option ->
                    val checked = option.label in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = !busy) {
                                selected = TeamUiLogic.toggleQuestionOption(question.multiSelect, selected, option.label)
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (question.multiSelect) {
                            Checkbox(checked = checked, onCheckedChange = null, enabled = !busy)
                        } else {
                            RadioButton(selected = checked, onClick = null, enabled = !busy)
                        }
                        Column(Modifier.weight(1f)) {
                            Text(option.label, style = MaterialTheme.typography.bodyMedium)
                            option.description?.takeIf { it.isNotBlank() }?.let { desc ->
                                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }

            if (question.isOpen) {
                OutlinedTextField(
                    value = custom,
                    onValueChange = { custom = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.team_ui_or_write_answer)) },
                    minLines = 1,
                    maxLines = 4,
                    enabled = !busy,
                )
                Button(
                    enabled = canSubmit,
                    onClick = {
                        if (submitting) return@Button
                        submitting = true
                        localError = null
                        val chosen = TeamUiLogic.orderedSelectedOptions(question.options.map { it.label }, selected)
                        val customText = custom.trim().ifEmpty { null }
                        scope.launch {
                            try {
                                val ok = store.answer(question.id, selected = chosen, custom = customText)
                                if (ok || store.questionNotice.value != null) {
                                    selected = emptySet()
                                    custom = ""
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                localError = teamErrorText(e)
                            } finally {
                                submitting = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(if (submitting) R.string.team_ui_sending_answer else R.string.team_ui_send_answer))
                }
                if (submitting) LinearProgressIndicator(Modifier.fillMaxWidth())
            }

            localError?.let { TeamBanner(it, error = true, onDismiss = { localError = null }) }
            questionNotice?.let { TeamBanner(it, error = false) }
        }
    }
}

@Composable
internal fun TeamMemberRowContent(
    name: String,
    handle: String?,
    role: String,
    isMe: Boolean,
    status: String = "active",
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TeamInitialAvatar(name)
        Column(Modifier.weight(1f)) {
            Text(
                if (isMe) stringResource(R.string.team_ui_name_you_format, name) else name,
                style = MaterialTheme.typography.titleSmall,
            )
            if (!handle.isNullOrBlank()) {
                Text("@$handle", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (status != "active") {
            StatusPill(status, MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (role != "member") {
            StatusPill(if (role == "admin") stringResource(R.string.team_ui_role_admin) else role.replaceFirstChar { it.uppercase() }, MaterialTheme.colorScheme.primary)
        }
    }
}
