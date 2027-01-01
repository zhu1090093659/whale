package dev.dsh.whale.ui.session



import dev.dsh.whale.session.DeepLink
import dev.dsh.whale.session.model.AgentPreset
import dev.dsh.whale.session.model.AgentPresetRoster
import dev.dsh.whale.session.model.KnownWorkspace
import dev.dsh.whale.session.model.Workspace
import dev.dsh.whale.session.model.normalizeWorkspacePath
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.AttachmentLimits
import dev.dsh.whale.session.model.AttachmentRejection
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.InjectedContext
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.OffloadedImages
import dev.dsh.whale.session.model.PendingInbox
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.RemoteQuestion
import dev.dsh.whale.session.model.Roster
import dev.dsh.whale.session.model.RosterEmpty
import dev.dsh.whale.session.model.RosterFilters
import dev.dsh.whale.session.model.RosterGrouping
import dev.dsh.whale.session.model.RosterOrdering
import dev.dsh.whale.session.model.RosterQuery
import dev.dsh.whale.session.model.RosterRender
import dev.dsh.whale.session.model.RosterRow
import dev.dsh.whale.session.model.RosterScope
import dev.dsh.whale.session.model.RosterSectionHeader
import dev.dsh.whale.session.model.SessionStrings
import dev.dsh.whale.session.model.SlashCommandCatalog
import dev.dsh.whale.session.model.SlashCommandItem
import dev.dsh.whale.session.model.StepTiming
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.session.model.TokenUsage
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.TopicThreadAnchors
import dev.dsh.whale.session.model.TopicThreadPlacement
import dev.dsh.whale.session.model.UsageBalance
import dev.dsh.whale.session.model.UsageBalanceRefusalCode
import dev.dsh.whale.session.model.TranscriptGap
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.session.model.UISurface
import dev.dsh.whale.session.model.UsageCard
import dev.dsh.whale.session.model.UsageTotals
import dev.dsh.whale.session.store.SessionState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure state and presentation rules for the session UI. Kept free of Android and Compose imports for JVM tests. */
enum class SessionAdaptiveLayout {
    NARROW,
    WIDE,
    ;

    companion object {
        const val WIDE_BREAKPOINT_DP = 840f

        fun forWidth(widthDp: Float): SessionAdaptiveLayout =
            if (widthDp >= WIDE_BREAKPOINT_DP) WIDE else NARROW
    }
}

enum class ContextBlockMode(val label: String) {
    FOLDED("Folded"),
    SUMMARY_ONLY("Summary"),
    HIDDEN("Hidden"),
    ;

    val drawsSurface: Boolean get() = this != HIDDEN
    val allowsBody: Boolean get() = this == FOLDED
    val showsChevron: Boolean get() = this == FOLDED

    fun secondaryLine(context: InjectedContext): String? = when (this) {
        FOLDED -> context.summary
        SUMMARY_ONLY -> context.previewLine().ifEmpty { null }
        HIDDEN -> null
    }

    companion object {
        fun fromLabel(label: String?): ContextBlockMode = entries.firstOrNull { it.label == label } ?: FOLDED
    }
}

fun InjectedContext.previewLine(): String =
    body.lineSequence().map { line -> line.trim().replace(WHITESPACE, " ") }.firstOrNull { it.isNotEmpty() }.orEmpty()

private val WHITESPACE = Regex("\\s+")

// ---------- Roster ----------

data class SessionRosterFilter(
    val needle: String = "",
    val runningOnly: Boolean = false,
    val waitingOnly: Boolean = false,
    val grouping: RosterGrouping = RosterGrouping.WORKSPACE_TREE,
    val ordering: RosterOrdering = RosterOrdering.RECENT,
    val hideBlank: Boolean = false,
    val hideSubagent: Boolean = true,
    val manualOrder: List<String> = emptyList(),
    val collapsedSections: Set<String> = emptySet(),
    val collapsedParents: Set<String> = emptySet(),
) {
    val toQuery: RosterQuery
        get() = RosterQuery(
            needle = needle,
            runningOnly = runningOnly,
            filters = RosterFilters(hideBlank = hideBlank, hideSubagent = hideSubagent),
            grouping = grouping,
            ordering = ordering,
            manualOrder = manualOrder,
        )

    fun toggleSection(sectionId: String): SessionRosterFilter = copy(
        collapsedSections = if (sectionId in collapsedSections) collapsedSections - sectionId else collapsedSections + sectionId,
    )

    fun toggleParent(parentId: String): SessionRosterFilter = copy(
        collapsedParents = if (parentId in collapsedParents) collapsedParents - parentId else collapsedParents + parentId,
    )

    /** Tree mode is meaningful only when its child rows are visible; preserve an explicit later filter choice. */
    fun withGrouping(value: RosterGrouping): SessionRosterFilter = copy(
        grouping = value,
        hideSubagent = if (value == RosterGrouping.WORKSPACE_TREE && grouping != value) false else hideSubagent,
    )

    val scope: RosterScope
        get() = RosterScope(
            grouping = grouping,
            ordering = ordering,
            hideBlank = hideBlank,
            hideSubagent = hideSubagent,
            manualOrder = manualOrder,
            collapsedSections = collapsedSections,
            collapsedParents = collapsedParents,
        )

    companion object {
        fun fromScope(scope: RosterScope): SessionRosterFilter = SessionRosterFilter(
            grouping = scope.grouping,
            ordering = scope.ordering,
            hideBlank = scope.hideBlank,
            hideSubagent = scope.hideSubagent,
            manualOrder = scope.manualOrder,
            collapsedSections = scope.collapsedSections,
            collapsedParents = scope.collapsedParents,
        )
    }
}

