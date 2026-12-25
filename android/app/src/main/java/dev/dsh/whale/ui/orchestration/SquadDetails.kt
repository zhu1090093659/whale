@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.orchestration

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.orchestration.AgentDirectoryStore
import dev.dsh.whale.orchestration.BoardRules
import dev.dsh.whale.orchestration.Squad
import dev.dsh.whale.orchestration.SquadMember
import dev.dsh.whale.orchestration.SquadRun
import dev.dsh.whale.orchestration.SquadRunKind
import dev.dsh.whale.orchestration.SquadsStore
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.SectionCard
import dev.dsh.whale.ui.components.StatusPill
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun SquadRunCard(
    run: SquadRun,
    squadName: String?,
    memberName: String?,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    onOpenDetail: (() -> Unit)? = null,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = onOpenDetail != null, onClick = { onOpenDetail?.invoke() }),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SquadStatusBadge(run.status)
                MetaBadge(
                    text = stringResource(if (run.kind == SquadRunKind.SQUAD) R.string.orch_squad_run_kind else R.string.orch_member_run_kind),
                    emphasized = run.kind == SquadRunKind.SQUAD,
                )
                if (!squadName.isNullOrBlank()) {
                    Text(
                        text = squadName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (!memberName.isNullOrBlank()) {
                    Text(
                        text = memberName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            val stamp = formatBoardStamp(run.createdAt)
            val relative = relativeBoardTime(run.createdAt)
            if (stamp != null || relative != null) {
                Text(
                    text = listOfNotNull(relative, stamp).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val sessionId = run.sessionId?.takeIf { it.isNotBlank() }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = sessionId ?: stringResource(R.string.orch_no_session_named),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onOpenDetail != null) {
                    TextButton(onClick = onOpenDetail) { Text(stringResource(R.string.orch_details)) }
                }
            }
            if (sessionId != null) {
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
            run.failure?.takeIf { it.isNotBlank() }?.let { failure ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                ) {
                    SelectionContainer {
                        Text(
                            text = failure,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SquadRunDetailSheet(
    run: SquadRun,
    squadTitle: String?,
    memberTitle: String?,
    onOpenSession: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenSquad: ((String) -> Unit)? = null,
    onOpenMember: ((String) -> Unit)? = null,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SectionHeaderRow(title = stringResource(R.string.orch_run_detail))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SquadStatusBadge(run.status)
                StatusPill(run.status.word, squadStatusColor(run.status))
            }
            SectionCard {
                Column(Modifier.padding(14.dp)) {
                    KeyValueRow(stringResource(R.string.orch_run_id), run.id, monospaceValue = true)
                    KeyValueRow(stringResource(R.string.orch_kind), run.kind.word)
                    if (!squadTitle.isNullOrBlank()) KeyValueRow(stringResource(R.string.orch_squad), squadTitle)
                    KeyValueRow(stringResource(R.string.orch_squad_id), run.squadId, monospaceValue = true)
                    memberTitle?.let { KeyValueRow(stringResource(R.string.orch_member), it) }
                    run.memberId?.let { KeyValueRow(stringResource(R.string.orch_member_id), it, monospaceValue = true) }
                    KeyValueRow(stringResource(R.string.orch_status), run.status.word)
                    KeyValueRow(stringResource(R.string.orch_created), formatBoardStamp(run.createdAt) ?: run.createdAt.toString())
                    run.sessionId?.let { KeyValueRow(stringResource(R.string.orch_session_id), it, monospaceValue = true) }
                }
            }
            run.failure?.takeIf { it.isNotBlank() }?.let { failure ->
                HostErrorBanner(text = failure)
            }
            run.sessionId?.takeIf { it.isNotBlank() }?.let { sid ->
                Button(
                    onClick = {
                        onDismiss()
                        onOpenSession(sid)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.orch_open_session))
                }
            }
            val openSquad = onOpenSquad
            if (openSquad != null) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        openSquad(run.squadId)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.orch_open_squad))
                }
            }
            val openMember = onOpenMember
            val memberIdValue = run.memberId
            if (openMember != null && run.kind == SquadRunKind.MEMBER && !memberIdValue.isNullOrBlank()) {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        openMember(run.squadId, memberIdValue)
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.orch_open_member))
                }
            }
        }
    }
}

