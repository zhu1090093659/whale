package dev.dsh.whale.session.model

import java.util.Locale

/**
 * All user-visible strings produced by the session data domain, in English.
 * Keeping copy in one object makes extraction to Android string resources mechanical:
 * parameterized entries map 1:1 to formatted string resources.
 */
object SessionStrings {
    const val UNTITLED_SESSION = "Untitled session"
    const val UNLABELED_WORKSPACE = "Unlabeled workspace"
    const val SUBAGENT_SESSION = "Subagent session"
    const val APPROVAL_FALLBACK_SUMMARY = "a tool is asking for permission"

    // Roster & menus
    const val PIN = "Pin"
    const val UNPIN = "Unpin"
    const val RENAME = "Rename…"
    const val FORK_SESSION = "Fork into a new session"
    const val ARCHIVE = "Archive…"
    const val ARCHIVE_RUNNING = "Archive… (stops this run)"
    const val COPY_SESSION_ID = "Copy Session ID"
    const val A_SESSION_NEEDS_A_NAME = "A session needs a name"

    fun provenanceSubagent(parentName: String): String = "Subagent session · derived from $parentName"

    fun archiveMessage(isRunning: Boolean, name: String): String = if (isRunning) {
        "$name is running. Archiving it stops this run first, then takes the session off " +
            "the list. It can be unarchived from the desktop; this phone offers no undo here."
    } else {
        "$name is taken off the roster. The host keeps it, and archiving is reversible from " +
            "the desktop; this phone offers no undo here."
    }

    // History & snapshot state
    const val OLDER_HISTORY_UNAVAILABLE = "Older history isn't available from this host"
    const val OLDER_HISTORY_FAILED = "Older history didn't load. Scroll up to try again."
    const val HISTORY_NOT_READABLE_YET = "This session's history cannot be read from this phone yet."
    const val SUBAGENT_HISTORY_NOT_READABLE =
        "This is a subagent session; its history cannot be read from this phone yet."
    const val GAP_ANSWER_MISSING_TITLE = "The rest of this session did not arrive"
    const val GAP_ANSWER_MISSING_DETAIL =
        "The rows stop where the last answer landed. Ask again to see what came after them."
    const val GAP_WINDOW_MOVED_TITLE = "Part of this session is missing"
    const val GAP_WINDOW_MOVED_DETAIL =
        "What happened in that stretch never reached this phone, and the host does not send it again."
    const val TRY_AGAIN = "Try again"
    const val UI_EVENT_PAYLOAD_TOO_LARGE = "Interactive reply event payload exceeds the 8 KiB limit."
    const val UI_EVENT_TYPE_MISSING = "Interactive reply event needs a non-empty type."
    const val PAIR_TOKEN_NOT_SAVED = "The host accepted pairing, but the device token could not be saved on this phone. Pair again to finish signing in."
    const val INVALID_PAIRING_CODE = "This isn't a pairing code or link. Scan or paste the code again."
    const val PAIRING_NEEDS_CONNECTION = "Pairing needs a connection to the host. Check the address in Connection & diagnostics."

    fun commandCatalogRefused(code: String): String = "This host did not answer the catalog ($code)."

    fun commandCatalogReadFailed(detail: String): String = "The catalog could not be read: $detail"

    fun subagentHistoryInParent(parentName: String): String =
        "This is a subagent session. Its history is recorded in $parentName and cannot be read from this phone yet."

    fun gapTitle(gap: TranscriptGap): String = when (gap) {
        TranscriptGap.ANSWER_DID_NOT_ARRIVE -> GAP_ANSWER_MISSING_TITLE
        TranscriptGap.HOST_WINDOW_MOVED_PAST_ROWS -> GAP_WINDOW_MOVED_TITLE
    }

    fun gapDetail(gap: TranscriptGap): String = when (gap) {
        TranscriptGap.ANSWER_DID_NOT_ARRIVE -> GAP_ANSWER_MISSING_DETAIL
        TranscriptGap.HOST_WINDOW_MOVED_PAST_ROWS -> GAP_WINDOW_MOVED_DETAIL
    }

    fun gapAction(gap: TranscriptGap): String? = when (gap) {
        TranscriptGap.ANSWER_DID_NOT_ARRIVE -> TRY_AGAIN
        TranscriptGap.HOST_WINDOW_MOVED_PAST_ROWS -> null
    }