data class RosterDisplayGroup(
    val id: String,
    val header: RosterSectionHeader,
    val totalRows: Int,
    val isOpen: Boolean,
    val rows: List<RosterRow>,
    val parentIds: Set<String>,
)

data class RosterListSnapshot(
    val groups: List<RosterDisplayGroup>,
    val displayedIds: List<String>,
    val positions: Map<String, Int>,
    val flatCount: Int,
    val totalMatchingRows: Int,
    val empty: RosterEmpty?,
    val inbox: PendingInbox,
)

fun buildRosterSnapshot(state: SessionState, filter: SessionRosterFilter): RosterListSnapshot {
    val run = state.sessionRun()
    val inbox = state.pendingInbox(run).let { raw ->
        if (!filter.hideSubagent) raw else {
            raw.copy(runningCount = state.sessions.count { !it.isSubagent && it.archived != true && run.isRunning(it.id) })
        }
    }
    val rows = state.rosterSessions(run, inbox)
    val rawSections = state.rosterSections(filter.toQuery, run, inbox, rows)
    val groups = rawSections.mapNotNull { section ->
        val matching = if (filter.waitingOnly) waitingTreeRows(section.rows) else section.rows
        if (matching.isEmpty()) return@mapNotNull null
        val isOpen = section.id !in filter.collapsedSections
        val parentIds = matching.mapIndexedNotNull { index, row ->
            val next = matching.getOrNull(index + 1)
            if (next != null && next.depth > row.depth) row.id else null
        }.toSet()
        val visible = if (isOpen) visibleTreeRows(matching, filter.collapsedParents) else emptyList()
        RosterDisplayGroup(
            id = section.id,
            header = section.header,
            totalRows = matching.count { it.depth == 0 },
            isOpen = isOpen,
            rows = visible,
            parentIds = parentIds,
        )
    }
    val flat = groups.flatMap { it.rows }
    val sessionsEmpty = rows.none { !filter.hideSubagent || !it.isSubagent }
    val empty = if (groups.isEmpty()) {
        RosterRender.empty(sessionsEmpty = sessionsEmpty, isLive = state.isLive, rosterAsked = state.rosterAsked || state.rosterLoading)
    } else {
        null
    }
    return RosterListSnapshot(
        groups = groups,
        displayedIds = flat.map { it.id },
        positions = flat.mapIndexed { index, row -> row.id to index }.toMap(),
        flatCount = flat.size,
        totalMatchingRows = groups.sumOf { it.totalRows },
        empty = empty,
        inbox = inbox,
    )
}

/** Keeps waiting rows plus their ancestor chain so tree depth and drill-down stay intact. */
private fun waitingTreeRows(rows: List<RosterRow>): List<RosterRow> {
    val keep = BooleanArray(rows.size)
    val stack = ArrayList<Int>()
    for (i in rows.indices) {
        while (stack.isNotEmpty() && rows[stack.last()].depth >= rows[i].depth) stack.removeAt(stack.lastIndex)
        if (rows[i].waitingOnYou) {
            keep[i] = true
            for (ancestor in stack) keep[ancestor] = true
        }
        stack.add(i)
    }
    return rows.filterIndexed { index, _ -> keep[index] }
}

/** Hides descendants of collapsed parent rows while keeping sibling rows at the same or shallower depth. */
fun visibleTreeRows(rows: List<RosterRow>, collapsedParents: Set<String>): List<RosterRow> {
    if (collapsedParents.isEmpty()) return rows
    val out = ArrayList<RosterRow>(rows.size)
    var collapsedDepth: Int? = null
    for (row in rows) {
        val active = collapsedDepth
        if (active != null) {
            if (row.depth > active) continue
            collapsedDepth = null
        }
        out += row
        if (row.id in collapsedParents) collapsedDepth = row.depth
    }
    return out
}

fun canReorderRoster(filter: SessionRosterFilter): Boolean =
    filter.grouping == RosterGrouping.SINGLE &&
        filter.ordering == RosterOrdering.MANUAL &&
        !filter.waitingOnly &&
        !filter.runningOnly &&
        filter.needle.isBlank()

/** Moves a visible row and splices the new order back into manualOrder without dropping hidden ids. */
fun moveRosterRow(
    manualOrder: List<String>,
    visibleIds: List<String>,
    fromIndex: Int,
    toIndex: Int,
): List<String> {
    if (fromIndex !in visibleIds.indices || toIndex !in visibleIds.indices || fromIndex == toIndex) return manualOrder
    val moved = visibleIds.toMutableList()
    val item = moved.removeAt(fromIndex)
    moved.add(toIndex, item)
    return Roster.spliced(manualOrder, moved)
}

fun archivedSessions(state: SessionState): List<dev.dsh.whale.session.model.RemoteSession> =
    state.sessions.filter { it.archived == true && !it.isSubagent }.sortedByDescending { it.updatedAt }

// ---------- Slash commands ----------

data class SlashGroup(val heading: String, val items: List<SlashCommandItem>)

fun slashQuery(text: String, commandsAvailable: Boolean): String? {
    if (!commandsAvailable || !text.startsWith("/")) return null
    val term = text.drop(1)
    return if (term.any { it == ' ' || it == '\n' || it == '\r' || it == '\t' }) null else term
}