@Composable
internal fun MemberRunForm(
    squadsStore: SquadsStore,
    squadId: String,
    member: SquadMember,
    onOpenSession: (String) -> Unit,
    modifier: Modifier = Modifier,
    onStarted: (() -> Unit)? = null,
) {
    val state by squadsStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    var firstMessage by remember(squadId, member.id) { mutableStateOf("") }
    var report by remember(squadId, member.id) { mutableStateOf<String?>(null) }
    var reportCode by remember(squadId, member.id) { mutableStateOf<String?>(null) }
    var startedRun by remember(squadId, member.id) { mutableStateOf<SquadRun?>(null) }
    val isRunning = state.runningMemberId == member.id

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (!squadsStore.isCapable) {
            NoticeCard(stringResource(R.string.orch_no_squads_capability_notice))
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            member.preset?.let { KeyValueRow(stringResource(R.string.orch_preset), it, monospaceValue = true) }
            member.permission?.let { KeyValueRow(stringResource(R.string.orch_permission), BoardRules.permissionName(it)) }
            member.model?.let { KeyValueRow(stringResource(R.string.orch_model), it, monospaceValue = true) }
            member.reasoningEffort?.let { KeyValueRow(stringResource(R.string.orch_thinking), it, monospaceValue = true) }
            if (member.preset == null && member.permission == null &&
                member.model == null && member.reasoningEffort == null
            ) {
                Text(
                    text = stringResource(R.string.orch_member_no_targets),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedTextField(
            value = firstMessage,
            onValueChange = { firstMessage = it },
            modifier = Modifier.fillMaxWidth(),
            enabled = !state.hasRunInFlight,
            minLines = 2,
            maxLines = 8,
            label = { Text(stringResource(R.string.orch_first_message_optional)) },
            placeholder = { Text(stringResource(R.string.orch_first_message_hint)) },
            supportingText = {
                Text(stringResource(R.string.orch_first_message_support))
            },
        )
        if (report != null) {
            HostErrorBanner(
                text = report!!,
                hostCode = reportCode,
                onDismiss = {
                    report = null
                    reportCode = null
                },
            )
        }
        Button(
            onClick = {
                if (state.hasRunInFlight) return@Button
                scope.launch {
                    report = null
                    reportCode = null
                    try {
                        val outcome = squadsStore.runMember(squadId, member.id, firstMessage)
                        val failure = outcome.failure
                        if (failure == null) {
                            firstMessage = ""
                            startedRun = outcome.run ?: startedRun
                            onStarted?.invoke()
                        } else {
                            report = failure
                            reportCode = outcome.bridgeFailureOrNull?.code
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: Exception) {
                        report = error.message ?: error.javaClass.simpleName
                        reportCode = null
                    }
                }
            },
            enabled = !state.hasRunInFlight,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(
                imageVector = Icons.Default.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = if (isRunning) stringResource(R.string.orch_starting_member, member.title) else stringResource(R.string.orch_run_member_named, member.title),
                modifier = Modifier.padding(start = 6.dp),
            )
        }
        startedRun?.let { run ->
            NoticeCard(stringResource(R.string.orch_run_started_on_host, run.id.take(8), run.status.word))
            SquadRunCard(
                run = run,
                squadName = state.squad(squadId)?.title,
                memberName = member.title,
                onOpenSession = onOpenSession,
            )
        }
    }
}

@Composable
internal fun MemberRunSheet(
    squadsStore: SquadsStore,
    squadId: String,
    member: SquadMember,
    onOpenSession: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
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
            SectionHeaderRow(
                title = member.title,
                trailing = {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.orch_close)) }
                },
            )
            member.brief?.takeIf { it.isNotBlank() }?.let { brief ->
                MarkdownText(markdown = brief, modifier = Modifier.fillMaxWidth())
            }
            MemberRunForm(
                squadsStore = squadsStore,
                squadId = squadId,
                member = member,
                onOpenSession = onOpenSession,
            )
        }
    }
}