    // Tool kinds & image failures
    const val TOOL_LABEL_COMMAND = "Run command"
    const val TOOL_LABEL_CODE = "Code"
    const val TOOL_LABEL_READ = "Read"
    const val TOOL_LABEL_READ_IMAGE = "Read image"
    const val TOOL_LABEL_EDIT = "Edit"
    const val TOOL_LABEL_WRITE = "Write"
    const val TOOL_LABEL_SEARCH = "Search"
    const val TOOL_LABEL_FIND_FILES = "Find files"
    const val TOOL_LABEL_WEB_SEARCH = "Search web"
    const val TOOL_LABEL_QUESTION = "Question"
    const val TOOL_LABEL_TODOS = "Todo list"
    const val TOOL_LABEL_SKILL = "Skill"
    const val TOOL_LABEL_SUBAGENT = "Subagent"
    const val TOOL_LABEL_IMAGE = "Generate image"
    const val TOOL_LABEL_JOB_OUTPUT = "Read output"
    const val TOOL_LABEL_JOB_LIST = "List jobs"
    const val TOOL_LABEL_OTHER = "Tool"

    fun toolImageFailure(code: String): String = when (code) {
        "path-not-in-session" -> "Not an image this session names"
        "not-found" -> "The file is gone from the host"
        "not-an-image" -> "Not an image file"
        ToolImageFailureCode.TIMEOUT -> "The host didn't answer in time"
        ToolImageFailureCode.DISCONNECTED, ToolImageFailureCode.NOT_CONNECTED -> "Not connected to the host"
        ToolImageFailureCode.EMPTY_ANSWER -> "The host sent no image"
        else -> "Couldn't load the image ($code)"
    }

    fun toolImageTooLarge(maxFrameBytes: Long): String =
        "Larger than the ${maxFrameBytes / (1024 * 1024)} MB single-frame limit, so it isn't sent"

    // Composer & attachments
    const val PERMISSION_NEEDS_CONNECTION =
        "Permission didn't change while disconnected. Try again once the phone reconnects."
    const val MODEL_NEEDS_CONNECTION =
        "Model didn't change while disconnected. Try again once the phone reconnects."
    const val EFFORT_NEEDS_CONNECTION =
        "The effort didn't change while disconnected. Try again once the phone reconnects."
    const val PERMISSION_UNCONFIRMED = "The host didn't confirm the permission change. Try the control again."
    const val MODEL_UNCONFIRMED = "The host didn't confirm the model change. Try the control again."
    const val EFFORT_UNCONFIRMED = "The host didn't confirm the effort change. Try the control again."
    const val EFFORT_UNSUPPORTED_HOST =
        "This host keeps no per-model effort setting yet. Choosing a model still sets a gear for that choice."
    const val EFFORT_REREAD_FAILED =
        " The catalog could not be re-read either, so the row shows what it showed before."
    const val SLASH_NEEDS_CONNECTION =
        "Slash commands need a connection. Run it again once the phone reconnects."
    const val QUEUED_MESSAGE_NOT_SENT = "A queued message didn't send"
    const val QUEUED_MESSAGE_UNKNOWN = "A queued message may already have reached the host. Check the session before retrying."
    const val CREATE_NEEDS_CONNECTION = "Creating a session requires a paired connection. No request was sent."
    const val HOST_CANNOT_CREATE_SESSIONS = "This host can't create sessions"
    const val HOST_CANNOT_CHANGE_SESSIONS = "This host can't change sessions"
    const val ADMIN_NEEDS_CONNECTION =
        "The session wasn't changed while disconnected. Try again once the phone reconnects."
    const val CREATE_NO_SESSION_ID = "session.create answered without a sessionId"
    const val COMMAND_CATALOG_UNREADABLE = "This host answered the catalog without a list this build can read."
    const val COMMAND_CATALOG_REFUSED = "This host did not answer the catalog"
    const val COMMAND_CATALOG_READ_FAILED = "The catalog could not be read"
    const val ROSTER_DELTA_UNAPPLIABLE = "session.list: the host answered a delta this phone cannot apply."
    const val PRESETS_CAPABILITY_MISSING =
        "This host's hello announced no agents.v1, so presets.list is not part of this connection and no frame was sent."
    const val PRESETS_UNREADABLE =
        "presets.list answered without the roster §17.1 publishes, so no preset is offered here."
    const val PRESETS_EMPTY = "This host's preset registry holds no preset, so there is no role to pick here."
    const val WORKSPACE_CAPABILITY_MISSING =
        "This host's hello announced no workspace.v1, so workspace.list is not part of this connection and no frame was sent."
    const val WORKSPACE_UNREADABLE =
        "workspace.list answered without the workspaces array §25.2 publishes, so this host's workspaces are unknown here."
    const val WORKSPACE_EMPTY =
        "This host's workspace registry is empty, so a session can only be created in a path."
    const val SESSION_ADMIN_CAPABILITY_MISSING =
        "This host's hello announced no session.admin.v1; no frame was sent."
    const val CREATE_CAPABILITY_MISSING =
        "This host's hello announced no agents.v1; session.create was not sent."