fun allSlashGroups(catalog: SlashCommandCatalog?): List<SlashGroup> {
    if (catalog == null) return emptyList()
    val groups = ArrayList<SlashGroup>()
    if (catalog.commands.isNotEmpty()) groups += SlashGroup(SlashCommandItem.Kind.Command.heading, catalog.commands)
    if (catalog.skills.isNotEmpty()) groups += SlashGroup(SlashCommandItem.Kind.Skill.heading, catalog.skills)
    val otherOrder = LinkedHashMap<String, MutableList<SlashCommandItem>>()
    for (item in catalog.others) {
        otherOrder.getOrPut(item.kind.heading) { ArrayList() }.add(item)
    }
    for ((heading, items) in otherOrder) groups += SlashGroup(heading, items)
    return groups
}

fun slashGroups(catalog: SlashCommandCatalog?, query: String): List<SlashGroup> {
    val all = allSlashGroups(catalog)
    if (query.isEmpty()) return all
    return all.mapNotNull { group ->
        val items = group.items.filter {
            it.name.contains(query, ignoreCase = true) || it.line.contains(query, ignoreCase = true)
        }
        if (items.isEmpty()) null else group.copy(items = items)
    }
}

fun completeSlashText(current: String, item: SlashCommandItem, activeQuery: String?): String = when {
    activeQuery != null -> item.line + " "
    current.isEmpty() || current.endsWith(" ") || current.endsWith("\n") -> current + item.line
    else -> "$current ${item.line}"
}

// ---------- Questions ----------

data class QuestionFormState(
    val picked: Map<String, Set<String>> = emptyMap(),
    val typed: Map<String, String> = emptyMap(),
    val skipped: Set<String> = emptySet(),
    val step: Int = 0,
) {
    fun toggleOption(question: RemoteQuestion, label: String): QuestionFormState {
        val current = picked[question.id].orEmpty()
        val next = if (question.multiSelect) {
            if (label in current) current - label else current + label
        } else {
            setOf(label)
        }
        val nextTyped = if (!question.multiSelect) typed - question.id else typed
        return copy(
            picked = picked + (question.id to next),
            typed = nextTyped,
            skipped = skipped - question.id,
        )
    }

    fun setTyped(question: RemoteQuestion, text: String): QuestionFormState {
        val nextSkipped = if (text.isNotEmpty()) skipped - question.id else skipped
        val nextPicked = if (!question.multiSelect && text.isNotEmpty()) picked - question.id else picked
        return copy(typed = typed + (question.id to text), skipped = nextSkipped, picked = nextPicked)
    }

    fun skip(question: RemoteQuestion): QuestionFormState = copy(
        picked = picked + (question.id to emptySet()),
        typed = typed + (question.id to ""),
        skipped = skipped + question.id,
    )

    fun orderedPicks(question: RemoteQuestion): List<String> {
        val set = picked[question.id].orEmpty()
        return question.options.map { it.label }.filter { it in set }
    }

    fun answer(forQuestion: RemoteQuestion): QuestionAnswer? {
        if (forQuestion.id in skipped) return QuestionAnswer(id = forQuestion.id)
        val text = typed[forQuestion.id].orEmpty().trim()
        val chosen = orderedPicks(forQuestion)
        if (forQuestion.multiSelect) {
            if (chosen.isEmpty() && text.isEmpty()) return null
            return QuestionAnswer(id = forQuestion.id, selected = chosen, custom = text.ifEmpty { null })
        }
        if (text.isNotEmpty()) return QuestionAnswer(id = forQuestion.id, selected = emptyList(), custom = text)
        if (chosen.isEmpty()) return null
        return QuestionAnswer(id = forQuestion.id, selected = chosen, custom = null)
    }

    fun isAnswered(question: RemoteQuestion): Boolean = answer(question) != null

    fun isComplete(request: QuestionRequest): Boolean =
        request.questions.isNotEmpty() && request.questions.all { isAnswered(it) }

    fun buildAnswers(request: QuestionRequest): List<QuestionAnswer>? =
        if (isComplete(request)) request.questions.mapNotNull { answer(it) } else null

    fun moveTo(target: Int, request: QuestionRequest): QuestionFormState {
        val last = (request.questions.size - 1).coerceAtLeast(0)
        return copy(step = target.coerceIn(0, last))
    }
}

fun findQuestionRequestIndex(questions: List<QuestionRequest>, key: String): Int {
    val exact = questions.indexOfFirst { it.key == key }
    if (exact >= 0) return exact
    return questions.indexOfFirst { it.callID == key }
}

fun approvalDecisionAllowed(decision: String): Boolean = decision in ApprovalPrompt.DECISIONS

// ---------- Deep links ----------

sealed interface DeepLinkLanding {
    data object ShowRoster : DeepLinkLanding
    data class OpenSession(val sessionId: String, val focusQuestionKey: String? = null) : DeepLinkLanding
    data class OpenCreate(val workspace: String?, val preset: String?) : DeepLinkLanding
    data class OpenShareDraft(val draftId: String) : DeepLinkLanding
    data class ShowRunning(val focus: String?) : DeepLinkLanding
}

fun planDeepLink(link: DeepLink): DeepLinkLanding = when (link) {
    DeepLink.Root -> DeepLinkLanding.ShowRoster
    is DeepLink.Session -> DeepLinkLanding.OpenSession(link.id)
    is DeepLink.New -> DeepLinkLanding.OpenCreate(link.workspace, link.preset)
    is DeepLink.Answer -> DeepLinkLanding.OpenSession(link.sessionId, link.key)
    is DeepLink.Send -> DeepLinkLanding.OpenShareDraft(link.draft)
    is DeepLink.Running -> DeepLinkLanding.ShowRunning(link.focus)
}

// ---------- Share drafts ----------

