package dev.dsh.whale.session.store

import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.model.AgentPresetRoster
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.BinaryData
import dev.dsh.whale.session.model.ComposerSupport
import dev.dsh.whale.session.model.CredentialState
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.FileReferenceItem
import dev.dsh.whale.session.model.GlobalSearchState
import dev.dsh.whale.session.model.QueueItem
import dev.dsh.whale.session.model.StagedFileAttachment
import dev.dsh.whale.session.model.HistoryStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.KnownWorkspace
import dev.dsh.whale.session.model.normalizeWorkspacePath
import dev.dsh.whale.session.model.JobsState
import dev.dsh.whale.session.model.ModelCatalog
import dev.dsh.whale.session.model.OutboxEntry
import dev.dsh.whale.session.model.PendingInbox
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.session.model.RosterQuery
import dev.dsh.whale.session.model.RosterSection
import dev.dsh.whale.session.model.SessionPermissions
import dev.dsh.whale.session.model.SessionRun
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.SlashCommandCatalog
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.SubagentThreads
import dev.dsh.whale.session.model.ToolImageBook
import dev.dsh.whale.session.model.ToolImagePresentation
import dev.dsh.whale.session.model.ToolImageState
import dev.dsh.whale.session.model.TopicThreadLedger
import dev.dsh.whale.session.model.TranscriptGap
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.UsageContext
import dev.dsh.whale.session.model.UsageReminderThreshold
import dev.dsh.whale.session.model.UsageStats
import dev.dsh.whale.session.model.UsageTotals
import dev.dsh.whale.session.model.WorkspaceList

/**
 * Immutable snapshot of the whole session data domain for Compose.
 * Collect with collectAsStateWithLifecycle() or derive via state.map { ... }.
 */
