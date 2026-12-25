package dev.dsh.whale.ui.team

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.team.TeamHubException
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import dev.dsh.whale.team.TeamQuestion
import dev.dsh.whale.ui.components.InitialAvatar
import dev.dsh.whale.ui.components.NoticeBanner
import dev.dsh.whale.ui.components.NoticeTone
import dev.dsh.whale.ui.components.PrimaryButton
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleTextField
import dev.dsh.whale.ui.session.ChoiceRow
import dev.dsh.whale.ui.session.relativeTimeText
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun teamErrorText(error: Throwable): String = when (error) {
    is TeamHubException -> error.userMessage
    is dev.dsh.whale.account.UserFacingError -> error.userMessage
    else -> error.message?.takeIf { it.isNotBlank() } ?: "The team request failed. Try again."
}

@Composable
internal fun teamStatusColor(kind: TeamIssueStatus?): Color = when (kind) {
    TeamIssueStatus.DONE -> WhaleTheme.colors.success
    TeamIssueStatus.FAILED -> WhaleTheme.colors.danger
    TeamIssueStatus.IN_REVIEW -> WhaleTheme.colors.accent
    TeamIssueStatus.RUNNING -> WhaleTheme.colors.running
    TeamIssueStatus.WAITING_HOST -> WhaleTheme.colors.warning
    TeamIssueStatus.CANCELED, TeamIssueStatus.ASSIGNED, TeamIssueStatus.TODO, null -> WhaleTheme.colors.textMuted
}

@Composable
internal fun teamRelativeTime(epochMs: Long): String = relativeTimeText(epochMs.toDouble()).orEmpty()

@Composable
internal fun TeamStatusBadge(statusLabel: String, kind: TeamIssueStatus?) =
    StatusPill(teamStatusLabelText(kind, statusLabel), teamStatusColor(kind), live = kind == TeamIssueStatus.RUNNING)

@Composable
internal fun TeamBanner(
    text: String,
    error: Boolean = false,
    progress: Boolean = false,
    modifier: Modifier = Modifier,
    onDismiss: (() -> Unit)? = null,
) = NoticeBanner(
    text = localizedTeamText(text) ?: text,
    modifier = modifier,
    tone = if (error) NoticeTone.Error else NoticeTone.Accent,
    busy = progress,
    dismissDescription = stringResource(R.string.team_ui_dismiss),
    onDismiss = onDismiss,
)

@Composable
internal fun TeamIssueCardRow(issue: TeamIssue, assigneeText: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = WhaleTheme.colors
    SectionCard(modifier = modifier, onClick = onClick) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TeamStatusBadge(issue.statusLabel, issue.statusKind)
                Text(issue.reference, style = MaterialTheme.typography.labelMedium, color = colors.textFaint, modifier = Modifier.weight(1f))
                Text(teamRelativeTime(issue.updatedAtEpochMs), style = MaterialTheme.typography.labelSmall, color = colors.textFaint)
            }
            Text(issue.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(WhaleIcons.Person, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(13.dp))
                Text(assigneeText, style = MaterialTheme.typography.labelSmall, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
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
                    teamRelativeTime(question.createdAtEpochMs),
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(question.text, style = MaterialTheme.typography.titleSmall)

            if (question.isOpen) {
                question.options.forEach { option ->
                    ChoiceRow(
                        title = option.label,
                        detail = option.description,
                        selected = option.label in selected,
                        enabled = !busy,
                        multiSelect = question.multiSelect,
                        onClick = { selected = TeamUiLogic.toggleQuestionOption(question.multiSelect, selected, option.label) },
                        modifier = Modifier.border(1.dp, WhaleTheme.colors.hairline, RoundedCornerShape(14.dp)),
                    )
                }
            }

            if (question.isOpen) {
                WhaleTextField(
                    value = custom,
                    onValueChange = { custom = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.team_ui_or_write_answer)) },
                    minLines = 1,
                    maxLines = 4,
                    enabled = !busy,
                )
                PrimaryButton(
                    enabled = canSubmit,
                    onClick = {
                        if (submitting) return@PrimaryButton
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
        InitialAvatar(name, size = 38.dp)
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