data class ShareFileInput(val name: String, val mediaType: String, val bytes: ByteArray?) {
    override fun equals(other: Any?): Boolean = other is ShareFileInput &&
        name == other.name && mediaType == other.mediaType &&
        (if (bytes == null || other.bytes == null) bytes === other.bytes else bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = (name.hashCode() * 31 + mediaType.hashCode()) * 31 + (bytes?.contentHashCode() ?: 0)
}

data class ShareAttachmentPlan(val attachments: List<DraftAttachment>, val failures: List<String>) {
    val isUsable: Boolean get() = failures.isEmpty()
}

/**
 * Converts shared files into draft attachments atomically: any unreadable or refused file rejects the whole set,
 * so a shared draft never silently loses an image. Combined base64 frame size is checked via AttachmentLimits.
 */
/** Localizable refusal copy; composables pass the localized set. The file name fills the placeholder. */
data class ShareAttachmentWords(
    val unreadable: String = "“%1\$s” could not be read from the share container.",
    val unsupported: String = "“%1\$s” isn't a supported image. Attach a PNG, JPEG, WebP or GIF image.",
    val empty: String = "“%1\$s” is empty. Pick another image.",
)

fun planShareAttachments(files: List<ShareFileInput>, text: String = "", words: ShareAttachmentWords = ShareAttachmentWords()): ShareAttachmentPlan {
    val failures = ArrayList<String>()
    val drafts = ArrayList<DraftAttachment>()
    for (file in files) {
        val bytes = file.bytes
        if (bytes == null) {
            failures += words.unreadable.format(file.name)
            continue
        }
        val media = file.mediaType.lowercase(Locale.ROOT)
        val draft = DraftAttachment(mediaType = media, data = bytes, name = file.name)
        val rejection = when {
            !AttachmentLimits.isSupported(media) -> words.unsupported.format(file.name)
            bytes.isEmpty() -> words.empty.format(file.name)
            else -> AttachmentLimits.perAttachmentRefusal(draft)?.message
        }
        if (rejection != null) {
            failures += rejection
        } else {
            drafts += draft
        }
    }
    if (failures.isEmpty()) {
        try {
            AttachmentLimits.validate(drafts, text)
        } catch (e: AttachmentRejection) {
            failures += e.message ?: SessionStrings.ATTACHMENT_FRAME_TOO_LARGE
        }
    }
    return ShareAttachmentPlan(if (failures.isEmpty()) drafts else emptyList(), failures)
}

// ---------- Transcript timeline, turns, and usage ----------

/** A refused balance is only an error when it is not merely the route's normal unsupported state. */
fun showsUsageBalanceError(balance: UsageBalance?): Boolean =
    balance is UsageBalance.Unsupported && balance.refusal.code != UsageBalanceRefusalCode.NOT_DEEPSEEK_ROUTE

sealed interface TimelineItem {
    val key: String

    data class Row(
        val item: TranscriptItem,
        val thread: SubagentThread? = null,
        val threadExpanded: Boolean = false,
        val threadNotice: String? = null,
        val waitsForTurn: Boolean = false,
    ) : TimelineItem {
        override val key: String get() = (if (waitsForTurn) "queued/" else "row/") + item.id
    }

    data class TopicHead(val placement: TopicThreadPlacement) : TimelineItem {
        override val key: String get() = "topic/" + placement.thread.id
    }

    data class Subagent(
        val thread: SubagentThread,
        val expanded: Boolean,
        val notice: String?,
    ) : TimelineItem {
        override val key: String get() = "subagent/" + thread.childId
    }

    data class Surface(val surface: UISurface) : TimelineItem {
        override val key: String get() = "ui/" + surface.key
    }

