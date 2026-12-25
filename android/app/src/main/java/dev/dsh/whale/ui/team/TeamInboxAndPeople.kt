package dev.dsh.whale.ui.team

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.account.AccountUser
import dev.dsh.whale.team.TeamHubAgent
import dev.dsh.whale.team.TeamInbox
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import dev.dsh.whale.team.TeamMember
import dev.dsh.whale.team.TeamPeopleRow
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill

internal enum class TeamLens {
    INBOX,
    ISSUES,
    PEOPLE,
}

@Composable
internal fun TeamLensTabs(
    selected: TeamLens,
    onSelect: (TeamLens) -> Unit,
    modifier: Modifier = Modifier,
) {
    TabRow(selectedTabIndex = selected.ordinal, modifier = modifier) {
        Tab(selected = selected == TeamLens.INBOX, onClick = { onSelect(TeamLens.INBOX) }, text = { Text(stringResource(R.string.team_ui_tab_inbox)) })
        Tab(selected = selected == TeamLens.ISSUES, onClick = { onSelect(TeamLens.ISSUES) }, text = { Text(stringResource(R.string.team_ui_tab_issues)) })
        Tab(selected = selected == TeamLens.PEOPLE, onClick = { onSelect(TeamLens.PEOPLE) }, text = { Text(stringResource(R.string.team_ui_tab_people)) })
    }
}

