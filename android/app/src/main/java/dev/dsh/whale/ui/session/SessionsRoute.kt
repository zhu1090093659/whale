package dev.dsh.whale.ui.session

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.platform.ShareDraftStore
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.AttachmentLimits
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.ui.components.EmptyState
import dev.dsh.whale.ui.components.PrimaryButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class LoadedShareDraft(
    val id: String,
    val text: String,
    val attachments: List<DraftAttachment>,
    val appliedSessionId: String?,
)

/**
 * Full Compose session route: roster (grouping, filters, running/waiting inbox, manual order, admin actions),
 * adaptive wide two-pane / narrow navigation, transcript, composer, cards, jobs/usage, deep links and share drafts.
 */
@Composable
fun SessionsRoute(
    sessionStore: SessionStore,
    shareDrafts: ShareDraftStore? = null,
    modifier: Modifier = Modifier,
    onOpenPairing: () -> Unit = {},
    onOpenConnection: () -> Unit = {},
    isTabActive: Boolean = true,
    onConversationOpenChange: (Boolean) -> Unit = {},
    activeHostName: String? = null,
    hostAttention: Int = 0,
    onOpenHosts: () -> Unit = {},
) {
    val state by sessionStore.state.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val effectiveShareStore = remember(shareDrafts, context) {
        shareDrafts ?: ShareDraftStore(context.applicationContext)
    }

    LaunchedEffect(sessionStore) {
        sessionStore.start()
        sessionStore.hydrateRosterFromCache()
        sessionStore.pruneExpiredApprovals()
        if (sessionStore.state.value.isLive) sessionStore.loadWorkspaces()
    }

    var filter by remember(sessionStore) { mutableStateOf(SessionRosterFilter.fromScope(sessionStore.loadRosterScope())) }
    fun changeFilter(next: SessionRosterFilter) {
        val previousScope = filter.scope
        filter = next
        val nextScope = next.scope
        if (nextScope != previousScope) sessionStore.saveRosterScope(nextScope)
    }
    var contextModeLabel by rememberSaveable { mutableStateOf(ContextBlockMode.FOLDED.label) }
    val contextMode = ContextBlockMode.fromLabel(contextModeLabel)
    var narrowDetailId by rememberSaveable { mutableStateOf<String?>(null) }
    var detailParents by rememberSaveable { mutableStateOf(emptyList<String>()) }
    var showCreate by remember { mutableStateOf(false) }
    var createSeed by remember { mutableStateOf<DeepLink.New?>(null) }
    var runningFocusRowId by remember { mutableStateOf<String?>(null) }

    val draftTexts = remember { mutableStateMapOf<String, String>() }
    var readySessionId by remember { mutableStateOf<String?>(null) }
    var localFocusSessionAndKey by remember { mutableStateOf<Pair<String, String>?>(null) }

    // Share draft lifecycle: read from ShareDraftStore -> fill composer + attachments -> delete after send.
    var loadedShare by remember { mutableStateOf<LoadedShareDraft?>(null) }
    var pendingShareLoadId by remember { mutableStateOf<String?>(null) }
    var shareNotice by remember { mutableStateOf<SessionNoticeMessage?>(null) }

    val shareIdToLoad = state.pendingShareDraftId ?: pendingShareLoadId
    LaunchedEffect(shareIdToLoad, effectiveShareStore) {
        val id = shareIdToLoad ?: return@LaunchedEffect
        if (state.pendingShareDraftId != null) sessionStore.consumeShareDraftId()
        pendingShareLoadId = null
        if (loadedShare?.id == id) return@LaunchedEffect
        val draft = try {
            effectiveShareStore.read(id)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            shareNotice = SessionNoticeMessage(context.getString(R.string.session_share_read_failed, e.message ?: context.getString(R.string.session_share_read_failed_fallback)), isError = true)
            null
        }
        if (draft == null) {
            if (shareNotice == null) {
                shareNotice = SessionNoticeMessage(context.getString(R.string.session_share_draft_gone), isError = true)
            }
            return@LaunchedEffect
        }

        val inputs: List<ShareFileInput> = withContext(Dispatchers.IO) {
            draft.attachments.map { attachment -> prepareShareFileInput(attachment) }
        }
        val words = ShareAttachmentWords(
            unreadable = context.getString(R.string.session_share_file_unreadable),
            unsupported = context.getString(R.string.session_share_file_unsupported),
            empty = context.getString(R.string.session_share_file_empty),
        )
        val plan = planShareAttachments(inputs, draft.text, words)
        if (!plan.isUsable) {
            val message = context.getString(R.string.session_share_attachments_failed, plan.failures.joinToString("\n"))
            shareNotice = SessionNoticeMessage(message, isError = true)
            sessionStore.reportComposerFailure(message)
            return@LaunchedEffect
        }
        loadedShare = LoadedShareDraft(
            id = draft.id,
            text = draft.text,
            attachments = plan.attachments,
            appliedSessionId = null,
        )
        if (draft.text.isBlank() && plan.attachments.isEmpty()) {
            shareNotice = SessionNoticeMessage(context.getString(R.string.session_share_draft_empty), isError = false)
        } else if (state.selectedSessionId == null && readySessionId == null) {
            shareNotice = SessionNoticeMessage(context.getString(R.string.session_share_draft_loaded_pick_session), isError = false)
        }
    }

    // Apply a loaded share once the target session's openSession() has completed (openSession clears pendingAttachments).
    LaunchedEffect(loadedShare?.id, readySessionId, state.selectedSessionId) {
        val share = loadedShare ?: return@LaunchedEffect
        val target = state.selectedSessionId ?: return@LaunchedEffect
        if (readySessionId != target || share.appliedSessionId == target) return@LaunchedEffect
        if (draftTexts[target].isNullOrBlank() && share.text.isNotBlank()) {
            draftTexts[target] = share.text
        }
        for (attachment in share.attachments) {
            val alreadyAdded = sessionStore.state.value.pendingAttachments.any {
                it.name == attachment.name && it.data.contentEquals(attachment.data)
            }
            if (!alreadyAdded) sessionStore.addAttachment(attachment)
        }
        loadedShare = share.copy(appliedSessionId = target)
        if (shareNotice?.isError == false) shareNotice = null
        runCatching {
            AttachmentLimits.validate(sessionStore.state.value.pendingAttachments, draftTexts[target].orEmpty())
        }.onFailure { error ->
            val msg = error.message ?: SessionStrings.ATTACHMENT_FRAME_TOO_LARGE
            shareNotice = SessionNoticeMessage(msg, isError = true)
        }
    }

    fun handleSendSucceeded(sentSessionId: String) {
        scope.launch {
            val share = loadedShare
            if (share != null && share.appliedSessionId == sentSessionId) {
                try {
                    effectiveShareStore.delete(share.id)
                    shareNotice = SessionNoticeMessage(context.getString(R.string.session_share_draft_sent_removed), isError = false)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    shareNotice = SessionNoticeMessage(context.getString(R.string.session_share_cleanup_failed, e.message.orEmpty()), isError = true)
                }
                loadedShare = null
            }
        }
    }

    fun handleOpenInboxItem(sessionId: String, questionKey: String?) {
        detailParents = emptyList()
        if (questionKey != null) {
            scope.launch { sessionStore.handleDeepLink(DeepLink.Answer(sessionId = sessionId, key = questionKey)) }
        } else {
            runningFocusRowId = null
            narrowDetailId = sessionId
            scope.launch {
                if (sessionStore.state.value.selectedSessionId != sessionId) sessionStore.openSession(sessionId)
            }
        }
    }

    // Deep link landing: SessionStore.handleDeepLink already performed store-side navigation; consume here once for UI.
    LaunchedEffect(state.pendingDeepLink) {
        val link = state.pendingDeepLink ?: return@LaunchedEffect
        sessionStore.consumeDeepLink()
        detailParents = emptyList()
        when (val landing = planDeepLink(link)) {
            DeepLinkLanding.ShowRoster -> {
                narrowDetailId = null
                runningFocusRowId = null
                changeFilter(filter.copy(runningOnly = false, waitingOnly = false))
                if (state.selectedSessionId != null) sessionStore.closeSelectedSession()
            }
            is DeepLinkLanding.OpenSession -> {
                runningFocusRowId = null
                narrowDetailId = landing.sessionId
                if (landing.focusQuestionKey != null) {
                    localFocusSessionAndKey = landing.sessionId to landing.focusQuestionKey
                }
                if (sessionStore.state.value.selectedSessionId != landing.sessionId) {
                    sessionStore.openSession(landing.sessionId)
                }
            }
            is DeepLinkLanding.OpenCreate -> {
                createSeed = DeepLink.New(workspace = landing.workspace, preset = landing.preset)
                showCreate = true
            }
            is DeepLinkLanding.OpenShareDraft -> {
                if (sessionStore.state.value.pendingShareDraftId != landing.draftId && loadedShare?.id != landing.draftId) {
                    pendingShareLoadId = landing.draftId
                }
            }
            is DeepLinkLanding.ShowRunning -> {
                narrowDetailId = null
                changeFilter(filter.copy(runningOnly = true, waitingOnly = false))
                runningFocusRowId = landing.focus
            }
        }
    }

    Surface(modifier = modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(modifier = Modifier.fillMaxSize()) {
            shareNotice?.let { notice ->
                SessionBanner(
                    text = notice.text,
                    isError = notice.isError,
                    onDismiss = { shareNotice = null },
                    modifier = Modifier.statusBarsPadding().padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            // The banner above already cleared the status bar; the page below must not clear it again.
            val pageInsets = if (shareNotice != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier
            BoxWithConstraints(modifier = pageInsets.weight(1f).fillMaxWidth()) {
                val layout = SessionAdaptiveLayout.forWidth(maxWidth.value)
                val conversationOpen = layout == SessionAdaptiveLayout.NARROW && narrowDetailId != null
                LaunchedEffect(conversationOpen) { onConversationOpenChange(conversationOpen) }

                fun openSessionFromUi(id: String, parents: List<String> = emptyList()) {
                    detailParents = parents
                    runningFocusRowId = null
                    narrowDetailId = id
                    scope.launch {
                        if (sessionStore.state.value.selectedSessionId != id) {
                            sessionStore.openSession(id)
                        }
                    }
                }

                fun closeDetailToRoster() {
                    detailParents = emptyList()
                    narrowDetailId = null
                    readySessionId = null
                    sessionStore.closeSelectedSession()
                }

                fun backFromDetail() {
                    val parent = detailParents.lastOrNull()
                    if (parent == null) closeDetailToRoster()
                    else openSessionFromUi(parent, detailParents.dropLast(1))
                }

                fun openChild(parent: String, child: String) {
                    if (parent == child) return
                    val index = detailParents.indexOf(child)
                    openSessionFromUi(child, if (index < 0) detailParents + parent else detailParents.take(index))
                }

                if (layout == SessionAdaptiveLayout.NARROW) {
                    val narrowOpenId = narrowDetailId
                    BackHandler(enabled = isTabActive && narrowOpenId != null) { backFromDetail() }
                    if (narrowOpenId != null) {
                        key(narrowOpenId) {
                            SessionDetailPane(
                                sessionStore = sessionStore,
                                state = state,
                                sessionId = narrowOpenId,
                                draft = draftTexts[narrowOpenId].orEmpty(),
                                onDraftChange = { text -> draftTexts[narrowOpenId] = text },
                                contextMode = contextMode,
                                onContextModeChange = { contextModeLabel = it.label },
                                onBack = ::backFromDetail,
                                onOpenSession = { childId -> openChild(narrowOpenId, childId) },
                                onSessionReady = { readyId -> readySessionId = readyId },
                                onSendSucceeded = { sentSessionId -> handleSendSucceeded(sentSessionId) },
                                onOpenPairing = onOpenPairing,
                                onOpenConnection = onOpenConnection,
                                requestedQuestionKey = localFocusSessionAndKey?.takeIf { it.first == narrowOpenId }?.second,
                                onConsumeRequestedQuestion = { localFocusSessionAndKey = null },
                            )
                        }
                    } else {
                        SessionRosterPane(
                            activeHostName = activeHostName,
                            hostAttention = hostAttention,
                            onOpenHosts = onOpenHosts,
                            sessionStore = sessionStore,
                            state = state,
                            filter = filter,
                            onFilterChange = ::changeFilter,
                            highlightedSessionId = null,
                            onOpenSession = { id -> openSessionFromUi(id) },
                            onOpenCreate = { seed -> createSeed = seed; showCreate = true },
                            onOpenPairing = onOpenPairing,
                            onOpenConnection = onOpenConnection,
                            onOpenInboxItem = { sid, questionKey -> handleOpenInboxItem(sid, questionKey) },
                            onSessionArchived = { archivedId ->
                                if (narrowDetailId == archivedId || state.selectedSessionId == archivedId) closeDetailToRoster()
                            },
                            focusRowId = runningFocusRowId,
                        )
                    }
                } else {
                    Row(modifier = Modifier.fillMaxSize()) {
                        SessionRosterPane(
                            activeHostName = activeHostName,
                            hostAttention = hostAttention,
                            onOpenHosts = onOpenHosts,
                            sessionStore = sessionStore,
                            state = state,
                            filter = filter,
                            onFilterChange = ::changeFilter,
                            highlightedSessionId = state.selectedSessionId,
                            onOpenSession = { id -> openSessionFromUi(id) },
                            onOpenCreate = { seed -> createSeed = seed; showCreate = true },
                            onOpenPairing = onOpenPairing,
                            onOpenConnection = onOpenConnection,
                            onOpenInboxItem = { sid, questionKey -> handleOpenInboxItem(sid, questionKey) },
                            onSessionArchived = { archivedId ->
                                if (state.selectedSessionId == archivedId) sessionStore.closeSession(archivedId)
                            },
                            focusRowId = runningFocusRowId,
                            modifier = Modifier.width(340.dp).fillMaxHeight(),
                        )
                        Box(
                            modifier = Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)),
                        )
                        val wideDetailId = state.selectedSessionId
                        BackHandler(enabled = isTabActive && wideDetailId != null && detailParents.isNotEmpty()) { backFromDetail() }
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            if (wideDetailId != null) {
                                key(wideDetailId) {
                                    SessionDetailPane(
                                        sessionStore = sessionStore,
                                        state = state,
                                        sessionId = wideDetailId,
                                        draft = draftTexts[wideDetailId].orEmpty(),
                                        onDraftChange = { text -> draftTexts[wideDetailId] = text },
                                        contextMode = contextMode,
                                        onContextModeChange = { contextModeLabel = it.label },
                                        onBack = if (detailParents.isEmpty()) null else ::backFromDetail,
                                        onOpenSession = { childId -> openChild(wideDetailId, childId) },
                                        onSessionReady = { readyId -> readySessionId = readyId },
                                        onSendSucceeded = { sentSessionId -> handleSendSucceeded(sentSessionId) },
                                        onOpenPairing = onOpenPairing,
                                        onOpenConnection = onOpenConnection,
                                        requestedQuestionKey = localFocusSessionAndKey?.takeIf { it.first == wideDetailId }?.second,
                                        onConsumeRequestedQuestion = { localFocusSessionAndKey = null },
                                    )
                                }
                            } else {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center,
                                ) {
                                    EmptyState(
                                        title = stringResource(R.string.session_select_session_title),
                                        detail = stringResource(R.string.session_select_session_detail),
                                    )
                                    PrimaryButton(onClick = { createSeed = null; showCreate = true }) { Text(stringResource(R.string.session_new_session)) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreate) {
        NewSessionSheet(
            sessionStore = sessionStore,
            state = state,
            seed = createSeed,
            onOpenPairing = onOpenPairing,
            onOpenConnection = onOpenConnection,
            onDismiss = { showCreate = false; createSeed = null },
            onOpenSession = { newId ->
                showCreate = false
                createSeed = null
                detailParents = emptyList()
                narrowDetailId = newId
                scope.launch { sessionStore.openSession(newId) }
            },
        )
    }
}
