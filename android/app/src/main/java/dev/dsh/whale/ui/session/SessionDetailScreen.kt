package dev.dsh.whale.ui.session

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.EarlierHistory
import dev.dsh.whale.session.model.InjectedContext
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.MentionGrammar
import dev.dsh.whale.session.model.TaskMessage
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.TranscriptRender
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.session.model.SessionForkEntry
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.model.SessionHeader
import dev.dsh.whale.session.model.SlashCommandItem
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.TopicThread
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.MenuDivider
import dev.dsh.whale.ui.components.QuietButton
import dev.dsh.whale.ui.components.StatusDot
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleMenu
import dev.dsh.whale.ui.components.WhaleMenuItem
import dev.dsh.whale.ui.components.WhaleTopBar
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class DetailSheet { PERMISSION, MODEL, JOBS, USAGE, THREADS, TOPIC_THREADS, TURNS, GLOBAL_SEARCH }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionDetailPane(
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    draft: String,
    onDraftChange: (String) -> Unit,
    contextMode: ContextBlockMode,
    onContextModeChange: (ContextBlockMode) -> Unit,
    onBack: (() -> Unit)?,
    onOpenSession: (String) -> Unit,
    onSessionReady: (String) -> Unit,
    onSendSucceeded: (String) -> Unit,
    onOpenPairing: () -> Unit,
    onOpenConnection: () -> Unit,
    requestedQuestionKey: String? = null,
    onConsumeRequestedQuestion: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var sending by remember(sessionId) { mutableStateOf(false) }
    var interrupting by remember(sessionId) { mutableStateOf(false) }
    var activeSheet by remember(sessionId) { mutableStateOf<DetailSheet?>(null) }
    var activeSessionOps by remember(sessionId) { mutableStateOf<SessionOpsTool?>(null) }
    var questionSheetKey by remember(sessionId) { mutableStateOf<String?>(null) }
    var autoOpenedQuestionKeys by remember(sessionId) { mutableStateOf<Set<String>>(emptySet()) }
    var showRename by remember(sessionId) { mutableStateOf(false) }
    var showArchive by remember(sessionId) { mutableStateOf(false) }
    var overflowMenu by remember(sessionId) { mutableStateOf(false) }
    var localNotice by remember(sessionId) { mutableStateOf<SessionNoticeMessage?>(null) }
    var jumpRowId by remember(sessionId) { mutableStateOf<String?>(null) }
    var jumpNonce by remember(sessionId) { mutableStateOf(0) }
    var textFieldValue by remember { mutableStateOf(TextFieldValue(draft, TextRange(draft.length))) }
    var draftSessionId by remember { mutableStateOf(sessionId) }
    var attachMenu by remember { mutableStateOf(false) }

    LaunchedEffect(sessionId) {
        if (draftSessionId != sessionId) {
            draftSessionId = sessionId
            val saved = sessionStore.loadDraft(sessionId)
            onDraftChange(saved)
            textFieldValue = TextFieldValue(saved, TextRange(saved.length))
        } else {
            val saved = sessionStore.loadDraft(sessionId)
            if (draft.isEmpty() && saved.isNotEmpty()) {
                onDraftChange(saved)
                textFieldValue = TextFieldValue(saved, TextRange(saved.length))
            }
        }
    }

    LaunchedEffect(draft) {
        if (textFieldValue.text != draft) {
            textFieldValue = TextFieldValue(draft, TextRange(draft.length))
        }
    }

    LaunchedEffect(sessionId, state.queueSupported) {
        if (state.queueSupported) sessionStore.refreshQueue(sessionId, quiet = true)
    }

    fun changeDraftValue(value: TextFieldValue) {
        textFieldValue = value
        onDraftChange(value.text)
        sessionStore.updateDraft(value.text, sessionId)
    }

    val openQuestions = remember(state.questions, state.hiddenQuestionKeys, sessionId) {
        state.questionsForSession(sessionId)
    }
    val hiddenQuestionsCount = remember(state.questions, state.hiddenQuestionKeys, sessionId) {
        state.questions.count { it.sessionID == sessionId && it.key in state.hiddenQuestionKeys }
    }
    val sessionApprovals = remember(state.approvals, sessionId) {
        state.approvalsForSession(sessionId).filter { !it.isSettled }
    }

    LaunchedEffect(sessionId) {
        sessionStore.openSession(sessionId)
        onSessionReady(sessionId)
        sessionStore.loadJobs(scope = JobScope.SESSION, sessionId = sessionId)
        sessionStore.loadUsageDetail(sessionId = sessionId)
    }

    LaunchedEffect(Unit) {
        while (true) {
            sessionStore.pruneExpiredApprovals()
            delay(15_000L)
        }
    }

    // Focus a deep-linked question (reopening it first if it was hidden on this phone).
    LaunchedEffect(requestedQuestionKey, state.focusedQuestionKey, state.questions, state.hiddenQuestionKeys, sessionId) {
        val focus = requestedQuestionKey ?: state.focusedQuestionKey ?: return@LaunchedEffect
        val candidates = state.questions.filter { it.sessionID == sessionId }
        val target = candidates.firstOrNull { it.key == focus || it.callID == focus }
        if (target != null) {
            if (target.key in state.hiddenQuestionKeys) {
                sessionStore.reopenHiddenQuestions(sessionId, target.callID)
            }
            activeSheet = null
            questionSheetKey = target.key
            sessionStore.clearFocusedQuestion()
            onConsumeRequestedQuestion()
        } else if (state.selectedSessionId == sessionId && candidates.isNotEmpty()) {
            sessionStore.clearFocusedQuestion()
            onConsumeRequestedQuestion()
            localNotice = SessionNoticeMessage(context.getString(R.string.session_question_no_longer_waiting), isError = false)
        }
    }

    // Consume Store-driven slash command completion into this page's draft.
    LaunchedEffect(state.pendingDraft) {
        val pendingLine = state.pendingDraft ?: return@LaunchedEffect
        sessionStore.consumePendingDraft()
        onDraftChange(applyPendingDraftLine(draft, pendingLine, state.commandsAvailable))
    }

    // Surface newly arriving question cards once each (unless another sheet is in front).
    LaunchedEffect(openQuestions.map { it.key }, activeSheet, questionSheetKey) {
        if (questionSheetKey != null || activeSheet != null) return@LaunchedEffect
        val next = openQuestions.firstOrNull { it.key !in autoOpenedQuestionKeys }
        if (next != null) {
            autoOpenedQuestionKeys = autoOpenedQuestionKeys + next.key
            questionSheetKey = next.key
        }
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            scope.launch { importPickedImages(context, uris, sessionStore, draft) }
        }
    }
    val pickFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            scope.launch { importPickedFiles(context, uris, sessionStore) }
        }
    }

    fun sendCurrentDraft() {
        if (sending) return
        sending = true
        val text = draft
        scope.launch {
            try {
                if (sessionStore.state.value.selectedSessionId != sessionId) {
                    sessionStore.openSession(sessionId)
                }
                val ok = sessionStore.send(text)
                if (ok) {
                    onDraftChange("")
                    textFieldValue = TextFieldValue("")
                    sessionStore.updateDraft("", sessionId)
                    onSendSucceeded(sessionId)
                }
            } finally {
                sending = false
            }
        }
    }

    val sessionRow = state.sessions.firstOrNull { it.id == sessionId }
    val hostTitle = state.titles[sessionId]?.takeIf { it.isNotBlank() } ?: sessionRow?.title
    val title = SessionHeader.name(hostTitle)
    val runWord = state.sessionRun().word(sessionId)
    val threads = remember(sessionId, state.selectedSessionId, state.threads, state.sessions, state.titles) {
        state.subagentRuns(sessionId)
    }
    LaunchedEffect(activeSheet, sessionId) {
        if (activeSheet == DetailSheet.THREADS) sessionStore.refreshSessions()
    }
    val isPinned = state.workspaces?.pinnedSessionIDs?.contains(sessionId) == true

    Column(modifier = modifier.fillMaxSize().background(WhaleTheme.colors.canvas).navigationBarsPadding().imePadding()) {
        val jobs = state.jobs.jobs
        WhaleTopBar(
            title = title,
            onBack = onBack,
            backDescription = stringResource(R.string.session_back_to_sessions),
            subtitle = {
                val workspace = sessionRow?.workspacePath?.let { Roster.workspaceShortName(it) }
                val word = when {
                    !state.isLive -> linkLabel(state)
                    runWord == "running a subagent" -> stringResource(R.string.session_running_a_subagent)
                    runWord != null -> stringResource(R.string.session_running)
                    else -> null
                }
                val hue = if (!state.isLive) linkColor(state) else WhaleTheme.colors.running
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (word != null) {
                        StatusDot(hue, size = 6.dp, live = runWord != null && state.isLive)
                        Text(word, style = MaterialTheme.typography.labelSmall, color = hue)
                    }
                    if (workspace != null) RowMetaText(workspace)
                }
            },
            actions = {
                // Shown only when there is something behind them; both also live in the menu.
                if (threads.isNotEmpty()) IconAction(WhaleIcons.Agent, stringResource(R.string.session_subagent_runs), { activeSheet = DetailSheet.THREADS }, flagged = threads.any { it.state == SubagentThread.State.RUNNING })
                if (jobs.isNotEmpty()) IconAction(WhaleIcons.Jobs, stringResource(R.string.session_background_jobs), { activeSheet = DetailSheet.JOBS }, flagged = jobs.any { it.status == JobStatus.Running })
                Box {
                    IconAction(WhaleIcons.More, stringResource(R.string.session_menu_cd), { overflowMenu = true })
                    WhaleMenu(expanded = overflowMenu, onDismissRequest = { overflowMenu = false }) {
                        WhaleMenuItem(stringResource(R.string.session_jump_to_turn), { overflowMenu = false; activeSheet = DetailSheet.TURNS }, icon = WhaleIcons.Turn)
                        if (state.searchSupported) WhaleMenuItem(stringResource(R.string.ops_search_all_sessions), { overflowMenu = false; activeSheet = DetailSheet.GLOBAL_SEARCH }, icon = WhaleIcons.Search)
                        if (state.queueSupported) WhaleMenuItem(stringResource(R.string.ops_host_queue), { overflowMenu = false; scope.launch { sessionStore.refreshQueue(sessionId) } }, icon = WhaleIcons.Queued)
                        WhaleMenuItem(stringResource(R.string.session_subagent_runs), { overflowMenu = false; activeSheet = DetailSheet.THREADS }, icon = WhaleIcons.Agent)
                        WhaleMenuItem(stringResource(R.string.session_background_jobs), { overflowMenu = false; activeSheet = DetailSheet.JOBS }, icon = WhaleIcons.Jobs)
                        WhaleMenuItem(stringResource(R.string.session_topic_threads), { overflowMenu = false; activeSheet = DetailSheet.TOPIC_THREADS }, icon = WhaleIcons.Thread)
                        WhaleMenuItem(
                            label = stringResource(R.string.session_context_blocks_label, contextBlockModeDisplayName(contextMode)),
                            icon = WhaleIcons.Context,
                            onClick = { onContextModeChange(ContextBlockMode.entries[(contextMode.ordinal + 1) % ContextBlockMode.entries.size]) },
                        )
                        SessionOpsToolbarMenuItems(capabilities = state.effectiveCapabilities, onSelect = { overflowMenu = false; activeSessionOps = it })
                        MenuDivider()
                        WhaleMenuItem(stringResource(R.string.session_rename), { overflowMenu = false; showRename = true }, icon = WhaleIcons.Edit)
                        WhaleMenuItem(
                            label = stringResource(if (isPinned) R.string.session_unpin else R.string.session_pin),
                            icon = if (isPinned) WhaleIcons.Unpin else WhaleIcons.Pin,
                            onClick = {
                                overflowMenu = false
                                scope.launch {
                                    val outcome = if (isPinned) sessionStore.unpinSession(sessionId) else sessionStore.pinSession(sessionId)
                                    outcome.report?.let { localNotice = SessionNoticeMessage(it, isError = true) }
                                }
                            },
                        )
                        WhaleMenuItem(
                            label = stringResource(R.string.session_fork_session),
                            icon = WhaleIcons.Fork,
                            onClick = {
                                overflowMenu = false
                                scope.launch {
                                    val outcome = sessionStore.forkSession(
                                        sessionId = sessionId,
                                        entry = SessionForkEntry.SESSION_MENU,
                                        openChild = false,
                                    )
                                    when (outcome) {
                                        is SessionForkOutcome.Forked -> {
                                            sessionStore.refreshSessions()
                                            onOpenSession(outcome.value.id)
                                        }
                                        is SessionForkOutcome.NotForked -> {
                                            localNotice = SessionNoticeMessage(outcome.report ?: context.getString(R.string.session_fork_failed), isError = true)
                                        }
                                    }
                                }
                            },
                        )
                        MenuDivider()
                        WhaleMenuItem(stringResource(R.string.session_archive_action), { overflowMenu = false; showArchive = true }, icon = WhaleIcons.Archive, danger = true)
                    }
                }
            },
        )

        Column(modifier = Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                LinkStatusBanner(
                    state = state,
                    sessionStore = sessionStore,
                    onOpenPairing = onOpenPairing,
                    onOpenConnection = onOpenConnection,
                )
            state.errorMessage?.let { error ->
                SessionBanner(
                    text = error,
                    isError = true,
                    onDismiss = { sessionStore.clearError() },
                )
            }
            localNotice?.let { notice ->
                SessionBanner(
                    text = notice.text,
                    isError = notice.isError,
                    onDismiss = { localNotice = null },
                )
            }
        }

        SessionDetailTimeline(
            sessionStore = sessionStore,
            state = state,
            sessionId = sessionId,
            contextMode = contextMode,
            onOpenSession = onOpenSession,
            onOpenQuestions = {
                activeSheet = null
                questionSheetKey = sessionStore.state.value.questionsForSession(sessionId).firstOrNull()?.key
            },
            onForkFromRow = { item ->
                scope.launch {
                    val outcome = sessionStore.startTopicThread(
                        atSeq = item.seq,
                        summary = TopicThread.summary(item.text),
                        entry = SessionForkEntry.MESSAGE_ROW,
                        openChild = false,
                    )
                    when (outcome) {
                        is SessionForkOutcome.Forked -> onOpenSession(outcome.value.id)
                        is SessionForkOutcome.NotForked -> {
                            localNotice = SessionNoticeMessage(outcome.report ?: context.getString(R.string.session_topic_thread_start_failed), isError = true)
                        }
                    }
                }
            },
            modifier = Modifier.weight(1f),
            jumpRowId = jumpRowId,
            jumpNonce = jumpNonce,
        )

        // Composer stack
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            val waitingStripVisible = openQuestions.isNotEmpty() || hiddenQuestionsCount > 0
            if (waitingStripVisible) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = WhaleTheme.colors.soft(WhaleTheme.colors.warning),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val waitingPart = if (openQuestions.size == 1) stringResource(R.string.session_one_question_waiting) else stringResource(R.string.session_questions_waiting_count, openQuestions.size)
                        val hiddenPart = stringResource(R.string.session_hidden_questions_count, hiddenQuestionsCount)
                        val message = buildString {
                            if (openQuestions.isNotEmpty()) {
                                append(waitingPart)
                            }
                            if (hiddenQuestionsCount > 0) {
                                if (openQuestions.isNotEmpty()) append(" · ")
                                append(hiddenPart)
                            }
                        }
                        Text(message, style = MaterialTheme.typography.labelLarge, color = WhaleTheme.colors.text, modifier = Modifier.weight(1f))
                        if (hiddenQuestionsCount > 0) {
                            QuietButton(
                                onClick = {
                                    sessionStore.reopenHiddenQuestions(sessionId)
                                    questionSheetKey = sessionStore.state.value.questionsForSession(sessionId).firstOrNull()?.key
                                },
                            ) { Text(stringResource(R.string.session_show)) }
                        }
                        if (openQuestions.isNotEmpty()) {
                            QuietButton(
                                onClick = {
                                    activeSheet = null
                                    questionSheetKey = sessionStore.state.value.questionsForSession(sessionId).firstOrNull()?.key
                                },
                            ) { Text(stringResource(R.string.session_open)) }
                        }
                    }
                }
            }

            val orderedApprovals = remember(sessionApprovals, state.focusedApprovalId) {
                sessionApprovals.sortedByDescending { it.id == state.focusedApprovalId }
            }
            if (orderedApprovals.isNotEmpty()) {
                Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    orderedApprovals.forEach { prompt ->
                        ApprovalWithContextCard(
                            prompt = prompt,
                            sessionStore = sessionStore,
                            highlighted = prompt.id == state.focusedApprovalId,
                        )
                    }
                }
            }

            if (state.queueSupported) {
                SessionQueueStrip(
                    items = state.queueItems,
                    queueEditable = state.queueEditable,
                    loading = state.queueLoading,
                    error = state.queueError,
                    onRefresh = { scope.launch { sessionStore.refreshQueue(sessionId) } },
                    onEdit = { id, text -> scope.launch { sessionStore.editQueueItem(id, text, sessionId) } },
                    onRemove = { id -> scope.launch { sessionStore.removeQueueItem(id, sessionId) } },
                    onResume = { scope.launch { sessionStore.resumeQueue(sessionId) } },
                )
            }

            OutboxStrip(
                entries = state.outbox.filter { it.sessionId == sessionId },
                sessionStore = sessionStore,
            )

            state.composerError?.let { err ->
                SessionBanner(text = err, isError = true, onDismiss = { sessionStore.clearComposerError() })
            }

            val activeSlashQuery = slashQuery(draft, state.commandsAvailable)
            if (activeSlashQuery != null) {
                LaunchedEffect(activeSlashQuery == "", sessionId) {
                    sessionStore.loadCommands()
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = WhaleTheme.colors.raised,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    val groups = remember(state.commands, activeSlashQuery) { slashGroups(state.commands, activeSlashQuery) }
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 230.dp)) {
                        for (group in groups) {
                            item(key = "slash-group-${group.heading}") {
                                Text(
                                    text = when (group.heading) {
                                        SlashCommandItem.Kind.Command.heading -> stringResource(R.string.session_slash_commands)
                                        SlashCommandItem.Kind.Skill.heading -> stringResource(R.string.session_slash_skills)
                                        else -> group.heading
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                            items(items = group.items, key = { "${group.heading}|${it.id}" }) { item ->
                                Column(
                                    modifier = Modifier.fillMaxWidth().clickable { sessionStore.completeCommand(item) }.padding(horizontal = 14.dp, vertical = 9.dp),
                                ) {
                                    Text(item.name, style = MaterialTheme.typography.bodyMedium)
                                    if (item.description.isNotBlank()) {
                                        Text(item.description, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        item(key = "slash-status") {
                            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                when {
                                    state.commandFailure != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(state.commandFailure!!, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                                        QuietButton(onClick = { scope.launch { sessionStore.loadCommands() } }) { Text(stringResource(R.string.session_retry)) }
                                    }
                                    state.commands == null -> Text(stringResource(R.string.session_slash_catalog_loading), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    groups.isEmpty() -> Text(stringResource(R.string.session_slash_catalog_no_match, activeSlashQuery), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }

            val mentionToken = if (state.fileReferencesSupported && textFieldValue.selection.start == textFieldValue.selection.end) {
                MentionGrammar.detect(textFieldValue.text, textFieldValue.selection.start)
            } else null
            LaunchedEffect(mentionToken?.query, mentionToken?.quoted, mentionToken?.start, sessionId, state.fileReferencesSupported) {
                val token = mentionToken
                if (token == null) {
                    sessionStore.clearFileReferences()
                } else {
                    delay(120L)
                    sessionStore.loadFileReferences(token.query, sessionId)
                }
            }
            if (mentionToken != null) {
                FileMentionPanel(
                    items = state.fileReferences,
                    query = mentionToken.query,
                    loading = state.fileReferencesLoading,
                    error = state.fileReferencesError,
                    onDrill = { item ->
                        val insert = MentionGrammar.drillText(item.path, mentionToken)
                        if (insert != null) {
                            val next = MentionGrammar.replaceToken(textFieldValue.text, mentionToken, insert)
                            changeDraftValue(TextFieldValue(next.first, TextRange(next.second)))
                            scope.launch {
                                val active = MentionGrammar.detect(next.first, next.second)
                                sessionStore.loadFileReferences(active?.query ?: item.path, sessionId)
                            }
                        }
                    },
                    onPick = { item ->
                        val insert = MentionGrammar.finalMentionText(item.path, item.isDirectory, mentionToken, state.sessions.firstOrNull { it.id == sessionId }?.cwd)
                        if (insert != null) {
                            val next = MentionGrammar.replaceTokenAddingSpace(textFieldValue.text, mentionToken, insert)
                            changeDraftValue(TextFieldValue(next.first, TextRange(next.second)))
                            sessionStore.clearFileReferences()
                        }
                    },
                    onRetry = { scope.launch { sessionStore.loadFileReferences(mentionToken.query, sessionId) } },
                )
            }

            StagedFilesStrip(
                pendingFiles = state.pendingFiles,
                uploading = state.fileStagingInProgress,
                onRemove = { sessionStore.removeStagedFile(it) },
            )

            if (state.pendingAttachments.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    state.pendingAttachments.forEach { attachment ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                        ) {
                            Row(
                                modifier = Modifier.padding(4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val bitmap = rememberDecodedBitmap(attachment.thumbnail ?: attachment.data)
                                if (bitmap != null) {
                                    Image(
                                        bitmap = bitmap,
                                        contentDescription = attachment.name ?: stringResource(R.string.session_attachment_cd),
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.size(40.dp).clip(RoundedCornerShape(7.dp)),
                                    )
                                }
                                Column(modifier = Modifier.width(104.dp)) {
                                    Text(attachment.name ?: stringResource(R.string.session_image_fallback), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(WireSize.text(attachment.byteSize.toLong()), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                IconButton(
                                    onClick = { sessionStore.removeAttachment(attachment.id) },
                                    enabled = !sending,
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(WhaleIcons.Close, contentDescription = stringResource(R.string.session_remove_attachment), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = WhaleTheme.colors.card,
                border = BorderStroke(1.dp, WhaleTheme.colors.pressed),
            ) {
                Column(modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 6.dp)) {
                    BasicTextField(
                        value = textFieldValue,
                        onValueChange = { changeDraftValue(it) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        enabled = !sending,
                        maxLines = 7,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { field ->
                            if (textFieldValue.text.isEmpty()) {
                                Text(stringResource(R.string.session_message_placeholder), style = MaterialTheme.typography.bodyLarge, color = WhaleTheme.colors.textFaint)
                            }
                            field()
                        },
                    )
                    val permissionLabel = ComposerControlRules.permissionChipLabel(state) ?: stringResource(R.string.session_permission_chip)
                    val modelLabel = ComposerControlRules.modelChipLabel(state) ?: stringResource(R.string.session_model_title)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        Box {
                            IconAction(
                                WhaleIcons.Attach, stringResource(R.string.session_attach_images), size = 36.dp, iconSize = 19.dp, tint = WhaleTheme.colors.textMuted,
                                onClick = { attachMenu = true },
                            )
                            WhaleMenu(expanded = attachMenu, onDismissRequest = { attachMenu = false }) {
                                WhaleMenuItem(
                                    label = stringResource(R.string.session_attach_images),
                                    onClick = {
                                        attachMenu = false
                                        if (!ComposerControlRules.attachmentsEnabled(state, sending)) {
                                            sessionStore.reportComposerFailure(context.getString(R.string.session_attachments_wait_turn_end))
                                        } else {
                                            pickImagesLauncher.launch("image/*")
                                        }
                                    },
                                    icon = WhaleIcons.Attach,
                                )
                                if (state.promptFilesSupported) WhaleMenuItem(
                                    label = stringResource(R.string.ops_attach_files),
                                    onClick = { attachMenu = false; pickFilesLauncher.launch("*/*") },
                                    icon = WhaleIcons.Download,
                                )
                            }
                        }
                        IconAction(WhaleIcons.Permission, permissionLabel, { activeSheet = DetailSheet.PERMISSION }, size = 36.dp, iconSize = 19.dp, tint = WhaleTheme.colors.textMuted)
                        IconAction(WhaleIcons.Model, modelLabel, { activeSheet = DetailSheet.MODEL }, size = 36.dp, iconSize = 19.dp, tint = WhaleTheme.colors.textMuted)
                        Spacer(Modifier.weight(1f))
                        if (state.turnRunning) {
                            FilledTonalIconButton(
                                onClick = {
                                    if (interrupting) return@FilledTonalIconButton
                                    interrupting = true
                                    scope.launch {
                                        val ok = sessionStore.interrupt()
                                        interrupting = false
                                        if (!ok) localNotice = SessionNoticeMessage(sessionStore.state.value.errorMessage ?: context.getString(R.string.session_interrupt_failed), isError = true)
                                    }
                                },
                                enabled = !interrupting,
                                modifier = Modifier.size(36.dp),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = WhaleTheme.colors.soft(WhaleTheme.colors.danger),
                                    contentColor = WhaleTheme.colors.danger,
                                ),
                            ) { Icon(WhaleIcons.Stop, contentDescription = stringResource(R.string.session_stop), modifier = Modifier.size(15.dp)) }
                        }
                        val hasAttachments = state.pendingAttachments.isNotEmpty()
                        val sendLabel = if (sending) stringResource(R.string.session_sending) else stringResource(R.string.session_send)
                        FilledIconButton(
                            onClick = { sendCurrentDraft() },
                            enabled = ComposerControlRules.canSend(state, sessionId, draft, hasAttachments, sending),
                            modifier = Modifier.size(36.dp).semantics { contentDescription = sendLabel },
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = WhaleTheme.colors.accentFill, contentColor = WhaleTheme.colors.onAccentFill,
                                disabledContainerColor = WhaleTheme.colors.raised, disabledContentColor = WhaleTheme.colors.textFaint,
                            ),
                        ) {
                            if (sending) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(WhaleIcons.Send, contentDescription = null, modifier = Modifier.size(19.dp))
                            }
                        }
                    }
                }
            }

            val totals = state.transcriptUsage.takeIf { !it.isEmpty } ?: state.usage
            if (!totals.isEmpty) Box(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
                    .clickable { activeSheet = DetailSheet.USAGE }.padding(vertical = 2.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = usageLineText(totals, usageWords()),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal),
                    color = WhaleTheme.colors.textFaint,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }

    // Non-question modal sheets (never overlap).
    when (activeSheet) {
        DetailSheet.PERMISSION -> PermissionSheet(sessionStore = sessionStore, state = state, onDismiss = { activeSheet = null })
        DetailSheet.MODEL -> ModelSheet(sessionStore = sessionStore, state = state, onDismiss = { activeSheet = null })
        DetailSheet.JOBS -> JobsSheet(sessionStore = sessionStore, state = state, sessionId = sessionId, onDismiss = { activeSheet = null })
        DetailSheet.USAGE -> UsageSheet(sessionStore = sessionStore, state = state, sessionId = sessionId, onDismiss = { activeSheet = null })
        DetailSheet.THREADS -> ThreadsSheet(
            threads = threads,
            refreshing = state.rosterLoading,
            onRefresh = { scope.launch { sessionStore.refreshSessions() } },
            onOpenSession = onOpenSession,
            onDismiss = { activeSheet = null },
        )
        DetailSheet.TOPIC_THREADS -> TopicThreadsSheet(
            sessionStore = sessionStore,
            state = state,
            sessionId = sessionId,
            onOpenSession = onOpenSession,
            onDismiss = { activeSheet = null },
        )
        DetailSheet.GLOBAL_SEARCH -> GlobalSearchSheet(
            sessionStore = sessionStore,
            state = state,
            onOpenSession = { id ->
                scope.launch { sessionStore.openSession(id) }
                onOpenSession(id)
            },
            onDismiss = { activeSheet = null },
        )
        DetailSheet.TURNS -> TurnListSheet(
            sessionStore = sessionStore,
            state = state,
            onJumpToRow = { rowId ->
                jumpRowId = rowId
                jumpNonce += 1
            },
            onDismiss = { activeSheet = null },
        )
        null -> Unit
    }
    SessionOpsToolbarSheets(activeTool = activeSessionOps, sessionId = sessionId, onDismiss = { activeSessionOps = null })

    val sheetQuestions = openQuestions
    if (activeSheet == null && questionSheetKey != null && sheetQuestions.isNotEmpty()) {
        val idx = sheetQuestions.indexOfFirst { it.key == questionSheetKey }.let { if (it >= 0) it else 0 }
        QuestionStackSheet(
            questions = sheetQuestions,
            initialIndex = idx,
            sessionStore = sessionStore,
            onDismiss = { questionSheetKey = null },
        )
    } else if (questionSheetKey != null && sheetQuestions.isEmpty() && activeSheet == null) {
        LaunchedEffect(questionSheetKey, sheetQuestions.size) {
            if (sessionStore.state.value.questionsForSession(sessionId).isEmpty()) questionSheetKey = null
        }
    }

    if (showRename) {
        RenameSessionDialog(
            sessionId = sessionId,
            currentTitle = state.titles[sessionId].orEmpty(),
            sessionStore = sessionStore,
            onDismiss = { showRename = false },
        )
    }
    if (showArchive) {
        ArchiveSessionDialog(
            sessionId = sessionId,
            name = title,
            isRunning = state.turnRunning || sessionRow?.agentRunning == true,
            sessionStore = sessionStore,
            onArchived = { if (onBack != null) onBack() else sessionStore.closeSelectedSession() },
            onDismiss = { showArchive = false },
        )
    }
}


private const val DETAIL_TAIL_OFFSET = 1_000_000
private const val DETAIL_SURFACE_LIMIT = 24

/**
 * Session detail timeline owned in this file so collapsed subagent closing notices and file echoes
 * can render their dedicated cards without touching shared roster/other-tab views. Non-notice rows
 * delegate to the shared [TranscriptItemCard].
 */
@Composable
private fun SessionDetailTimeline(
    sessionStore: SessionStore,
    state: SessionState,
    sessionId: String,
    contextMode: ContextBlockMode,
    onOpenSession: (String) -> Unit,
    onOpenQuestions: () -> Unit,
    onForkFromRow: (TranscriptItem) -> Unit,
    modifier: Modifier = Modifier,
    jumpRowId: String? = null,
    jumpNonce: Int = 0,
) {
    val rememberedSurfaces = remember(sessionId) { mutableStateMapOf<String, UISurface>() }
    LaunchedEffect(state.uiSurfaces, sessionId) {
        val liveKeys = HashSet<String>()
        for ((key, surface) in state.uiSurfaces) if (surface.sessionId == sessionId) {
            rememberedSurfaces[key] = surface
            liveKeys += key
        }
        val staleKeys = rememberedSurfaces.keys.filter { it !in liveKeys && rememberedSurfaces[it]?.sessionId == sessionId }
        staleKeys.forEach { rememberedSurfaces.remove(it) }
        while (rememberedSurfaces.size > DETAIL_SURFACE_LIMIT) {
            val oldest = rememberedSurfaces.entries.firstOrNull { it.value.state == UISurface.State.SETTLED }?.key
                ?: rememberedSurfaces.keys.firstOrNull()
            if (oldest != null) rememberedSurfaces.remove(oldest) else break
        }
    }
    val timelineItems = buildTimelineItems(state, sessionId, rememberedSurfaces.values)
    val hiddenKeys = remember(timelineItems, contextMode) {
        if (contextMode != ContextBlockMode.HIDDEN) emptySet() else timelineItems.filter { entry ->
            val item = (entry as? TimelineItem.Row)?.item ?: return@filter false
            item.card == null && item.task == null && item.jobNotice == null && InjectedContext.isInjected(item.text, item.sourceKind)
        }.mapTo(HashSet()) { it.key }
    }
    val shownItems = remember(timelineItems, hiddenKeys) { if (hiddenKeys.isEmpty()) timelineItems else timelineItems.filter { it.key !in hiddenKeys } }
    val edges = remember(shownItems) { shownItems.zip(runEdges(shownItems)).mapNotNull { (entry, edge) -> edge?.let { entry.key to it } }.toMap() }
    val footed = remember(timelineItems) { replyEnds(timelineItems) }
    val toolGroups = remember(shownItems) { toolRunGroups(shownItems) }
    val toolGroupByMember = remember(toolGroups) { toolGroups.flatMap { group -> group.members.map { it.key to group } }.toMap() }
    val phase = remember(shownItems) { currentToolPhase(shownItems, toolGroupByMember) }
    val phaseKeys = remember(phase) { phase.mapTo(mutableSetOf()) { it.expansionKey } }
    val turnActive = state.turnRunning || state.sessions.any { it.id == sessionId && it.agentRunning }
    val autoOpen = if (turnActive) phaseKeys else phase.filter { it.running }.mapTo(mutableSetOf()) { it.expansionKey }
    val expandedGroups = remember(sessionId) { mutableStateMapOf<String, Boolean>() }
    var previousPhase by remember(sessionId) { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(sessionId, phaseKeys, autoOpen) {
        for (key in previousPhase - phaseKeys) expandedGroups.remove(key)
        for (key in autoOpen) if (key !in expandedGroups) expandedGroups[key] = true
        previousPhase = phaseKeys
    }
    val context = LocalContext.current
    val spoken = remember(context) { context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isTouchExplorationEnabled == true }
    val provenanceText = state.openSessionProvenance?.takeIf { state.historyExplanation == null }
    val transcriptBody = TranscriptRender.body(state.transcript.size, state.historyStatus, state.historyExplanation, state.emptyByDesign)
    val headerItemCount = 1 + (if (provenanceText != null) 1 else 0)
    val contentItemCount = if (transcriptBody is TranscriptRender.Body.EmptyBody) 1 else timelineItems.size
    val lazyItemCount = headerItemCount + contentItemCount
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val hasRows by remember(listState) { derivedStateOf { listState.layoutInfo.totalItemsCount > 2 } }
    val viewportCount by remember(listState) { derivedStateOf { listState.layoutInfo.visibleItemsInfo.size } }
    var atTail by remember(sessionId) { mutableStateOf(true) }
    val dragged by listState.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(listState, sessionId) {
        snapshotFlow { listState.canScrollForward to dragged }.collect { (more, byHand) ->
            if (!more) atTail = true else if (byHand) atTail = false
        }
    }
    LaunchedEffect(listState, sessionId) {
        snapshotFlow { Triple(listState.layoutInfo.totalItemsCount, listState.layoutInfo.viewportEndOffset, listState.layoutInfo.visibleItemsInfo.lastOrNull()?.let { it.offset + it.size }) }
            .collect { (count, _, _) ->
                if (atTail && count > 0 && listState.canScrollForward && !listState.isScrollInProgress) listState.scrollToItem(count - 1, DETAIL_TAIL_OFFSET)
            }
    }
    var seenPrepend by remember(sessionId) { mutableStateOf(state.historyPrepend) }
    LaunchedEffect(state.transcript.size, state.historyPrepend, state.lastAlignedSeq, lazyItemCount, headerItemCount) {
        if (state.historyPrepend != seenPrepend) {
            seenPrepend = state.historyPrepend
            val anchor = state.historyAnchorId
            if (anchor != null) {
                val idx = timelineItems.indexOfFirst { (it as? TimelineItem.Row)?.item?.id == anchor }
                if (idx >= 0) { atTail = false; listState.scrollToItem(idx + headerItemCount) }
            }
        } else if (atTail && lazyItemCount > 0) {
            runCatching { listState.scrollToItem(lazyItemCount - 1, DETAIL_TAIL_OFFSET) }
        }
    }
    LaunchedEffect(jumpNonce, jumpRowId, headerItemCount) {
        if (jumpRowId != null && jumpNonce > 0) {
            val idx = timelineItems.indexOfFirst { (it as? TimelineItem.Row)?.item?.id == jumpRowId }
            if (idx >= 0) { atTail = false; listState.animateScrollToItem(idx + headerItemCount) }
        }
    }
    var automaticPages by remember(sessionId) { mutableStateOf(0) }
    LaunchedEffect(state.canLoadOlderHistory, state.loadingOlderHistory, state.historyPrepend, viewportCount) {
        if (EarlierHistory.shouldAutoLoad(state.canLoadOlderHistory, state.loadingOlderHistory, listState.canScrollBackward, automaticPages)) {
            automaticPages += 1
            sessionStore.loadOlderHistory()
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (state.aligning) {
            androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth().heightIn(min = 2.dp))
        }
        Column(modifier = Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            state.olderHistoryNote?.let { note ->
                SessionBanner(
                    text = note,
                    isError = state.olderHistoryFailed,
                    actionLabel = if (state.olderHistoryFailed && !state.loadingOlderHistory) stringResource(R.string.session_try_again) else null,
                    onAction = if (state.olderHistoryFailed && !state.loadingOlderHistory) ({ scope.launch { sessionStore.loadOlderHistory() } }) else null,
                )
            }
            if (state.snapshotErrorCode != null && state.transcript.isNotEmpty()) {
                SessionBanner(
                    text = stringResource(R.string.session_baseline_refresh_failed, state.snapshotErrorCode.orEmpty()),
                    isError = true,
                    actionLabel = if (state.isLive) stringResource(R.string.session_retry) else stringResource(R.string.session_reconnect),
                    onAction = { scope.launch { if (state.isLive) sessionStore.refreshTranscript() else sessionStore.reconnect("snapshot-retry") } },
                )
            }
            if (!state.isLive && state.transcript.isNotEmpty()) {
                Text(stringResource(R.string.session_disconnected_local_rows), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            ) {
                item(key = "earlier-history", contentType = "earlier") {
                    Row(modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (state.loadingOlderHistory) {
                            BusyInline(stringResource(R.string.session_loading_earlier_messages))
                        } else {
                            if (state.canLoadOlderHistory) QuietButton(onClick = { scope.launch { sessionStore.loadOlderHistory() } }) { Text(stringResource(R.string.session_load_earlier)) }
                            QuietButton(onClick = { scope.launch { sessionStore.loadEntireHistory() } }) { Text(stringResource(R.string.session_load_all)) }
                        }
                    }
                }
                if (provenanceText != null) {
                    item(key = "provenance", contentType = "meta") {
                        Text(provenanceText, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (transcriptBody is TranscriptRender.Body.EmptyBody) {
                    item(key = "transcript-empty", contentType = "empty") {
                        val empty = transcriptBody.value
                        Column(modifier = Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                when (empty) {
                                    TranscriptRender.Empty.Loading -> stringResource(R.string.session_slash_catalog_loading)
                                    is TranscriptRender.Empty.Unreadable -> empty.explanation
                                    else -> stringResource(R.string.session_nothing_from_agent_yet)
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            if (empty is TranscriptRender.Empty.Unreadable || empty is TranscriptRender.Empty.DidNotArrive) {
                                QuietButton(onClick = { scope.launch { sessionStore.openSession(sessionId) } }) { Text(stringResource(R.string.session_retry)) }
                            }
                        }
                    }
                } else {
                    items(items = timelineItems, key = { it.key }, contentType = { it::class }) { entry ->
                        if (entry.key in hiddenKeys) return@items
                        val group = toolGroupByMember[entry.key]
                        val groupExpanded = group?.let { expandedGroups[it.expansionKey] ?: (it.expansionKey in autoOpen) } ?: true
                        if (group != null && entry.key != group.key && !groupExpanded) return@items
                        val edge = edges[entry.key]?.let { e -> if (group == null || !e.opens) e else if (e.closes) RunEdge.LAST else RunEdge.MIDDLE }
                        Column {
                            if (group != null && entry.key == group.key) {
                                Spacer(Modifier.height(14.dp))
                                Surface(shape = RoundedCornerShape(10.dp), color = WhaleTheme.colors.card, modifier = Modifier.fillMaxWidth().clickable { expandedGroups[group.expansionKey] = !groupExpanded }) {
                                    Row(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(stringResource(R.string.session_tool_group_count, group.toolCount), style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                        FoldChevron(open = groupExpanded, contentDescription = null)
                                    }
                                }
                            }
                            if (group == null || groupExpanded) Box(modifier = Modifier.padding(top = if (edge != null && !edge.opens) 0.dp else 14.dp)) {
                                when (entry) {
                                    is TimelineItem.Row -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        val item = entry.item
                                        val inlineSurfaceKey = "$sessionId/${item.callId}"
                                        if (item.task != null && item.task.kind == TaskMessage.Kind.NOTICE) {
                                            SubagentStoppedCard(
                                                fullText = item.text,
                                                time = item.time,
                                                peerSessionId = item.task.peerSessionId,
                                                onOpenSession = onOpenSession,
                                            )
                                        } else {
                                            TranscriptItemCard(
                                                item = item,
                                                sessionStore = sessionStore,
                                                state = state,
                                                sessionId = sessionId,
                                                contextMode = contextMode,
                                                uiSurfaceOverride = state.uiSurfaces[inlineSurfaceKey] ?: rememberedSurfaces[inlineSurfaceKey],
                                                waitsForTurn = entry.waitsForTurn,
                                                onOpenSession = onOpenSession,
                                                onOpenQuestions = onOpenQuestions,
                                                onForkFromRow = onForkFromRow,
                                                edge = edge ?: RunEdge.SINGLE,
                                                keepsFooter = spoken || entry.key in footed,
                                            )
                                            FileAttachmentEchoRow(item.fileAttachments)
                                        }
                                        entry.thread?.let { thread ->
                                            DetailSubagentThreadCard(
                                                thread = thread,
                                                isExpanded = entry.threadExpanded,
                                                notice = entry.threadNotice,
                                                sessionStore = sessionStore,
                                                state = state,
                                                onToggle = { sessionStore.toggleThread(thread.childId) },
                                                onOpenSession = onOpenSession,
                                                onOpenQuestions = onOpenQuestions,
                                                onForkFromRow = onForkFromRow,
                                            )
                                        }
                                    }
                                    is TimelineItem.TopicHead -> Surface(
                                        modifier = Modifier.fillMaxWidth().clickable { onOpenSession(entry.placement.thread.id) },
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.3f)),
                                    ) {
                                        Text(
                                            entry.placement.thread.title?.takeIf { it.isNotBlank() } ?: stringResource(R.string.session_topic_threads_label),
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(14.dp),
                                        )
                                    }
                                    is TimelineItem.Subagent -> DetailSubagentThreadCard(
                                        thread = entry.thread,
                                        isExpanded = entry.expanded,
                                        notice = entry.notice,
                                        sessionStore = sessionStore,
                                        state = state,
                                        onToggle = { sessionStore.toggleThread(entry.thread.childId) },
                                        onOpenSession = onOpenSession,
                                        onOpenQuestions = onOpenQuestions,
                                        onForkFromRow = onForkFromRow,
                                    )
                                    is TimelineItem.Surface -> UiSurfaceCard(surface = rememberedSurfaces[entry.surface.key] ?: entry.surface, sessionStore = sessionStore)
                                    is TimelineItem.Gap -> {
                                        val gapText = TranscriptRender.gap(entry.gap)
                                        SessionBanner(text = gapText.title + " — " + gapText.detail, isError = true, actionLabel = gapText.action, onAction = if (gapText.action != null) ({ scope.launch { sessionStore.refreshTranscript() } }) else null)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!atTail && hasRows) {
                Surface(
                    onClick = {
                        atTail = true
                        scope.launch { if (lazyItemCount > 0) listState.animateScrollToItem(lazyItemCount - 1, DETAIL_TAIL_OFFSET) }
                    },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                    shape = CircleShape,
                    color = WhaleTheme.colors.raised,
                    shadowElevation = 6.dp,
                    border = BorderStroke(0.75.dp, WhaleTheme.colors.pressed),
                ) {
                    Icon(WhaleIcons.Down, contentDescription = stringResource(R.string.session_latest), modifier = Modifier.padding(9.dp).size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun DetailSubagentThreadCard(
    thread: SubagentThread,
    isExpanded: Boolean,
    notice: String?,
    sessionStore: SessionStore,
    state: SessionState,
    onToggle: () -> Unit,
    onOpenSession: (String) -> Unit,
    onOpenQuestions: () -> Unit,
    onForkFromRow: (TranscriptItem) -> Unit,
) {
    Surface(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(thread.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    RowMetaText(subagentStateLabel(thread.state))
                }
                IconButton(onClick = { onOpenSession(thread.childId) }, modifier = Modifier.size(36.dp)) {
                    Icon(WhaleIcons.External, contentDescription = stringResource(R.string.session_open_session), modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                }
                FoldChevron(open = isExpanded, contentDescription = null)
            }
            if (!notice.isNullOrBlank()) Text(notice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (isExpanded) {
                androidx.compose.material3.HorizontalDivider()
                when {
                    thread.isLoaded -> thread.process.forEach { child ->
                        TranscriptItemCard(
                            item = child, sessionStore = sessionStore, state = state, sessionId = thread.childId,
                            contextMode = ContextBlockMode.FOLDED, compact = true, waitsForTurn = false,
                            onOpenSession = onOpenSession, onOpenQuestions = onOpenQuestions, onForkFromRow = onForkFromRow,
                        )
                    }
                    thread.replies.isEmpty() -> Text(stringResource(R.string.session_nothing_from_agent_yet), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> thread.replies.forEach { row -> MarkdownText(markdown = row.text) }
                }
            }
        }
    }
}

@Composable
private fun contextBlockModeDisplayName(mode: ContextBlockMode): String = when (mode) {
    ContextBlockMode.FOLDED -> stringResource(R.string.session_context_mode_folded)
    ContextBlockMode.SUMMARY_ONLY -> stringResource(R.string.session_context_mode_summary)
    ContextBlockMode.HIDDEN -> stringResource(R.string.session_context_mode_hidden)
}