    data class Gap(val gap: TranscriptGap) : TimelineItem {
        override val key: String get() = "transcript-gap"
    }
}

fun threadMapByCallId(threads: List<SubagentThread>): Map<String, SubagentThread> {
    val map = HashMap<String, SubagentThread>()
    for (thread in threads) {
        val callId = thread.callId
        if (!callId.isNullOrEmpty() && !map.containsKey(callId)) map[callId] = thread
    }
    return map
}

fun orphanUiSurfaces(
    sessionId: String,
    candidates: Collection<UISurface>,
    rows: List<TranscriptItem>,
): List<UISurface> {
    val byCall = LinkedHashMap<String, UISurface>()
    for (surface in candidates) {
        if (surface.sessionId == sessionId && surface.callId.isNotEmpty() && surface.state == UISurface.State.OPEN) {
            if (!byCall.containsKey(surface.callId)) byCall[surface.callId] = surface
        }
    }
    if (byCall.isEmpty()) return emptyList()
    val drawn = HashSet<String>()
    for (row in rows) {
        if ((row.card?.name == "ui.present" || row.toolName == "ui.present") && row.callId in byCall) {
            drawn += row.callId
        }
    }
    return byCall.values.filter { it.callId !in drawn }.sortedBy { it.key }
}

fun buildTimelineItems(
    state: SessionState,
    sessionId: String,
    rememberedSurfaces: Collection<UISurface> = emptyList(),
): List<TimelineItem> {
    val placements = TopicThreadAnchors.place(state.topicThreads.forParent(sessionId), state.transcript)
    val anchoredPairs = placements.mapNotNull { placement ->
        val idx = placement.afterRowIndex
        if (idx != null && idx in state.transcript.indices) idx to placement else null
    }
    val anchored = anchoredPairs.groupBy({ it.first }, { it.second })
    val threadByCall = threadMapByCallId(state.threads.threads)
    val out = ArrayList<TimelineItem>()
    state.transcript.forEachIndexed { index, row ->
        val thread = threadByCall[row.callId]
        out += TimelineItem.Row(
            item = row,
            thread = thread,
            threadExpanded = thread?.let { state.threads.isExpanded(it.childId) } ?: false,
            threadNotice = thread?.let { state.threadNotices[it.childId] },
        )
        for (placement in anchored[index].orEmpty()) out += TimelineItem.TopicHead(placement)
    }
    for (row in state.queuedBehindTurn) {
        out += TimelineItem.Row(item = row, waitsForTurn = true)
    }
    for (placement in TopicThreadAnchors.trailing(placements)) {
        out += TimelineItem.TopicHead(placement)
    }
    for (thread in state.unanchoredThreads) {
        out += TimelineItem.Subagent(
            thread = thread,
            expanded = state.threads.isExpanded(thread.childId),
            notice = state.threadNotices[thread.childId],
        )
    }
    val liveByKey = LinkedHashMap<String, UISurface>()
    for (surface in rememberedSurfaces) if (surface.sessionId == sessionId) liveByKey[surface.key] = surface
    for (surface in state.uiSurfaces.values) if (surface.sessionId == sessionId) liveByKey[surface.key] = surface
    for (surface in orphanUiSurfaces(sessionId, liveByKey.values, state.transcript)) {
        out += TimelineItem.Surface(surface)
    }
    state.transcriptGap?.let { out += TimelineItem.Gap(it) }
    return out
}

/** Where a process row (thinking, tool call, injected note) sits in its run, so a run draws as one block. */
enum class RunEdge(val opens: Boolean, val closes: Boolean) {
    SINGLE(true, true), FIRST(true, false), MIDDLE(false, false), LAST(false, true)
}

/** A user-role row nobody typed: host reminders, state anchors, tool relays. Shown as a folded note, not as speech. */
fun isMachineNote(item: TranscriptItem): Boolean = when (item.kind) {
    TranscriptItem.Kind.USER -> item.author == TranscriptItem.Author.HOST || item.author == TranscriptItem.Author.TOOL
    TranscriptItem.Kind.TOOL_CALL, TranscriptItem.Kind.TOOL_RESULT -> true
    else -> false
}

private fun isProcessRow(entry: TimelineItem): Boolean {
    val row = entry as? TimelineItem.Row ?: return false
    val item = row.item
    if (row.waitsForTurn || item.task != null || item.jobNotice != null || item.delivery != null) return false
    if (item.attachmentList.isNotEmpty() || item.fileAttachments.isNotEmpty()) return false
    // Older cached rows have only the offload placeholder; it is still a picture, not host boilerplate.
    if (OffloadedImages.hasImages(item.text)) return false
    if (item.card != null) return item.card.name != "ui.present"
    return item.kind == TranscriptItem.Kind.REASONING || isMachineNote(item) || InjectedContext.isInjected(item.text, item.sourceKind)
}

/** Edge per entry, null for entries that are not process rows. A subagent thread hangs below its call, so it closes the run. */
fun runEdges(entries: List<TimelineItem>): List<RunEdge?> {
    val process = entries.map { isProcessRow(it) }
    return entries.indices.map { index ->
        if (!process[index]) return@map null
        val opens = index == 0 || !process[index - 1] || (entries[index - 1] as? TimelineItem.Row)?.thread != null
        val closes = index == entries.lastIndex || !process[index + 1] || (entries[index] as? TimelineItem.Row)?.thread != null
        RunEdge.entries.first { it.opens == opens && it.closes == closes }
    }
}

/** Only the newest unfinished phase of a live turn may animate. A missing tool result is not proof of work. */
data class ToolRunGroup(val key: String, val members: List<TimelineItem.Row>, val running: Boolean) {
    val expansionKey: String = members.firstOrNull { it.item.callId.isNotEmpty() }
        ?.let { "call/${it.item.callId}" } ?: key
    val toolCount: Int get() = members.count { it.item.card != null }

    // A thought can acquire its first call ID later; a snapshot can then replace every row ID.
    fun isExpanded(choices: Map<String, Boolean>): Boolean = choices[expansionKey] ?: choices[key] ?: running

