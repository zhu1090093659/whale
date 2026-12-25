package dev.dsh.whale.ui.team

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.team.TeamActivity
import dev.dsh.whale.team.TeamAssigneeType
import dev.dsh.whale.team.TeamComment
import dev.dsh.whale.team.TeamHubAgent
import dev.dsh.whale.team.TeamHubReviewOutcome
import dev.dsh.whale.team.TeamHubStore
import dev.dsh.whale.team.TeamInbox
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueAction
import dev.dsh.whale.team.TeamMember
import dev.dsh.whale.team.TeamPeopleRow
import dev.dsh.whale.team.TeamQuestion
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun TeamIssueDetailPane(
    issueId: String,
    store: TeamHubStore,
    issue: TeamIssue?,
    comments: List<TeamComment>,
    activity: List<TeamActivity>,
    hasMoreActivity: Boolean,
    questions: Map<String, TeamQuestion>,
    closedQuestions: Set<String>,
    inbox: TeamInbox,
    members: List<TeamMember>,
    agents: List<TeamHubAgent>,
    currentMember: TeamMember?,
    isLoading: Boolean,
    isWriting: Boolean,
    errorMessage: String?,
    questionNotice: String?,
    highlightedQuestionId: String?,
    sessionId: String?,
    customDeepLink: String?,
    onOpenDeepLink: (String) -> Unit,
    onRefresh: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val anAgentText = stringResource(R.string.team_ui_an_agent)
    val aTeammateText = stringResource(R.string.team_ui_a_teammate)
    val aTeammateLowerText = stringResource(R.string.team_ui_teammate_lower)
    val unassignedText = stringResource(R.string.team_ui_unassigned)
    val nobodyText = stringResource(R.string.team_ui_nobody)
    val actionSubmitReviewLabel = stringResource(R.string.team_ui_action_submit_review)
    val actionCompleteLabel = stringResource(R.string.team_ui_action_complete)
    val actionRetryLabel = stringResource(R.string.team_ui_action_retry)
    val actionCancelIssueLabel = stringResource(R.string.team_ui_action_cancel_issue)
    var showReject by remember(issueId) { mutableStateOf(false) }
    var rejectInstructions by remember(issueId) { mutableStateOf("") }
    var confirmCancel by remember(issueId) { mutableStateOf(false) }
    var localInfo by remember(issueId) { mutableStateOf<String?>(null) }
    var localError by remember(issueId) { mutableStateOf<String?>(null) }
    var showEarlier by remember(issueId) { mutableStateOf(false) }
    var loadingOlder by remember(issueId) { mutableStateOf(false) }
    var commentDraft by remember(issueId) { mutableStateOf(TextFieldValue("")) }
    var mentionMenuOpen by remember(issueId) { mutableStateOf(false) }

    fun launchDetail(onError: (Throwable) -> Unit = { e -> localError = teamErrorText(e) }, block: suspend CoroutineScope.() -> Unit): Job =
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }

    val memberMap = members.associateBy { it.id }
    val agentMap = agents.associate { it.id to it.name }
    val memberNames = members.associate { it.id to it.displayName }
    val currentIssue = issue ?: store.issue(issueId)

    if (currentIssue == null) {
        Column(
            modifier = modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            if (isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
            EmptyState(
                title = stringResource(if (isLoading) R.string.team_ui_reading_issue else R.string.team_ui_issue_not_here),
                detail = stringResource(if (isLoading) R.string.team_ui_loading_issue_snapshot else R.string.team_ui_issue_missing_detail),
            )
            OutlinedButton(onClick = onRefresh, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.team_ui_reload_issue)) }
        }
        return
    }

    val issueEntity = currentIssue
    val pendingQuestions = questions.values
        .filter { it.issueId == issueId && it.isOpen && it.id !in closedQuestions }
        .sortedByDescending { it.createdAtEpochMs }
    val earlierQuestions = questions.values
        .filter { it.issueId == issueId && !it.isOpen }
        .sortedByDescending { it.createdAtEpochMs }
    val canReview = TeamHubStore.allowsReview(issueEntity, currentMember, inbox)
    val allowedActions = TeamIssueAction.entries.filter { TeamHubStore.allows(it, issueEntity, currentMember) }
    val orderedComments = comments.sortedBy { it.createdAtEpochMs }
    val mentionableMembers = members.filter { it.status == "active" && TeamPeopleRow.handleOf(it) != null }
    val assigneeAgent = if (issueEntity.assigneeType == TeamAssigneeType.AGENT) {
        issueEntity.assigneeAgentId?.let { agentId -> agents.firstOrNull { it.id == agentId } }
    } else null

    fun actionLabel(action: TeamIssueAction): String = when (action) {
        TeamIssueAction.SubmitForReview -> actionSubmitReviewLabel
        TeamIssueAction.Complete -> actionCompleteLabel
        TeamIssueAction.Retry -> actionRetryLabel
        TeamIssueAction.Cancel -> actionCancelIssueLabel
    }

    fun performAction(action: TeamIssueAction) {
        launchDetail {
            val ok = store.perform(action, issueEntity.id)
            if (ok) {
                store.refreshInbox()
                store.loadIssue(issueEntity.id)
                localInfo = context.getString(R.string.team_ui_action_succeeded_format, actionLabel(action))
            }
        }
    }

    val assigneeDisplayText = teamAssigneeDisplay(
        issueEntity,
        { id -> memberMap[id]?.label ?: memberNames[id] },
        { id -> agentMap[id] },
        unassignedText,
        anAgentText,
    )

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "detail-header") {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(issueEntity.reference, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TeamStatusBadge(issueEntity.statusLabel, issueEntity.statusKind)
                        if (isLoading) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            TeamUiLogic.relativeTime(issueEntity.updatedAtEpochMs),
                            modifier = Modifier.weight(1f),
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(issueEntity.title, style = MaterialTheme.typography.headlineSmall)
                    if (issueEntity.description.isNotBlank()) {
                        MarkdownText(markdown = issueEntity.description, modifier = Modifier.fillMaxWidth())
                    }
                    HorizontalDivider()
                    Text(
                        stringResource(R.string.team_ui_assignee_format, assigneeDisplayText),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.team_ui_reviewer_format, issueEntity.reviewerMemberId?.let { memberMap[it]?.label ?: memberNames[it] } ?: nobodyText),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.team_ui_created_by_format, memberMap[issueEntity.creatorMemberId]?.label ?: aTeammateLowerText, TeamUiLogic.relativeTime(issueEntity.createdAtEpochMs)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item(key = "detail-error-top") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                (localError ?: errorMessage)?.let { message ->
                    TeamBanner(message, error = true, onDismiss = {
                        localError = null
                        store.clearError()
                    })
                }
                localInfo?.let { info -> TeamBanner(info, error = false, onDismiss = { localInfo = null }) }
            }
        }

        item(key = "detail-execution") {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.team_ui_execution), style = MaterialTheme.typography.titleMedium)
                    when {
                        assigneeAgent != null && !assigneeAgent.isHostOnline -> Text(
                            stringResource(R.string.team_ui_agent_host_offline_detail),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        assigneeAgent != null -> Text(
                            stringResource(R.string.team_ui_agent_host_online_format, assigneeAgent.hostId),
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        issueEntity.executingHostId != null -> Text(
                            stringResource(R.string.team_ui_execution_host_format, issueEntity.executingHostId),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        issueEntity.assigneeType == TeamAssigneeType.MEMBER -> Text(
                            stringResource(R.string.team_ui_assigned_person_no_host),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> Text(
                            stringResource(R.string.team_ui_waiting_for_host_or_assignee),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!issueEntity.executionSummary.isNullOrBlank()) {
                        Text(stringResource(R.string.team_ui_host_report), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        MarkdownText(markdown = issueEntity.executionSummary.orEmpty(), modifier = Modifier.fillMaxWidth())
                    }
                    if (sessionId != null && sessionId.isNotBlank()) {
                        Button(
                            onClick = { onOpenDeepLink("whale://session/" + Uri.encode(sessionId)) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.team_ui_open_run_session)) }
                    }
                    if (customDeepLink != null && customDeepLink.isNotBlank()) {
                        OutlinedButton(
                            onClick = { onOpenDeepLink(customDeepLink) },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.team_ui_open_linked_route)) }
                    }
                }
            }
        }

        if (!issueEntity.failureError.isNullOrBlank()) {
            item(key = "detail-failure") { TeamBanner(issueEntity.failureError.orEmpty(), error = true) }
        }
        if (!issueEntity.reworkInstructions.isNullOrBlank()) {
            item(key = "detail-rework") {
                SectionCard {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(R.string.team_ui_rework_instructions), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                        MarkdownText(markdown = issueEntity.reworkInstructions.orEmpty(), modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        if (canReview) {
            item(key = "detail-review") {
                SectionCard {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.team_ui_review), style = MaterialTheme.typography.titleMedium)
                        Button(
                            enabled = !isWriting,
                            onClick = {
                                launchDetail {
                                    when (store.approve(issueEntity.id)) {
                                        TeamHubReviewOutcome.Accepted -> localInfo = context.getString(R.string.team_ui_review_approved_notice)
                                        TeamHubReviewOutcome.AlreadyMoved -> localInfo = context.getString(R.string.team_ui_review_already_moved_notice)
                                        TeamHubReviewOutcome.Failed -> Unit
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.team_ui_approve)) }
                        OutlinedButton(
                            enabled = !isWriting,
                            onClick = { showReject = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text(stringResource(R.string.team_ui_send_back_with_instructions)) }
                    }
                }
            }
        }

        if (allowedActions.isNotEmpty()) {
            item(key = "detail-actions") {
                SectionCard {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.team_ui_issue_actions), style = MaterialTheme.typography.titleMedium)
                        allowedActions.forEach { action ->
                            val isCancel = action == TeamIssueAction.Cancel
                            if (isCancel) {
                                OutlinedButton(
                                    enabled = !isWriting,
                                    onClick = { confirmCancel = true },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(actionLabel(action), color = MaterialTheme.colorScheme.error) }
                            } else {
                                Button(
                                    enabled = !isWriting,
                                    onClick = { performAction(action) },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text(actionLabel(action)) }
                            }
                        }
                        if (isWriting) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
            }
        }

        if (pendingQuestions.isNotEmpty()) {
            item(key = "header-pending-q") { TeamSectionLabel(stringResource(R.string.team_ui_waiting_answer_count_format, pendingQuestions.size)) }
            items(pendingQuestions, key = { "detail-pq-" + it.id }) { question ->
                TeamQuestionCard(
                    question = question,
                    store = store,
                    isWriting = isWriting,
                    questionNotice = questionNotice,
                    highlighted = question.id == highlightedQuestionId,
                )
            }
        }

        if (earlierQuestions.isNotEmpty()) {
            item(key = "earlier-q-toggle") {
                OutlinedButton(onClick = { showEarlier = !showEarlier }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (showEarlier) R.string.team_ui_hide_earlier_questions_format else R.string.team_ui_show_earlier_questions_format, earlierQuestions.size))
                }
            }
            if (showEarlier) {
                items(earlierQuestions, key = { "detail-eq-" + it.id }) { question ->
                    SectionCard {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                StatusPill(teamQuestionStatusLabelText(question.statusKind, question.status), MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(
                                    TeamUiLogic.formatEpochMillis(question.answeredAtEpochMs) ?: TeamUiLogic.relativeTime(question.createdAtEpochMs),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(question.text, style = MaterialTheme.typography.titleSmall)
                            val answer = question.answer
                            if (answer != null) {
                                if (answer.selected.isNotEmpty()) Text(stringResource(R.string.team_ui_selected_answer_format, answer.selected.joinToString(" · ")))
                                if (!answer.custom.isNullOrBlank()) Text(stringResource(R.string.team_ui_answer_format, answer.custom.orEmpty()))
                            } else {
                                Text(stringResource(R.string.team_ui_no_recorded_answer), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            question.firstResponderMemberId?.let { responder ->
                                Text(stringResource(R.string.team_ui_first_responder_format, memberMap[responder]?.displayName ?: aTeammateText), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }

        item(key = "comments-header") {
            Text(stringResource(R.string.team_ui_comments_count_format, orderedComments.size), style = MaterialTheme.typography.titleMedium)
        }
        if (orderedComments.isEmpty()) {
            item(key = "comments-empty") {
                Text(stringResource(R.string.team_ui_no_comments_yet), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(orderedComments, key = { "comment-" + it.id }) { comment ->
            val author = if (comment.authorType == "agent") {
                agentMap[comment.authorAgentId] ?: anAgentText
            } else {
                memberMap[comment.authorMemberId]?.displayName ?: aTeammateText
            }
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(author, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        if (comment.authorType == "agent") StatusPill(stringResource(R.string.team_ui_agent_badge), MaterialTheme.colorScheme.primary)
                        Text(
                            TeamUiLogic.relativeTime(comment.createdAtEpochMs),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    MarkdownText(markdown = comment.content, modifier = Modifier.fillMaxWidth())
                }
            }
        }

        item(key = "comment-composer") {
            SectionCard {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.team_ui_add_comment), style = MaterialTheme.typography.titleSmall)
                    OutlinedTextField(
                        value = commentDraft,
                        onValueChange = { commentDraft = it },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.team_ui_write_reply_placeholder)) },
                        minLines = 2,
                        maxLines = 6,
                        enabled = !isWriting,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box {
                            OutlinedButton(
                                enabled = !isWriting,
                                onClick = { mentionMenuOpen = true },
                            ) { Text(stringResource(R.string.team_ui_mention)) }
                            DropdownMenu(
                                expanded = mentionMenuOpen,
                                onDismissRequest = { mentionMenuOpen = false },
                            ) {
                                if (mentionableMembers.isEmpty()) {
                                    Text(stringResource(R.string.team_ui_no_teammate_handles), modifier = Modifier.padding(16.dp))
                                }
                                mentionableMembers.forEach { member ->
                                    DropdownMenuItem(
                                        text = { Text(member.label) },
                                        onClick = {
                                            val handle = TeamPeopleRow.handleOf(member)
                                            if (handle != null) {
                                                val edit = TeamUiLogic.insertMention(
                                                    commentDraft.text,
                                                    commentDraft.selection.start,
                                                    commentDraft.selection.end,
                                                    handle,
                                                )
                                                commentDraft = TextFieldValue(edit.text, selection = TextRange(edit.cursor))
                                            }
                                            mentionMenuOpen = false
                                        },
                                    )
                                }
                            }
                        }
                        Button(
                            enabled = commentDraft.text.trim().isNotEmpty() && !isWriting,
                            onClick = {
                                val text = commentDraft.text.trim()
                                launchDetail {
                                    if (store.postComment(issueEntity.id, text)) {
                                        commentDraft = TextFieldValue("")
                                    }
                                }
                            },
                        ) {
                            if (isWriting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Text(stringResource(R.string.team_ui_post))
                        }
                    }
                }
            }
        }

        if (activity.isNotEmpty()) {
            item(key = "activity-header") { Text(stringResource(R.string.team_ui_activity_count_format, activity.size), style = MaterialTheme.typography.titleMedium) }
            items(activity, key = { "activity-" + it.id }) { entry ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            TeamUiLogic.activitySentence(entry, memberNames, agentMap),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (entry.activityType !in KNOWN_ACTIVITY_TYPES && entry.payload.toString() != "{}") {
                            Text(
                                entry.payload.toString().take(180),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    Text(
                        TeamUiLogic.relativeTime(entry.createdAtEpochMs),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                HorizontalDivider()
            }
        }

        if (hasMoreActivity) {
            item(key = "activity-more") {
                OutlinedButton(
                    enabled = !loadingOlder && !isLoading,
                    onClick = {
                        if (loadingOlder) return@OutlinedButton
                        loadingOlder = true
                        launchDetail(onError = { e ->
                            localError = teamErrorText(e)
                            loadingOlder = false
                        }) {
                            try { store.loadMoreActivity(issueEntity.id) } finally { loadingOlder = false }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(if (loadingOlder) R.string.team_ui_loading else R.string.team_ui_load_older_activity)) }
            }
        }
    }

    if (showReject) {
        AlertDialog(
            onDismissRequest = { if (!isWriting) showReject = false },
            title = { Text(stringResource(R.string.team_ui_send_back_with_instructions)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.team_ui_reject_explain_hint), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = rejectInstructions,
                        onValueChange = { rejectInstructions = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.team_ui_rework_instructions)) },
                        minLines = 3,
                        maxLines = 10,
                        enabled = !isWriting,
                    )
                    if (isWriting) LinearProgressIndicator(Modifier.fillMaxWidth())
                    errorMessage?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                Button(
                    enabled = rejectInstructions.trim().isNotEmpty() && !isWriting,
                    onClick = {
                        val text = rejectInstructions.trim()
                        launchDetail {
                            val outcome = store.reject(issueEntity.id, text)
                            if (outcome.isSettled) {
                                showReject = false
                                rejectInstructions = ""
                                localInfo = if (outcome == TeamHubReviewOutcome.AlreadyMoved) {
                                    context.getString(R.string.team_ui_review_already_moved_notice)
                                } else {
                                    localInfo = context.getString(R.string.team_ui_sent_back_rework_notice)
                                }
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) { Text(stringResource(R.string.team_ui_send_back)) }
            },
            dismissButton = { TextButton(enabled = !isWriting, onClick = { showReject = false }) { Text(stringResource(R.string.team_ui_cancel)) } },
        )
    }

    if (confirmCancel) {
        AlertDialog(
            onDismissRequest = { confirmCancel = false },
            title = { Text(stringResource(R.string.team_ui_cancel_issue_title)) },
            text = { Text(stringResource(R.string.team_ui_cancel_issue_message_format, issueEntity.reference)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmCancel = false
                        performAction(TeamIssueAction.Cancel)
                    },
                ) { Text(stringResource(R.string.team_ui_action_cancel_issue), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmCancel = false }) { Text(stringResource(R.string.team_ui_keep_issue)) } },
        )
    }
}

private val KNOWN_ACTIVITY_TYPES = setOf(
    "issue.assigned", "issue.waiting_host", "issue.claimed", "issue.host_offline",
    "issue.settled_in_review", "issue.submitted_for_review", "issue.approved", "issue.rework_requested",
    "issue.completed", "issue.canceled", "issue.failed", "issue.retried", "comment.created",
    "question.created", "question.answered", "question.expired", "question.withdrawn", "comment.mentioned",
)