data class SessionState(
    val link: LinkState = LinkState.Idle,
    /** Changes once per accepted hello, even if Compose coalesced the intervening offline states. */
    val liveEpoch: Long = 0,
    val paired: Boolean = false,
    val authBroken: Boolean = false,
    val credentialState: CredentialState = CredentialState.UNKNOWN,
    val deviceId: String? = null,
    val signerKind: String? = null,
    val hostCapabilities: Set<String> = emptySet(),
    val withdrawnCapabilities: Set<String> = emptySet(),
    val sessions: List<RemoteSession> = emptyList(),
    val titles: Map<String, String> = emptyMap(),
    val rosterIsCached: Boolean = false,
    val rosterAsked: Boolean = false,
    val rosterLoading: Boolean = false,
    val workspaces: WorkspaceList? = null,
    val workspaceFailure: String? = null,
    val knownWorkspaces: List<KnownWorkspace> = emptyList(),
    val agentPresets: AgentPresetRoster? = null,
    val agentPresetFailure: String? = null,
    val selectedSessionId: String? = null,
    val transcript: List<TranscriptItem> = emptyList(),
    val aligning: Boolean = false,
    val historyStatus: HistoryStatus = HistoryStatus.LOADING,
    val historyExplanation: String? = null,
    val snapshotErrorCode: String? = null,
    val transcriptGap: TranscriptGap? = null,
    val emptyByDesign: Boolean = false,
    val olderHistoryNote: String? = null,
    val canLoadOlderHistory: Boolean = false,
    val loadingOlderHistory: Boolean = false,
    val loadingEntireHistory: Boolean = false,
    val historyPrepend: Long = 0,
    /** Advances for every accepted history page, including pages with no renderable rows. */
    val historyPageEpoch: Long = 0,
    val historyAnchorId: String? = null,
    val lastSnapshotAt: Long? = null,
    val lastAlignedSeq: Long = 0,
    val turnRunning: Boolean = false,
    val busy: Boolean = false,
    val queuedBehindTurn: List<TranscriptItem> = emptyList(),
    val outbox: List<OutboxEntry> = emptyList(),
    val errorMessage: String? = null,
    val composerError: String? = null,
    val permissions: SessionPermissions? = null,
    val permissionSupport: ComposerSupport = ComposerSupport.Unknown,
    val models: ModelCatalog? = null,
    val modelSupport: ComposerSupport = ComposerSupport.Unknown,
    val effortSaveSupport: ComposerSupport = ComposerSupport.Unknown,
    val usage: UsageTotals = UsageTotals(),
    val transcriptUsage: UsageTotals = UsageTotals(),
    val usageContext: UsageContext? = null,
    val usageBalance: UsageBalance? = null,
    val usageStats: UsageStats? = null,
    val usageDetailLoading: Boolean = false,
    val pendingAttachments: List<DraftAttachment> = emptyList(),
    val commands: SlashCommandCatalog? = null,
    val commandFailure: String? = null,
    val remoteAttachments: Map<String, BinaryData> = emptyMap(),
    val attachmentFailures: Set<String> = emptySet(),
    val toolImages: ToolImageState = ToolImageState(),
    val approvals: List<ApprovalPrompt> = emptyList(),
    val questions: List<QuestionRequest> = emptyList(),
    val hiddenQuestionKeys: Set<String> = emptySet(),
    val uiSurfaces: Map<String, UISurface> = emptyMap(),
    val jobs: JobsState = JobsState(),
    val threads: SubagentThreads = SubagentThreads(),
    val threadNotices: Map<String, String> = emptyMap(),
    val topicThreads: TopicThreadLedger = TopicThreadLedger(),
    val lowBalanceThreshold: Double = UsageReminderThreshold.FALLBACK,
    val pendingDeepLink: DeepLink? = null,
    val focusedQuestionKey: String? = null,
    val pendingDraft: String? = null,
    val pendingShareDraftId: String? = null,
    val focusedApprovalId: String? = null,
    val pendingFiles: List<StagedFileAttachment> = emptyList(),
    val fileStagingInProgress: Boolean = false,
    val fileReferences: List<FileReferenceItem> = emptyList(),
    val fileReferencesQuery: String? = null,
    val fileReferencesLoading: Boolean = false,
    val fileReferencesError: String? = null,
    val queueItems: List<QueueItem> = emptyList(),
    val queueRunning: Boolean = false,
    val queueLoading: Boolean = false,
    val queueError: String? = null,
    val globalSearch: GlobalSearchState = GlobalSearchState(),
) {
    val selectedSessionID: String? get() = selectedSessionId
    val isLive: Boolean get() = link is LinkState.Live
    val isLiveAndPaired: Boolean get() = (link as? LinkState.Live)?.paired == true && !authBroken
    val canCreateSession: Boolean get() = isLiveAndPaired && hasCapability(ProtocolV1.Capability.AGENTS)
    val unpaired: Boolean get() = (link is LinkState.Live && !link.paired) || authBroken

    // A terminal delta is newer than the roster snapshot. Do not let the old flag keep this turn alive.
    internal fun afterTurnEnd(sessionId: String, nextTurnQueued: Boolean): SessionState {
        if (sessionId != selectedSessionId) return this
        val index = sessions.indexOfFirst { it.id == sessionId && it.agentRunning }
        val roster = if (index < 0) sessions else sessions.toMutableList().apply {
            this[index] = this[index].copy(agentRunning = false)
        }
        return copy(sessions = roster, turnRunning = nextTurnQueued, busy = nextTurnQueued)
    }

    val effectiveCapabilities: Set<String> get() = hostCapabilities - withdrawnCapabilities
    fun hasCapability(cap: String): Boolean = cap in effectiveCapabilities

    val pendingApprovalPrompts: List<ApprovalPrompt> get() = approvals
    val approval: ApprovalPrompt? get() = selectedSessionId?.let { id -> approvals.lastOrNull { it.sessionID == id } }

    fun approvalsForSession(sessionId: String): List<ApprovalPrompt> = approvals.filter { it.sessionID == sessionId }
    fun questionsForSession(sessionId: String): List<QuestionRequest> =
        questions.filter { it.sessionID == sessionId && it.key !in hiddenQuestionKeys }

    val openSessionRow: RemoteSession? get() = sessions.firstOrNull { it.id == selectedSessionId }
    val openSessionProvenance: String? get() = openSessionRow?.provenanceLine(titles)

    val commandsAvailable: Boolean get() = hasCapability(ProtocolV1.Capability.COMMANDS)
    val approvalsQueryAvailable: Boolean get() = hasCapability(ProtocolV1.Capability.APPROVALS_QUERY)
    val queueSupported: Boolean get() = hasCapability(ProtocolV1.Capability.QUEUE)
    val queueEditable: Boolean get() = hasCapability(ProtocolV1.Capability.QUEUE_EDIT)
    val searchSupported: Boolean get() = hasCapability(ProtocolV1.Capability.SEARCH)
    val fileReferencesSupported: Boolean get() = hasCapability(ProtocolV1.Capability.SESSION_FILE_REFERENCES)
    val promptFilesSupported: Boolean get() = hasCapability(ProtocolV1.Capability.PROMPT_FILE)
    fun approvalById(id: String): ApprovalPrompt? = approvals.firstOrNull { it.id == id }
    val usageServiced: Boolean get() = hasCapability(ProtocolV1.Capability.USAGE)
    val usageStatsServiced: Boolean get() = hasCapability(ProtocolV1.Capability.USAGE_STATS)
    val servesToolImages: Boolean
        get() = hasCapability(ProtocolV1.Capability.ATTACHMENT_PATH) && !toolImages.hostRefusedMethod

    val olderHistoryFailed: Boolean get() = olderHistoryNote == SessionStrings.OLDER_HISTORY_FAILED
    val baselineDegraded: Boolean get() = historyStatus == HistoryStatus.FAILED || historyStatus == HistoryStatus.UNAVAILABLE

    /** The transcript window may not include the spawn event. Never overwrite a live/terminal thread with a roster hint. */
    fun subagentRuns(parentId: String): List<SubagentThread> {
        val runs = linkedMapOf<String, SubagentThread>()
        if (selectedSessionId == parentId) threads.threads.forEach { runs[it.childId] = it }
        for (row in sessions) {
            if (!row.isSubagent || row.parentID != parentId || row.id == parentId || row.archived == true) continue
            val thread = runs[row.id] ?: SubagentThread(childId = row.id)
            val label = row.title.takeIf { it.isNotBlank() } ?: thread.label
            val running = row.agentRunning && thread.state == SubagentThread.State.RESTORED
            runs[row.id] = thread.copy(label = label, state = if (running) SubagentThread.State.RUNNING else thread.state)
        }
        return runs.values.map { run ->
            val title = titles[run.childId]?.takeIf { it.isNotBlank() }
            if (title == null) run else run.copy(label = title)
        }.sortedByDescending { it.state == SubagentThread.State.RUNNING }
    }

    val unanchoredThreads: List<SubagentThread>
        get() {
            val callIds = transcript.mapNotNull {
                if (it.kind == TranscriptItem.Kind.TOOL_CALL && it.callId.isNotEmpty()) it.callId else null
            }.toSet()
            return threads.threads.filter { t -> t.callId == null || t.callId !in callIds }
        }

    fun attachmentBytes(attachmentId: String): ByteArray? = remoteAttachments[attachmentId]?.bytes

    fun toolImagePresentation(path: String): ToolImagePresentation =
        ToolImageBook.presentation(toolImages, path, servesToolImages)

    fun sessionRun(): SessionRun = SessionRun(
        sessions = sessions,
        liveTurnSessionId = if (turnRunning) selectedSessionId else null,
        subagentRunningChildIds = threads.threads
            .filter { it.state == SubagentThread.State.RUNNING }
            .map { it.childId }.toSet(),
        jobs = jobs.jobs,
    )

    fun pendingInbox(run: SessionRun = sessionRun()): PendingInbox = PendingInbox.build(sessions, questions, approvals, titles, run)

    /** Project the roster only. A host retains session logs (and their old cwd) after removing a workspace. */
    fun rosterSessions(run: SessionRun, inbox: PendingInbox): List<RemoteSession> {
        val registry = workspaces ?: return sessions
        val paths = registry.workspaces.mapTo(HashSet()) { normalizeWorkspacePath(it.path) }
        val keep = sessions.mapNotNullTo(HashSet()) { it.parentID }
        keep.addAll(registry.pinnedSessionIDs)
        keep.addAll(inbox.waitingSessionIDs)
        return sessions.mapNotNull { row ->
            val path = row.workspacePath ?: return@mapNotNull row
            if (normalizeWorkspacePath(path) in paths) return@mapNotNull row
            if (row.blank == true && !Roster.hasName(row, titles) && !run.isRunning(row.id) &&
                !row.isSubagent && row.parentID == null && row.id !in keep && row.id != selectedSessionId
            ) return@mapNotNull null
            // History stays accessible under the unlabelled group, never a made-up workspace or title.
            row.copy(cwd = null)
        }
    }

    fun rosterSections(
        query: RosterQuery = RosterQuery(),
        run: SessionRun = sessionRun(),
        inbox: PendingInbox = pendingInbox(run),
        rows: List<RemoteSession> = rosterSessions(run, inbox),
    ): List<RosterSection> {
        val mergedQuery = query.copy(
            names = query.names.ifEmpty { titles },
            pinned = query.pinned ?: workspaces?.pinnedSessionIDs,
        )
        val waiting = inbox.waitingSessionIDs.toMutableSet()
        if (query.filters.hideSubagent && waiting.isNotEmpty()) {
            val byId = sessions.associateBy { it.id }
            for (id in inbox.waitingSessionIDs) {
                var row = byId[id]
                while (row?.isSubagent == true) {
                    val parent = row.parentID ?: break
                    if (!waiting.add(parent)) break
                    row = byId[parent]
                }
            }
        }
        return Roster.sections(rows, mergedQuery, run = run, waitingSessionIds = waiting)
    }
}

typealias SessionUiState = SessionState