@Composable
internal fun SquadDetailContent(
    squadsStore: SquadsStore,
    agentDirectory: AgentDirectoryStore,
    squadId: String,
    onOpenSession: (String) -> Unit,
    onOpenMember: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
    closeShowsBackArrow: Boolean = true,
    showTopBar: Boolean = true,
    onOpenSquad: ((String) -> Unit)? = null,
) {
    val state by squadsStore.state.collectAsState()
    val agentState by agentDirectory.state.collectAsState()
    val scope = rememberCoroutineScope()
    val squad = state.squad(squadId)
    var goal by remember(squadId) { mutableStateOf("") }
    var runReport by remember(squadId) { mutableStateOf<String?>(null) }
    var runFailureCode by remember(squadId) { mutableStateOf<String?>(null) }
    var quickMemberRun by remember { mutableStateOf<SquadMember?>(null) }
    var selectedRun by remember { mutableStateOf<SquadRun?>(null) }
    var visibleRunCount by remember(squadId) { mutableIntStateOf(30) }

    if (squad == null) {
        Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                if (showTopBar) {
                    DetailTopBar(
                        title = stringResource(R.string.orch_squad),
                        onClose = onClose,
                        closeShowsBackArrow = closeShowsBackArrow,
                    )
                }
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.errorMessage?.let { error ->
                        HostErrorBanner(
                            text = error,
                            hostCode = state.lastHostFailure?.code,
                            onDismiss = { squadsStore.clearError() },
                        )
                    }
                    EmptyStateWithAction(
                        title = stringResource(if (state.loading) R.string.orch_reading_squads else R.string.orch_squad_gone),
                        detail = stringResource(R.string.orch_squad_gone_detail),
                        actionLabel = stringResource(R.string.orch_read_again),
                        onAction = {
                            scope.launch {
                                try {
                                    squadsStore.refresh()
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

    val runs = state.runsFor(squad.id)
    val storeError = state.errorMessage

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            if (showTopBar) {
                DetailTopBar(
                    title = squad.title,
                    onClose = onClose,
                    closeShowsBackArrow = closeShowsBackArrow,
                    actions = {
                        IconButton(
                            onClick = {
                                scope.launch {
                                    try {
                                        squadsStore.refresh()
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (_: Exception) {
                                        // Store publishes errorMessage.
                                    }
                                }
                            },
                            enabled = !state.loading,
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = stringResource(R.string.orch_refresh_squad))
                        }
                    },
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (storeError != null && storeError != runReport) {
                    HostErrorBanner(
                        text = storeError,
                        hostCode = state.lastHostFailure?.code,
                        onDismiss = { squadsStore.clearError() },
                    )
                }
                if (!squadsStore.isCapable || state.isUnavailable) {
                    NoticeCard(
                        text = if (!squadsStore.isCapable) {
                            stringResource(R.string.orch_no_squads_hello, state.availability.reasonOrNull ?: "squads.v1")
                        } else {
                            stringResource(R.string.orch_squad_domain_unavailable, state.availability.reasonOrNull ?: "unavailable")
                        },
                    )
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_about))
                        squad.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                            MarkdownText(markdown = summary, modifier = Modifier.fillMaxWidth())
                        }
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            MetaBadge(
                                if (squad.memberCount == 1) stringResource(R.string.orch_member_count_one) else stringResource(R.string.orch_member_count_other, squad.memberCount),
                                emphasized = true,
                            )
                            squad.leadPreset?.let { lead ->
                                val presetTitle = agentState.preset(lead)?.title
                                MetaBadge(stringResource(R.string.orch_lead_badge, presetTitle ?: lead))
                            }
                        }
                        squad.workspaceId?.let { KeyValueRow(stringResource(R.string.orch_workspace), it, monospaceValue = true) }
                        squad.order?.let { KeyValueRow(stringResource(R.string.orch_order), it.toString()) }
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_run_the_squad))
                        OutlinedTextField(
                            value = goal,
                            onValueChange = { goal = it },
                            modifier = Modifier.fillMaxWidth(),
                            enabled = !state.hasRunInFlight,
                            minLines = 1,
                            maxLines = 5,
                            label = { Text(stringResource(R.string.orch_goal_for_lead)) },
                        )
                        Button(
                            onClick = {
                                if (state.hasRunInFlight) return@Button
                                scope.launch {
                                    runReport = null
                                    runFailureCode = null
                                    try {
                                        val outcome = squadsStore.runSquad(squad.id, goal)
                                        val failure = outcome.failure
                                        if (failure == null) {
                                            goal = ""
                                        } else {
                                            runReport = failure
                                            runFailureCode = outcome.bridgeFailureOrNull?.code
                                        }
                                    } catch (cancel: CancellationException) {
                                        throw cancel
                                    } catch (error: Exception) {
                                        runReport = error.message ?: error.javaClass.simpleName
                                        runFailureCode = null
                                    }
                                }
                            },
                            enabled = !state.hasRunInFlight,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
                            Text(
                                text = stringResource(if (state.runningSquadId == squad.id) R.string.orch_starting_squad else R.string.orch_run_squad),
                                modifier = Modifier.padding(start = 8.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.orch_squad_goal_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (runReport != null) {
                            HostErrorBanner(
                                text = runReport!!,
                                hostCode = runFailureCode,
                                onDismiss = {
                                    runReport = null
                                    runFailureCode = null
                                },
                            )
                        }
                        state.lastRun?.takeIf { it.squadId == squad.id }?.let { lastRun ->
                            Text(
                                text = stringResource(R.string.orch_last_run_from_screen),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            SquadRunCard(
                                run = lastRun,
                                squadName = null,
                                memberName = lastRun.memberId?.let { mid -> squad.member(mid)?.title ?: mid },
                                onOpenSession = onOpenSession,
                                onOpenDetail = { selectedRun = lastRun },
                            )
                        }
                    }
                }

                Text(
                    text = stringResource(R.string.orch_members_count, squad.memberCount),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 4.dp),
                )
                if (squad.members.isEmpty()) {
                    Text(
                        text = stringResource(R.string.orch_squad_no_members),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    squad.members.forEach { member ->
                        SquadMemberSummaryCard(
                            member = member,
                            presetLabel = member.preset?.let { pid -> agentState.preset(pid)?.title },
                            runInFlight = state.hasRunInFlight,
                            onOpenMember = { onOpenMember(squad.id, member.id) },
                            onQuickRun = { quickMemberRun = member },
                        )
                    }
                }

                SectionHeaderRow(title = stringResource(R.string.orch_run_history_count, runs.size))
                if (runs.isEmpty()) {
                    Text(
                        text = stringResource(R.string.orch_no_squad_runs),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    runs.take(visibleRunCount).forEach { run ->
                        val memberName = run.memberId?.let { mid -> squad.member(mid)?.title ?: mid }
                        SquadRunCard(
                            run = run,
                            squadName = null,
                            memberName = memberName,
                            onOpenSession = onOpenSession,
                            onOpenDetail = { selectedRun = run },
                        )
                    }
                    if (runs.size > visibleRunCount) {
                        OutlinedButton(
                            onClick = { visibleRunCount += 50 },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.orch_show_more_runs_count, runs.size - visibleRunCount))
                        }
                    }
                }
                Spacer(Modifier.padding(bottom = 16.dp))
            }
        }
    }

    quickMemberRun?.let { member ->
        MemberRunSheet(
            squadsStore = squadsStore,
            squadId = squad.id,
            member = member,
            onOpenSession = onOpenSession,
            onDismiss = { quickMemberRun = null },
        )
    }
    selectedRun?.let { run ->
        SquadRunDetailSheet(
            run = run,
            squadTitle = squad.title,
            memberTitle = run.memberId?.let { mid -> squad.member(mid)?.title },
            onOpenSession = onOpenSession,
            onDismiss = { selectedRun = null },
            onOpenSquad = onOpenSquad,
            onOpenMember = onOpenMember,
        )
    }
}

