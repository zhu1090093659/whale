package dev.dsh.whale.ui.session

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.JobScope
import dev.dsh.whale.session.model.SlashCommandItem
import dev.dsh.whale.session.model.SessionForkEntry
import dev.dsh.whale.session.model.SessionForkOutcome
import dev.dsh.whale.session.model.SessionHeader
import dev.dsh.whale.session.model.TopicThread
import dev.dsh.whale.session.model.WireSize
import dev.dsh.whale.session.store.SessionState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class DetailSheet { PERMISSION, MODEL, JOBS, USAGE, THREADS, TOPIC_THREADS, TURNS }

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
    var questionSheetKey by remember(sessionId) { mutableStateOf<String?>(null) }
    var autoOpenedQuestionKeys by remember(sessionId) { mutableStateOf<Set<String>>(emptySet()) }
    var showRename by remember(sessionId) { mutableStateOf(false) }
    var showArchive by remember(sessionId) { mutableStateOf(false) }
    var overflowMenu by remember(sessionId) { mutableStateOf(false) }
    var localNotice by remember(sessionId) { mutableStateOf<SessionNoticeMessage?>(null) }
    var jumpRowId by remember(sessionId) { mutableStateOf<String?>(null) }
    var jumpNonce by remember(sessionId) { mutableStateOf(0) }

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
    val isPinned = state.workspaces?.pinnedSessionIDs?.contains(sessionId) == true

    Column(modifier = modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        TopAppBar(
            navigationIcon = {
                if (onBack != null) {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.session_back_to_sessions))
                    }
                }
            },
            title = {
                Column {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (runWord != null) Text(if (runWord == "running a subagent") stringResource(R.string.session_running_a_subagent) else stringResource(R.string.session_running), style = MaterialTheme.typography.labelSmall, color = sessionRunningColor())
                }
            },
            actions = {
                IconButton(onClick = { activeSheet = DetailSheet.THREADS }) {
                    Icon(Icons.Default.Person, contentDescription = stringResource(R.string.session_subagent_runs))
                }
                IconButton(onClick = { activeSheet = DetailSheet.JOBS }) {
                    Icon(Icons.Default.Schedule, contentDescription = stringResource(R.string.session_background_jobs))
                }
                Box {
                    IconButton(onClick = { overflowMenu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.session_menu_cd))
                    }
                    DropdownMenu(expanded = overflowMenu, onDismissRequest = { overflowMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_topic_threads)) },
                            onClick = { overflowMenu = false; activeSheet = DetailSheet.TOPIC_THREADS },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_jump_to_turn)) },
                            onClick = { overflowMenu = false; activeSheet = DetailSheet.TURNS },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_context_blocks_label, contextBlockModeDisplayName(contextMode))) },
                            onClick = {
                                overflowMenu = false
                                val next = ContextBlockMode.entries[(contextMode.ordinal + 1) % ContextBlockMode.entries.size]
                                onContextModeChange(next)
                            },
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_rename)) },
                            onClick = { overflowMenu = false; showRename = true },
                        )
                        DropdownMenuItem(
                            text = { Text(if (isPinned) stringResource(R.string.session_unpin) else stringResource(R.string.session_pin)) },
                            onClick = {
                                overflowMenu = false
                                scope.launch {
                                    val outcome = if (isPinned) sessionStore.unpinSession(sessionId) else sessionStore.pinSession(sessionId)
                                    outcome.report?.let { localNotice = SessionNoticeMessage(it, isError = true) }
                                }
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_fork_session)) },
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
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.session_archive_action), color = MaterialTheme.colorScheme.error) },
                            onClick = { overflowMenu = false; showArchive = true },
                        )
                    }
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )

        Column(modifier = Modifier.padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!state.isLive || state.rosterIsCached || state.authBroken || (state.link is dev.dsh.whale.core.LinkState.Live && !state.link.paired)) {
                LinkStatusBanner(
                    state = state,
                    sessionStore = sessionStore,
                    onOpenPairing = onOpenPairing,
                    onOpenConnection = onOpenConnection,
                )
            }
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

        TranscriptTimeline(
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
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val waitingStripVisible = openQuestions.isNotEmpty() || hiddenQuestionsCount > 0
            if (waitingStripVisible) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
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
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                        if (hiddenQuestionsCount > 0) {
                            TextButton(
                                onClick = {
                                    sessionStore.reopenHiddenQuestions(sessionId)
                                    questionSheetKey = sessionStore.state.value.questionsForSession(sessionId).firstOrNull()?.key
                                },
                            ) { Text(stringResource(R.string.session_show)) }
                        }
                        if (openQuestions.isNotEmpty()) {
                            TextButton(
                                onClick = {
                                    activeSheet = null
                                    questionSheetKey = sessionStore.state.value.questionsForSession(sessionId).firstOrNull()?.key
                                },
                            ) { Text(stringResource(R.string.session_open)) }
                        }
                    }
                }
            }

            val latestApproval = sessionApprovals.lastOrNull()
            if (latestApproval != null) {
                ApprovalCard(prompt = latestApproval, sessionStore = sessionStore)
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
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 2.dp,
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
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(RoundedCornerShape(8.dp))
                                        .clickable { sessionStore.completeCommand(item) },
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
                                        TextButton(onClick = { scope.launch { sessionStore.loadCommands() } }) { Text(stringResource(R.string.session_retry)) }
                                    }
                                    state.commands == null -> Text(stringResource(R.string.session_slash_catalog_loading), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    groups.isEmpty() -> Text(stringResource(R.string.session_slash_catalog_no_match, activeSlashQuery), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }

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
                                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.session_remove_attachment), modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Column(modifier = Modifier.padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 6.dp)) {
                    BasicTextField(
                        value = draft,
                        onValueChange = onDraftChange,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                        enabled = !sending,
                        maxLines = 5,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        decorationBox = { field ->
                            if (draft.isEmpty()) {
                                Text(stringResource(R.string.session_message_placeholder), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            field()
                        },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        IconButton(
                            onClick = {
                                if (!ComposerControlRules.attachmentsEnabled(state, sending)) {
                                    sessionStore.reportComposerFailure(context.getString(R.string.session_attachments_wait_turn_end))
                                } else {
                                    pickImagesLauncher.launch("image/*")
                                }
                            },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(Icons.Default.Add, contentDescription = stringResource(R.string.session_attach_images), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Row(
                            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            ComposerChip(
                                label = ComposerControlRules.permissionChipLabel(state) ?: stringResource(R.string.session_permission_chip),
                                onClick = { activeSheet = DetailSheet.PERMISSION },
                            )
                            ComposerChip(
                                label = ComposerControlRules.modelChipLabel(state) ?: stringResource(R.string.session_model_title),
                                onClick = { activeSheet = DetailSheet.MODEL },
                            )
                        }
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
                                modifier = Modifier.size(40.dp),
                                colors = IconButtonDefaults.filledTonalIconButtonColors(
                                    containerColor = MaterialTheme.colorScheme.errorContainer,
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) { Icon(Icons.Default.Stop, contentDescription = stringResource(R.string.session_stop), modifier = Modifier.size(20.dp)) }
                        }
                        val hasAttachments = state.pendingAttachments.isNotEmpty()
                        val sendLabel = if (sending) stringResource(R.string.session_sending) else if (state.turnRunning) stringResource(R.string.session_queue) else stringResource(R.string.session_send)
                        FilledIconButton(
                            onClick = { sendCurrentDraft() },
                            enabled = ComposerControlRules.canSend(state, sessionId, draft, hasAttachments, sending),
                            modifier = Modifier.size(40.dp).semantics { contentDescription = sendLabel },
                        ) {
                            if (sending) {
                                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(if (state.turnRunning) Icons.Default.Schedule else Icons.Default.ArrowUpward, contentDescription = null, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }

            val totals = state.transcriptUsage.takeIf { !it.isEmpty } ?: state.usage
            Surface(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                onClick = { activeSheet = DetailSheet.USAGE },
                shape = RoundedCornerShape(8.dp),
                color = androidx.compose.ui.graphics.Color.Transparent,
            ) {
                Text(
                    text = usageLineText(totals, usageWords()),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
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
            state = state,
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

@Composable
private fun ComposerChip(label: String, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
        Row(modifier = Modifier.heightIn(min = 32.dp).padding(start = 12.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
            Icon(Icons.Default.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun contextBlockModeDisplayName(mode: ContextBlockMode): String = when (mode) {
    ContextBlockMode.FOLDED -> stringResource(R.string.session_context_mode_folded)
    ContextBlockMode.SUMMARY_ONLY -> stringResource(R.string.session_context_mode_summary)
    ContextBlockMode.HIDDEN -> stringResource(R.string.session_context_mode_hidden)
}