    fun setExpanded(choices: MutableMap<String, Boolean>, expanded: Boolean) {
        choices[key] = expanded
        choices[expansionKey] = expanded
    }
}

data class ActivityLayout(val groups: List<ToolRunGroup>, val liveKeys: Set<String>) {
    fun displayItem(row: TimelineItem.Row): TranscriptItem =
        if (row.item.streaming && row.key !in liveKeys) row.item.copy(streaming = false) else row.item
}

fun activityLayout(
    entries: List<TimelineItem>,
    turnActive: Boolean,
    questionCalls: Set<String> = emptySet(),
): ActivityLayout {
    // Assistant prose is always chat content. Only live process rows in the current unfinished phase animate.
    val live = HashSet<String>()
    var tail = turnActive
    var turn: Int? = null
    for (row in entries.asReversed()) {
        if (row !is TimelineItem.Row || row.waitsForTurn || row.item.delivery != null) continue
        val item = row.item
        if ((turn != null && item.turn != null && turn != item.turn) ||
            (item.kind == TranscriptItem.Kind.USER && item.author == TranscriptItem.Author.PERSON)) {
            tail = false
        }
        turn = item.turn ?: turn
        if (tail && (item.streaming || item.card?.status == ToolCard.Status.RUNNING)) live += row.key
        if (item.kind == TranscriptItem.Kind.ASSISTANT) tail = false
    }

    val groups = ArrayList<ToolRunGroup>()
    val current = ArrayList<TimelineItem.Row>()
    var groupTurn: Int? = null
    fun flush() {
        if (current.isEmpty()) return
        groups += ToolRunGroup(current.first().key, current.toList(), current.any { it.key in live })
        current.clear()
        groupTurn = null
    }
    for (entry in entries) {
        if (entry !is TimelineItem.Row || entry.thread != null || !isProcessRow(entry)) {
            flush()
            continue
        }
        val item = entry.item
        if (item.card?.name == "ask_user_question" && (item.callId in questionCalls ||
                (item.card.status == ToolCard.Status.RUNNING && questionCalls.isNotEmpty()))) {
            flush()
            continue
        }
        if (groupTurn != null && item.turn != null && groupTurn != item.turn) flush()
        groupTurn = item.turn ?: groupTurn
        current += entry
    }
    flush()
    return ActivityLayout(groups, live)
}

/** The last reply of each turn. Only these keep their action row in view; every other message reveals it on a tap. */
fun replyEnds(entries: List<TimelineItem>): Set<String> {
    val out = HashSet<String>()
    var open = true
    for (entry in entries.asReversed()) {
        val item = (entry as? TimelineItem.Row)?.item ?: continue
        if (item.kind == TranscriptItem.Kind.USER && item.author == TranscriptItem.Author.PERSON) open = true
        else if (item.kind == TranscriptItem.Kind.ASSISTANT && open) {
            out += entry.key
            open = false
        }
    }
    return out
}

data class TurnAnchor(val ordinal: Int, val rowIndex: Int, val rowId: String)

/** Resolves null turn numbers to their next explicit turn (iOS TurnAnchors semantics) and groups by turn key. */
fun resolvedTurnKeys(rows: List<TranscriptItem>): List<Int> {
    if (rows.isEmpty()) return emptyList()
    if (rows.none { it.turn != null }) return List(rows.size) { 0 }
    val keys = rows.map { it.turn }.toMutableList()
    var upcoming: Int? = null
    for (index in keys.indices.reversed()) {
        val value = keys[index]
        if (value != null) upcoming = value else keys[index] = upcoming
    }
    var previous: Int? = null
    return keys.map { key ->
        if (key != null) {
            previous = key
            key
        } else {
            val next = (previous ?: -1) + 1
            previous = next
            next
        }
    }
}

fun buildTurnAnchors(rows: List<TranscriptItem>): List<TurnAnchor> {
    if (rows.isEmpty()) return emptyList()
    val keys = resolvedTurnKeys(rows)
    val out = ArrayList<TurnAnchor>()
    for (index in rows.indices) {
        if (index == 0 || keys[index - 1] != keys[index]) {
            out += TurnAnchor(ordinal = out.size, rowIndex = index, rowId = rows[index].id)
        }
    }
    return out
}

fun currentTurnAnchor(rowId: String, rows: List<TranscriptItem>, anchors: List<TurnAnchor>): TurnAnchor? {
    val rowIndex = rows.indexOfFirst { it.id == rowId }
    if (rowIndex < 0) return null
    return anchors.lastOrNull { it.rowIndex <= rowIndex } ?: anchors.firstOrNull()
}

fun turnExcerpts(rows: List<TranscriptItem>, anchors: List<TurnAnchor>): Map<String, String> {
    if (rows.isEmpty() || anchors.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    var anchorIndex = 0
    var current: TurnAnchor? = null
    var personText: String? = null
    var anyText: String? = null
    for (rowIndex in rows.indices) {
        if (anchorIndex < anchors.size && anchors[anchorIndex].rowIndex == rowIndex) {
            current?.let { result[it.rowId] = personText ?: anyText.orEmpty() }
            current = anchors[anchorIndex]
            personText = null
            anyText = null
            anchorIndex += 1
        }
        if (personText != null) continue
        val row = rows[rowIndex]
        if (anyText != null && row.author != TranscriptItem.Author.PERSON) continue
        val trimmed = row.displayText.take(240).trim()
        if (trimmed.isEmpty()) continue
        if (anyText == null) anyText = trimmed
        if (row.author == TranscriptItem.Author.PERSON) personText = trimmed
    }
    current?.let { result[it.rowId] = personText ?: anyText.orEmpty() }
    return result
}

fun formatElapsed(millis: Long?): String? {
    if (millis == null || millis < 0) return null
    val total = millis / 1000L
    if (total < 60L) return "${total}s"
    val minutes = total / 60L
    if (minutes < 60L) return if (total % 60L == 0L) "${minutes}m" else "${minutes}m ${total % 60L}s"
    val hours = minutes / 60L
    return if (minutes % 60L == 0L) "${hours}h" else "${hours}h ${minutes % 60L}m"
}

/** Display words, English by default; composables pass the localized set. Counts replace "%d". */
data class RelativeTimeWords(
    val now: String = "just now",
    val minutes: String = "%dm ago",
    val hours: String = "%dh ago",
    val days: String = "%dd ago",
)

data class UsageWords(
    val turns: String = "%d turns",
    val steps: String = "%d steps",
    val cached: String = "%d%% cached",
    val context: String = "ctx %s",
)

fun formatRelativeTime(epochMs: Double?, nowMs: Long = System.currentTimeMillis(), words: RelativeTimeWords = RelativeTimeWords()): String? {
    if (epochMs == null || epochMs <= 0.0) return null
    val stamp = epochMs.toLong()
    val diffSec = ((nowMs - stamp) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 45L -> words.now
        diffSec < 3_600L -> words.minutes.format(diffSec / 60L)
        diffSec < 86_400L -> words.hours.format(diffSec / 3_600L)
        diffSec < 604_800L -> words.days.format(diffSec / 86_400L)
        else -> Instant.ofEpochMilli(stamp).atZone(ZoneId.systemDefault()).toLocalDate().format(DATE_FORMAT)
    }
}

private val DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)

fun usageLineText(totals: UsageTotals, words: UsageWords = UsageWords()): String {
    val parts = ArrayList<String>()
    val work = ArrayList<String>()
    if (totals.turnCount > 0) work += words.turns.format(totals.turnCount)
    if (totals.stepCount > 0) work += words.steps.format(totals.stepCount)
    if (work.isEmpty()) {
        totals.turn?.let { work += "turn $it" }
        totals.step?.let { work += "step $it" }
    }
    totals.tokensPerSecond?.let { work += "${Math.round(it)} tok/s" }
    if (work.isNotEmpty()) parts += work.joinToString(" · ")
    totals.cumulativeTokens?.let { total ->
        val share = totals.cacheShare?.let { " · " + words.cached.format(Math.round(it * 100.0).toInt()) }.orEmpty()
        parts += "${SessionStrings.tokens(total.toLong())} tok$share"
    }
    totals.contextTokens?.let { parts += words.context.format(SessionStrings.tokens(it.toLong())) }
    return if (parts.isEmpty()) "—" else parts.joinToString(" · ")
}

fun rowUsageText(usage: TokenUsage?, totalTokens: Int?, timing: StepTiming?, step: Int?): String? {
    val parts = ArrayList<String>()
    val counted = usage?.countedTotal ?: totalTokens
    counted?.let { parts += "${SessionStrings.tokens(it.toLong())} tok" }
    usage?.inputTokens?.let { parts += "in ${SessionStrings.tokens(it.toLong())}" }
    usage?.outputTokens?.let { parts += "out ${SessionStrings.tokens(it.toLong())}" }
    usage?.cacheReadTokens?.takeIf { it > 0 }?.let { parts += "cache ${SessionStrings.tokens(it.toLong())}" }
    if (timing != null && timing.completedAt > timing.firstTokenAt && timing.firstTokenAt > 0) {
        val outTokens = usage?.outputTokens
        if (outTokens != null && outTokens > 0) {
            val seconds = (timing.completedAt - timing.firstTokenAt) / 1_000.0
            if (seconds > 0) parts += "${Math.round(outTokens / seconds)} tok/s"
        }
    }
    step?.let { parts += "step $it" }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

fun usageCardFor(state: SessionState): UsageCard {
    val totals = state.transcriptUsage.takeIf { !it.isEmpty } ?: state.usage
    return UsageCard.build(totals, state.usageContext, state.usageBalance, state.lowBalanceThreshold, state.usageStats)
}

// ---------- Composer control rules ----------

object ComposerControlRules {
    fun canSend(state: SessionState, sessionId: String?, text: String, hasAttachments: Boolean, sending: Boolean): Boolean =
        !sending && sessionId != null && (text.trim().isNotEmpty() || hasAttachments)

    fun attachmentsEnabled(state: SessionState, sending: Boolean): Boolean = !state.turnRunning && !sending

    fun permissionWritable(state: SessionState, saving: Boolean): Boolean =
        !saving && state.isLiveAndPaired && !state.turnRunning && !state.permissionSupport.isRefused && state.permissions != null

    fun modelWritable(state: SessionState, saving: Boolean): Boolean =
        !saving && state.isLiveAndPaired && !state.modelSupport.isRefused && state.models != null

    fun effortWritable(state: SessionState, saving: Boolean): Boolean =
        modelWritable(state, saving) && !state.effortSaveSupport.isRefused

    /** Null until the host has answered; the composer then shows the control's own name. */
    fun permissionChipLabel(state: SessionState): String? =
        if (!state.permissionSupport.isRefused) state.permissions?.current?.displayName else null

    fun modelChipLabel(state: SessionState): String? {
        val catalog = state.models ?: return null
        if (state.modelSupport.isRefused) return null
        val effort = catalog.currentEffortName
        return if (effort.isNullOrBlank()) catalog.current.shortName else "${catalog.current.shortName} · $effort"
    }
}

fun createChoices(
    workspaces: List<Workspace>,
    sessions: List<dev.dsh.whale.session.model.RemoteSession>,
    knownWorkspaces: List<KnownWorkspace> = emptyList(),
    registryLoaded: Boolean = workspaces.isNotEmpty(),
): List<CreateWorkspaceOption> {
    val byPath = LinkedHashMap<String, CreateWorkspaceOption>()
    fun putIfAbsent(option: CreateWorkspaceOption) {
        val key = normalizeWorkspacePath(option.path)
        if (key.isNotEmpty() && key !in byPath) byPath[key] = option
    }
    // Every registered workspace is selectable regardless of whether it still has unarchived sessions.
    for (ws in workspaces) {
        val path = ws.path.trim()
        if (path.isEmpty()) continue
        putIfAbsent(
            CreateWorkspaceOption(
                id = ws.id,
                path = path,
                workspaceId = ws.id,
                title = ws.title.trim().takeIf { it.isNotEmpty() } ?: (Roster.workspaceShortName(path) ?: path),
                detail = path,
            ),
        )
    }
    // A successful response, even an empty one, supersedes remembered directories and session cwd.
    if (registryLoaded) return byPath.values.toList()
    for (known in knownWorkspaces) {
        val path = known.path.trim()
        if (path.isEmpty()) continue
        val wsId = known.id?.takeIf { it.isNotBlank() }
        putIfAbsent(
            CreateWorkspaceOption(
                id = wsId ?: "cwd:$path",
                path = path,
                workspaceId = wsId,
                title = known.title?.trim()?.takeIf { it.isNotEmpty() } ?: (Roster.workspaceShortName(path) ?: path),
                detail = path,
            ),
        )
    }
    // Directories that are not registered workspaces still appear as cwd choices, most recent session first.
    for (session in sessions.sortedByDescending { it.updatedAt }) {
        val path = session.workspacePath?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        if (normalizeWorkspacePath(path) in byPath) continue
        putIfAbsent(
            CreateWorkspaceOption(
                id = "cwd:$path",
                path = path,
                workspaceId = null,
                title = Roster.workspaceShortName(path) ?: path,
                detail = path,
            ),
        )
    }
    return byPath.values.toList()
}

data class CreateWorkspaceOption(
    val id: String,
    val path: String,
    val workspaceId: String?,
    val title: String,
    val detail: String?,
)

fun resolveSeedWorkspace(
    options: List<CreateWorkspaceOption>,
    seed: String?,
    recentPath: String?,
    rememberedKey: String? = null,
): CreateWorkspaceOption? {
    if (!seed.isNullOrBlank()) {
        options.firstOrNull { it.id == seed || normalizeWorkspacePath(it.path) == normalizeWorkspacePath(seed) }?.let { return it }
        return CreateWorkspaceOption(id = seed.trim(), path = seed.trim(), workspaceId = null, title = Roster.workspaceShortName(seed) ?: seed.trim(), detail = seed.trim())
    }
    if (!rememberedKey.isNullOrBlank()) {
        options.firstOrNull { it.id == rememberedKey || it.path == rememberedKey }?.let { return it }
    }
    return options.firstOrNull { recentPath != null && normalizeWorkspacePath(it.path) == normalizeWorkspacePath(recentPath) } ?: options.firstOrNull()
}

/** Preset shown on the top selector: the picked usable preset, else the host default, else the first usable preset. */
fun effectivePresetForCreate(roster: AgentPresetRoster?, presetId: String?): AgentPreset? {
    if (roster == null) return null
    presetId?.let { id -> roster.preset(id)?.takeIf { it.isUsable }?.let { return it } }
    roster.presets.firstOrNull { it.isDefault && it.isUsable }?.let { return it }
    return roster.presets.firstOrNull { it.isUsable }
}

fun resolveSeedPreset(roster: AgentPresetRoster?, seed: String?): String? {
    if (roster == null) return seed?.takeIf { it.isNotBlank() }
    if (!seed.isNullOrBlank()) roster.preset(seed)?.takeIf { it.isUsable }?.let { return it.id }
    return roster.selection(cardDefaultMode = seed)
}

fun jobStatusColorRole(status: JobStatus): String = when (status) {
    JobStatus.Running, JobStatus.Stopping -> "running"
    JobStatus.Completed -> "ok"
    JobStatus.Killed, JobStatus.Failed -> "error"
    is JobStatus.Other -> "muted"
}

fun approvalHeadline(approvals: List<ApprovalPrompt>): String = when {
    approvals.isEmpty() -> ""
    approvals.size == 1 -> "An approval is waiting"
    else -> "${approvals.size} approvals are waiting"
}

fun forkUnavailableReason(state: SessionState): String? = when {
    !state.hasCapability(dev.dsh.whale.core.ProtocolV1.Capability.FORK) -> SessionStrings.FORK_HOST_SILENT
    !state.isLive -> SessionStrings.forkLinkNotLive(SessionStrings.linkWord(state.link))
    else -> null
}

fun selectedEffortId(catalog: dev.dsh.whale.session.model.ModelCatalog): String? {
    val choice = catalog.currentChoice ?: return null
    val efforts = choice.reasoning?.efforts.orEmpty()
    for (id in listOf(catalog.current.reasoningEffort, choice.preferredEffort, choice.reasoning?.defaultEffort)) {
        if (!id.isNullOrEmpty() && efforts.any { it.id == id }) return id
    }
    return efforts.firstOrNull()?.id
}

data class SessionNoticeMessage(val text: String, val isError: Boolean = false)

const val MAX_COMPOSER_ATTACHMENTS = 9

fun applyPendingDraftLine(current: String, line: String, commandsAvailable: Boolean): String {
    return if (slashQuery(current, commandsAvailable) != null) {
        line.trimEnd() + " "
    } else if (current.isEmpty() || current.endsWith(" ") || current.endsWith("\n")) {
        current + line
    } else {
        "$current $line"
    }
}

/** Detects PNG, JPEG, GIF or WebP bytes regardless of provider MIME hints. */
fun sniffImageMediaType(bytes: ByteArray, hintedMime: String? = null): String? {
    if (bytes.size >= 8 &&
        bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() &&
        bytes[4] == 0x0D.toByte() && bytes[5] == 0x0A.toByte() && bytes[6] == 0x1A.toByte() && bytes[7] == 0x0A.toByte()
    ) return "image/png"
    if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) return "image/jpeg"
    if (bytes.size >= 6) {
        val head = String(bytes, 0, 6, Charsets.US_ASCII)
        if (head == "GIF87a" || head == "GIF89a") return "image/gif"
    }
    if (bytes.size >= 12 &&
        bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
    ) return "image/webp"
    val hint = hintedMime?.lowercase(Locale.ROOT)
    return if (hint != null && AttachmentLimits.isSupported(hint)) hint else null
}