@Composable
private fun SquadMemberSummaryCard(
    member: SquadMember,
    presetLabel: String?,
    runInFlight: Boolean,
    onOpenMember: () -> Unit,
    onQuickRun: () -> Unit,
) {
    var briefExpanded by remember(member.id) { mutableStateOf(false) }
    SectionCard {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = member.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                member.preset?.let { pid -> KeyValueRow(stringResource(R.string.orch_preset), presetLabel?.let { "$it ($pid)" } ?: pid) }
                member.permission?.let { KeyValueRow(stringResource(R.string.orch_permission), BoardRules.permissionName(it)) }
                member.model?.let { KeyValueRow(stringResource(R.string.orch_model), it, monospaceValue = true) }
                member.reasoningEffort?.let { KeyValueRow(stringResource(R.string.orch_thinking), it) }
            }
            member.brief?.takeIf { it.isNotBlank() }?.let { brief ->
                Text(
                    text = if (briefExpanded || brief.length <= 160) brief else brief.take(157) + "…",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (brief.length > 160) {
                    TextButton(onClick = { briefExpanded = !briefExpanded }) {
                        Text(stringResource(if (briefExpanded) R.string.orch_show_less else R.string.orch_read_full_brief))
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onOpenMember,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.orch_member_details))
                }
                Button(
                    onClick = onQuickRun,
                    enabled = !runInFlight,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.orch_run_member))
                }
            }
        }
    }
}