@Composable
internal fun TeamInboxPane(
    inbox: TeamInbox,
    issues: List<TeamIssue>,
    closedQuestions: Set<String>,
    members: List<TeamMember>,
    accountUser: AccountUser?,
    currentMember: TeamMember?,
    isLoading: Boolean,
    onOpenIssue: (String) -> Unit,
    onOpenQuestion: (String, String) -> Unit,
    onMarkMentionRead: (String) -> Unit,
    onOpenInvite: () -> Unit,
    onSeeAllPeople: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val issueMap = (issues + inbox.assigned + inbox.review).associateBy { it.id }
    val memberMap = members.associateBy { it.id }
    val people = TeamPeopleRow.rows(members, accountUser)
        .map { it.copy(isMe = it.isMe || it.id == currentMember?.id) }
    val openQuestions = inbox.questions.filter { it.isOpen && it.id !in closedQuestions }
    val anAgentText = stringResource(R.string.team_ui_an_agent)
    val aTeammateText = stringResource(R.string.team_ui_a_teammate)
    val unassignedText = stringResource(R.string.team_ui_unassigned)

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (isLoading && inbox.isEmpty) {
            item(key = "inbox-loading") {
                SectionCard {
                    Row(
                        Modifier.fillMaxWidth().padding(18.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                        Column {
                            Text(stringResource(R.string.team_ui_reading_your_team), style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.team_ui_hub_no_answer_yet), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        } else if (inbox.isEmpty && openQuestions.isEmpty()) {
            item(key = "inbox-empty") {
                EmptyState(
                    title = stringResource(R.string.team_ui_nothing_needs_you),
                    detail = stringResource(R.string.team_ui_inbox_empty_detail),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (inbox.review.isNotEmpty()) {
            item(key = "header-review") { TeamSectionLabel(stringResource(R.string.team_ui_needs_review_count_format, inbox.review.size)) }
            items(inbox.review, key = { "review-" + it.id }) { issue ->
                TeamIssueCardRow(
                    issue = issue,
                    assigneeText = teamAssigneeDisplay(issue, { id -> memberMap[id]?.displayName }, { _ -> null }, unassignedText, anAgentText),
                    onClick = { onOpenIssue(issue.id) },
                )
            }
        }

        if (openQuestions.isNotEmpty()) {
            item(key = "header-questions") { TeamSectionLabel(stringResource(R.string.team_ui_questions_for_you_count_format, openQuestions.size)) }
            items(openQuestions, key = { "inbox-q-" + it.id }) { question ->
                val linked = issueMap[question.issueId]
                Surface(
                    onClick = { onOpenQuestion(question.issueId, question.id) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatusPill(stringResource(if (question.multiSelect) R.string.team_ui_multi_select else R.string.team_ui_question), MaterialTheme.colorScheme.primary)
                            Text(
                                if (linked != null) "${linked.reference} ${linked.title}" else stringResource(R.string.team_ui_team_issue_fallback),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(question.text, style = MaterialTheme.typography.titleSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (question.options.isEmpty()) stringResource(R.string.team_ui_time_write_answer_format, TeamUiLogic.relativeTime(question.createdAtEpochMs)) else stringResource(R.string.team_ui_time_option_count_format, TeamUiLogic.relativeTime(question.createdAtEpochMs), question.options.size),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (inbox.mentions.isNotEmpty()) {
            item(key = "header-mentions") { TeamSectionLabel(stringResource(R.string.team_ui_mentions_count_format, inbox.mentions.size)) }
            items(inbox.mentions, key = { "mention-" + it.id }) { mention ->
                val issue = issueMap[mention.issueId]
                val author = memberMap[mention.comment.authorMemberId]?.displayName
                    ?: if (mention.comment.authorType == "agent") anAgentText else aTeammateText
                val refText = if (issue != null) stringResource(R.string.team_ui_on_reference_format, issue.reference) else null
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            listOfNotNull(author, refText).joinToString(" "),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            mention.comment.content,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                TeamUiLogic.relativeTime(mention.comment.createdAtEpochMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            TextButton(
                                onClick = {
                                    onMarkMentionRead(mention.comment.id)
                                    onOpenIssue(mention.issueId)
                                },
                            ) { Text(stringResource(R.string.team_ui_open)) }
                            TextButton(onClick = { onMarkMentionRead(mention.comment.id) }) { Text(stringResource(R.string.team_ui_mark_read)) }
                        }
                    }
                }
            }
        }

        if (inbox.assigned.isNotEmpty()) {
            item(key = "header-assigned") { TeamSectionLabel(stringResource(R.string.team_ui_assigned_to_you_count_format, inbox.assigned.size)) }
            items(inbox.assigned, key = { "assigned-" + it.id }) { issue ->
                TeamIssueCardRow(
                    issue = issue,
                    assigneeText = teamAssigneeDisplay(issue, { id -> memberMap[id]?.displayName }, { _ -> null }, unassignedText, anAgentText),
                    onClick = { onOpenIssue(issue.id) },
                )
            }
        }

        val recent = issues.distinctBy { it.id }.sortedByDescending { it.updatedAtEpochMs }.take(6)
        if (recent.isNotEmpty()) {
            item(key = "header-recent") { TeamSectionLabel(stringResource(R.string.team_ui_recent_activity)) }
            items(recent, key = { "recent-" + it.id }) { issue ->
                TeamIssueCardRow(
                    issue = issue,
                    assigneeText = teamAssigneeDisplay(issue, { id -> memberMap[id]?.displayName }, { _ -> null }, unassignedText, anAgentText),
                    onClick = { onOpenIssue(issue.id) },
                )
            }
        }

        if (members.isNotEmpty()) {
            item(key = "header-inbox-people") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TeamSectionLabel(stringResource(R.string.team_ui_people_count_format, members.size), modifier = Modifier.weight(1f))
                    TextButton(onClick = onSeeAllPeople) { Text(stringResource(R.string.team_ui_see_all)) }
                    if (currentMember?.role == "admin") {
                        OutlinedButton(onClick = onOpenInvite) { Text(stringResource(R.string.team_ui_invite)) }
                    }
                }
            }
            val preview = people.take(6)
            items(preview, key = { "inbox-person-" + it.id }) { row ->
                val raw = memberMap[row.id]
                SectionCard {
                    Box(Modifier.padding(12.dp)) {
                        TeamMemberRowContent(
                            name = row.name,
                            handle = row.handle,
                            role = row.role,
                            isMe = row.isMe,
                            status = raw?.status ?: "active",
                        )
                    }
                }
            }
            TeamPeopleRow.unboundAccountNotice(members, accountUser)?.let { notice ->
                item(key = "unbound-notice") {
                    Text(localizedTeamText(notice) ?: notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

@Composable
internal fun TeamIssuesPane(
    issues: List<TeamIssue>,
    members: List<TeamMember>,
    agents: List<TeamHubAgent>,
    currentMemberId: String?,
    isLoading: Boolean,
    statusFilter: TeamIssueStatus?,
    onlyMine: Boolean,
    onFilterChange: (TeamIssueStatus?, Boolean) -> Unit,
    onOpenIssue: (String) -> Unit,
    onCreateIssue: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val memberNames = members.associate { it.id to it.displayName }
    val agentNames = agents.associate { it.id to it.name }
    val unassignedText = stringResource(R.string.team_ui_unassigned)
    val anAgentText = stringResource(R.string.team_ui_an_agent)
    val filtered = TeamUiLogic.filterIssues(
        issues,
        statusFilter,
        if (onlyMine) currentMemberId else null,
    ).sortedByDescending { it.issueNumber }

    Column(modifier = modifier.fillMaxSize()) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "filter-all") {
                FilterChip(
                    selected = statusFilter == null && !onlyMine,
                    onClick = { onFilterChange(null, false) },
                    label = { Text(stringResource(R.string.team_ui_filter_all)) },
                )
            }
            item(key = "filter-mine") {
                FilterChip(
                    selected = onlyMine,
                    enabled = currentMemberId != null,
                    onClick = { onFilterChange(statusFilter, !onlyMine) },
                    label = { Text(stringResource(R.string.team_ui_assigned_to_me)) },
                )
            }
            items(TeamIssueStatus.entries, key = { "filter-" + it.wire }) { status ->
                FilterChip(
                    selected = statusFilter == status,
                    onClick = { onFilterChange(if (statusFilter == status) null else status, onlyMine) },
                    label = { Text(teamStatusLabelText(status, status.label)) },
                )
            }
        }
        if (isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())

        if (filtered.isEmpty()) {
            EmptyState(
                title = stringResource(if (isLoading) R.string.team_ui_loading_issues else R.string.team_ui_no_issues_match),
                detail = stringResource(if (isLoading) R.string.team_ui_loading_issues_detail else R.string.team_ui_change_filter_detail),
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filtered, key = { "issue-" + it.id }) { issue ->
                    TeamIssueCardRow(
                        issue = issue,
                        assigneeText = teamAssigneeDisplay(issue, { id -> memberNames[id] }, { id -> agentNames[id] }, unassignedText, anAgentText),
                        onClick = { onOpenIssue(issue.id) },
                    )
                }
                item(key = "new-issue-bottom") {
                    OutlinedButton(onClick = onCreateIssue, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.team_ui_new_issue)) }
                }
            }
        }
    }
}

@Composable
internal fun TeamPeoplePane(
    members: List<TeamMember>,
    agents: List<TeamHubAgent>,
    accountUser: AccountUser?,
    currentMember: TeamMember?,
    isLoading: Boolean,
    onInvite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val memberMap = members.associateBy { it.id }
    val rows = TeamPeopleRow.rows(members, accountUser)
        .map { it.copy(isMe = it.isMe || it.id == currentMember?.id) }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "people-header") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.team_ui_people_count_format, members.size), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (isLoading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                if (currentMember?.role == "admin") {
                    Button(onClick = onInvite) { Text(stringResource(R.string.team_ui_invite)) }
                }
            }
        }
        TeamPeopleRow.unboundAccountNotice(members, accountUser)?.let { notice ->
            item(key = "people-binding") {
                TeamBanner(notice, error = true)
            }
        }
        if (!isLoading && members.isEmpty()) {
            item(key = "people-empty") {
                Text(stringResource(R.string.team_ui_hub_no_members), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        items(rows, key = { "person-" + it.id }) { row ->
            val raw = memberMap[row.id]
            SectionCard {
                Column(Modifier.padding(14.dp)) {
                    TeamMemberRowContent(
                        name = row.name,
                        handle = row.handle,
                        role = row.role,
                        isMe = row.isMe,
                        status = raw?.status ?: "active",
                    )
                }
            }
        }

        item(key = "agents-header") {
            Text(stringResource(R.string.team_ui_agents_hosts_count_format, agents.size), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 8.dp))
        }
        if (!isLoading && agents.isEmpty()) {
            item(key = "agents-empty") {
                Text(
                    stringResource(R.string.team_ui_agents_empty_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(agents, key = { "agent-" + it.id }) { agent ->
            SectionCard {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(agent.name, style = MaterialTheme.typography.titleSmall)
                            Text(stringResource(R.string.team_ui_host_id_format, agent.hostId), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        StatusPill(
                            stringResource(if (agent.isHostOnline) R.string.team_ui_host_online else R.string.team_ui_host_offline),
                            if (agent.isHostOnline) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                    val owner = memberMap[agent.ownerMemberId]?.displayName
                    if (owner != null) Text(stringResource(R.string.team_ui_owner_format, owner), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun TeamSectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = modifier)
}