    fun attachmentUnsupported(name: String): String =
        "“$name” isn't a supported image. Attach a PNG, JPEG, WebP or GIF image."

    fun attachmentEmpty(name: String): String = "“$name” is empty. Pick another image."

    fun attachmentTooLarge(name: String): String =
        "“$name” is too large to send. Remove it or pick a smaller image."

    const val ATTACHMENT_FRAME_TOO_LARGE =
        "These images are too large to send together. Send fewer or smaller images."

    // Fork refusals (§21.5)
    const val FORK_HOST_SILENT =
        "This host has not announced session.fork.v1, so its bridge does not serve session.fork yet and the call would answer unknown-method. Restart the host on a bridge that carries §21 and this control enables itself. Nothing was sent."
    const val FORK_NO_OPEN_SESSION = "No session is open, so there is nothing to fork."

    fun forkLinkNotLive(linkWord: String): String =
        "The link is $linkWord, so session.fork has nowhere to go. This control needs a live host whose hello announces session.fork.v1."

    fun forkMissingChildId(body: String): String = "session.fork answered without a sessionId: $body"

    fun forkUnrecordableChildId(id: String): String =
        "session.fork answered an id this ledger cannot record: $id"

    // Usage card (§31, §33)
    const val USAGE_ESTIMATED_TAG = "estimated"
    const val USAGE_MODEL_WINDOW_TAG = "model"
    const val USAGE_INPUT_CACHE_NOTE = "input includes cache hits"

    fun tokens(count: Long): String = when {
        count < 1_000L -> count.toString()
        count < 1_000_000L -> String.format(Locale.US, "%.1fk", count / 1_000.0)
        else -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
    }

    fun usageHeadline(usedTokens: Long): String = "${tokens(usedTokens)} tokens"

    fun usagePercent(percent: Int, denominator: Long, declared: Boolean): String {
        val base = "${percent}% of ${tokens(denominator)}"
        return if (declared) "$base ($USAGE_MODEL_WINDOW_TAG)" else base
    }

    fun usageComposition(system: Long, tools: Long, messages: Long, estimated: Boolean): String {
        val parts = mutableListOf(
            "System ${tokens(system)}",
            "Tools ${tokens(tools)}",
            "Messages ${tokens(messages)}",
        )
        if (estimated) parts.add(USAGE_ESTIMATED_TAG)
        return parts.joinToString(" · ")
    }

    fun usageFootnote(turns: Int, hasInput: Boolean): String? {
        val parts = mutableListOf<String>()
        if (turns > 0) parts.add(if (turns == 1) "1 turn" else "$turns turns")
        if (hasInput) parts.add(USAGE_INPUT_CACHE_NOTE)
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }

    fun usageTrendLine(input: Long, output: Long, cacheRead: Long, cacheWrite: Long, reasoning: Long): String =
        listOf(
            "Input ${tokens(input)}",
            "Output ${tokens(output)}",
            "Cache read ${tokens(cacheRead)}",
            "Cache write ${tokens(cacheWrite)}",
            "Reasoning ${tokens(reasoning)}",
        ).joinToString(" · ")

    fun usageLastDays(count: Int): String? = when (count) {
        0 -> null
        1 -> "Last 1 day"
        else -> "Last $count days"
    }

    fun usageObservedSpend(amountCny: String, sinceDay: String): String =
        "Observed spend $amountCny · since $sinceDay"

    fun turnCountLabel(count: Int): String = if (count == 1) "1 question" else "$count questions"

    fun threadOpenFailed(code: String): String = "Could not open this thread ($code). Tap to try again."

    fun jobsSessionScopeMissingSession(): String = "jobs.list requires a sessionId for the session scope"

    fun jobsReplyNotBox(): String = "jobs.list: the host's reply is not a jobs box"

    fun linkWord(link: dev.dsh.whale.core.LinkState): String = when (link) {
        is dev.dsh.whale.core.LinkState.Live -> if (link.paired) "live" else "unpaired"
        dev.dsh.whale.core.LinkState.Idle -> "idle"
        dev.dsh.whale.core.LinkState.Connecting -> "connecting"
        is dev.dsh.whale.core.LinkState.Retrying -> "retrying"
        is dev.dsh.whale.core.LinkState.Failed -> "failed"
        dev.dsh.whale.core.LinkState.Closed -> "closed"
    }
}