@Composable
internal fun MemberDetailContent(
    squadsStore: SquadsStore,
    agentDirectory: AgentDirectoryStore,
    squadId: String,
    memberId: String,
    onOpenSession: (String) -> Unit,
    onOpenSquad: (String) -> Unit,
    modifier: Modifier = Modifier,
    onClose: (() -> Unit)? = null,
    closeShowsBackArrow: Boolean = true,
    showTopBar: Boolean = true,
) {
    val state by squadsStore.state.collectAsState()
    val agentState by agentDirectory.state.collectAsState()
    val scope = rememberCoroutineScope()
    val squad = state.squad(squadId)
    val member = state.member(squadId, memberId)
    var selectedRun by remember { mutableStateOf<SquadRun?>(null) }
    var visibleRunCount by remember(squadId, memberId) { mutableIntStateOf(30) }

    if (squad == null || member == null) {
        Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                if (showTopBar) {
                    DetailTopBar(
                        title = stringResource(R.string.orch_member),
                        onClose = onClose,
                        closeShowsBackArrow = closeShowsBackArrow,
                    )
                }
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    state.errorMessage?.let { error ->
                        HostErrorBanner(
                            text = error,
                            hostCode = state.lastHostFailure?.code,
                            onDismiss = { squadsStore.clearError() },
                        )
                    }
                    EmptyStateWithAction(
                        title = stringResource(if (state.loading) R.string.orch_reading_member else R.string.orch_member_gone),
                        detail = stringResource(R.string.orch_member_gone_detail),
                        actionLabel = stringResource(R.string.orch_reload_squads),
                        onAction = {
                            scope.launch {
                                try {
                                    squadsStore.refresh()
                                } catch (cancel: CancellationException) {
                                    throw cancel
                                } catch (_: Exception) {
                                    // Store publishes errorMessage.
                                }
                            }
                        },
                        secondaryLabel = if (squad != null) stringResource(R.string.orch_open_squad) else null,
                        onSecondary = if (squad != null) {
                            { onOpenSquad(squad.id) }
                        } else {
                            null
                        },
                    )
                }
            }
        }
        return
    }

    val memberRuns = state.runs
        .filter { it.squadId == squad.id && it.kind == SquadRunKind.MEMBER && it.memberId == member.id }
        .sortedByDescending { it.createdAt }
    val presetInfo = member.preset?.let { agentState.preset(it) }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize()) {
            if (showTopBar) {
                DetailTopBar(
                    title = member.title,
                    onClose = onClose,
                    closeShowsBackArrow = closeShowsBackArrow,
                )
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                state.errorMessage?.let { error ->
                    HostErrorBanner(
                        text = error,
                        hostCode = state.lastHostFailure?.code,
                        onDismiss = { squadsStore.clearError() },
                    )
                }
                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(
                            title = stringResource(R.string.orch_member_profile),
                            trailing = {
                                TextButton(onClick = { onOpenSquad(squad.id) }) {
                                    Text(stringResource(R.string.orch_open_squad))
                                }
                            },
                        )
                        Text(
                            text = stringResource(R.string.orch_squad_prefix, squad.title),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        KeyValueRow(stringResource(R.string.orch_member_id), member.id, monospaceValue = true)
                        member.preset?.let { pid ->
                            KeyValueRow(stringResource(R.string.orch_preset), pid, monospaceValue = true)
                            presetInfo?.let { preset ->
                                if (preset.title != pid) {
                                    Text(preset.title, style = MaterialTheme.typography.bodyMedium)
                                }
                                preset.description?.takeIf { it.isNotBlank() }?.let { desc ->
                                    Text(
                                        text = desc,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                preset.broken?.takeIf { it.isNotBlank() }?.let { broken ->
                                    Text(
                                        text = broken,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                        member.permission?.let { KeyValueRow(stringResource(R.string.orch_permission), BoardRules.permissionName(it)) }
                        member.model?.let { KeyValueRow(stringResource(R.string.orch_model), it, monospaceValue = true) }
                        member.reasoningEffort?.let { KeyValueRow(stringResource(R.string.orch_thinking), it) }
                        member.brief?.takeIf { it.isNotBlank() }?.let { brief ->
                            Spacer(Modifier.padding(top = 2.dp))
                            Text(stringResource(R.string.orch_brief), style = MaterialTheme.typography.labelLarge)
                            MarkdownText(markdown = brief, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                SectionCard {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        SectionHeaderRow(title = stringResource(R.string.orch_run_member))
                        MemberRunForm(
                            squadsStore = squadsStore,
                            squadId = squad.id,
                            member = member,
                            onOpenSession = onOpenSession,
                        )
                    }
                }

                SectionHeaderRow(title = stringResource(R.string.orch_member_runs_count, memberRuns.size))
                if (memberRuns.isEmpty()) {
                    Text(
                        text = stringResource(R.string.orch_no_member_runs, member.title),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    memberRuns.take(visibleRunCount).forEach { run ->
                        SquadRunCard(
                            run = run,
                            squadName = squad.title,
                            memberName = member.title,
                            onOpenSession = onOpenSession,
                            onOpenDetail = { selectedRun = run },
                        )
                    }
                    if (memberRuns.size > visibleRunCount) {
                        OutlinedButton(
                            onClick = { visibleRunCount += 50 },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.orch_show_more_runs))
                        }
                    }
                }
            }
        }
    }

    selectedRun?.let { run ->
        SquadRunDetailSheet(
            run = run,
            squadTitle = squad.title,
            memberTitle = member.title,
            onOpenSession = onOpenSession,
            onDismiss = { selectedRun = null },
            onOpenSquad = onOpenSquad,
            onOpenMember = null,
        )
    }
}
