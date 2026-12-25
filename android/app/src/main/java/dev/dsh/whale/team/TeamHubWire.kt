package dev.dsh.whale.team

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import dev.dsh.whale.account.AccountUser
import dev.dsh.whale.account.PushEnvironment
import dev.dsh.whale.account.UserFacingError
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.core.long
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string

object TeamHubProtocol {
    const val VERSION = "1.0.0"
    const val VERSION_HEADER = "X-Team-Hub-Protocol-Version"
    const val AUTH_CALLBACK_URL = "whale://auth/callback"
    const val DEFAULT_BASE_URL = "https://hub.chatwithai.icu"
}

object TeamStrings {
    const val KEY_MISSING_SESSION = "team_error_missing_session"
    const val MISSING_SESSION = "Sign in to your team first."
    const val KEY_UNAUTHORIZED = "team_error_unauthorized"
    const val UNAUTHORIZED = "Your team session ended. Sign in again."
    const val KEY_NOT_CONFIGURED = "team_error_not_configured"
    const val NOT_CONFIGURED = "The team hub isn't configured. Set a team server address in Settings."
    const val KEY_SESSION_ENDED = "team_notice_session_ended"
    const val SESSION_ENDED = "Your team session ended. Sign in again."
    const val KEY_GENERIC = "team_error_generic"
    const val GENERIC = "The team hub returned an error. Try again."
    const val KEY_TRANSPORT = "team_error_transport"
    const val TRANSPORT = "The team hub couldn't be reached. Check the connection and try again."
    const val KEY_TLS = "team_error_tls"
    const val TLS = "The secure connection to the team hub failed. Check VPN or proxy settings and try again."
    const val KEY_MALFORMED = "team_error_malformed"
    const val MALFORMED = "The team hub's reply could not be read."
    const val KEY_INVALID_REQUEST = "team_error_invalid_request"

    const val KEY_REWORK_REQUIRED = "team_error_rework_required"
    const val REWORK_REQUIRED = "Rework instructions are required to send work back."
    const val KEY_WRITE_COMMENT = "team_error_write_comment"
    const val WRITE_COMMENT = "Write something before posting."
    const val KEY_CHOOSE_ANSWER = "team_error_choose_answer"
    const val CHOOSE_ANSWER = "Choose an answer or write one before sending."
    const val KEY_EMPTY_ASSERTION = "team_error_empty_assertion"
    const val EMPTY_ASSERTION = "The account assertion was empty."
    const val KEY_UNBOUND_NOTICE = "team_unbound_account_notice"
    const val UNBOUND_NOTICE = "No member here is bound to your Whale account. Ask an admin to bind it."

    val all: Map<String, String> = mapOf(
        KEY_MISSING_SESSION to MISSING_SESSION,
        KEY_UNAUTHORIZED to UNAUTHORIZED,
        KEY_NOT_CONFIGURED to NOT_CONFIGURED,
        KEY_SESSION_ENDED to SESSION_ENDED,
        KEY_GENERIC to GENERIC,
        KEY_TRANSPORT to TRANSPORT,
        KEY_TLS to TLS,
        KEY_MALFORMED to MALFORMED,
        KEY_REWORK_REQUIRED to REWORK_REQUIRED,
        KEY_WRITE_COMMENT to WRITE_COMMENT,
        KEY_CHOOSE_ANSWER to CHOOSE_ANSWER,
        KEY_EMPTY_ASSERTION to EMPTY_ASSERTION,
        KEY_UNBOUND_NOTICE to UNBOUND_NOTICE,
    )
}

enum class TeamHubErrorCode {
    UNAUTHORIZED,
    FORBIDDEN,
    NOT_FOUND,
    CONFLICT,
    VALIDATION_FAILED,
    UNSUPPORTED_PROTOCOL_VERSION,
    INVALID_STATE_TRANSITION,
    LEASE_EXPIRED,
    LEASE_HELD_BY_OTHER,
    HOST_OFFLINE,
    QUESTION_ALREADY_ANSWERED,
    QUESTION_NOT_PENDING,
    HOST_MISMATCH,
    PAYLOAD_TOO_LARGE,
    RATE_LIMITED,
    INTERNAL_ERROR,
    INVALID_PKCE,
    INVALID_OAUTH_CODE,
    INVALID_REFRESH_TOKEN,
    ISSUE_NOT_FOUND,
    HOST_NOT_FOUND,
    MEMBER_NOT_FOUND,
    USER_NOT_FOUND,
    ALREADY_MEMBER,
    NOT_CONFIGURED,
    NOT_LINKED,
    ACCOUNT_UNAVAILABLE;

    val wire: String get() = name

    companion object {
        fun fromWire(raw: String?): TeamHubErrorCode? = raw?.let { value -> entries.firstOrNull { it.wire == value } }
    }
}

private data class ErrorCopy(val key: String, val text: String)

private fun errorCopyFor(code: TeamHubErrorCode): ErrorCopy = when (code) {
    TeamHubErrorCode.UNAUTHORIZED -> ErrorCopy(TeamStrings.KEY_UNAUTHORIZED, TeamStrings.UNAUTHORIZED)
    TeamHubErrorCode.FORBIDDEN -> ErrorCopy("team_error_forbidden", "You do not have permission to do that on this team.")
    TeamHubErrorCode.NOT_FOUND -> ErrorCopy("team_error_not_found", "That issue or question is gone.")
    TeamHubErrorCode.CONFLICT -> ErrorCopy("team_error_conflict", "Someone else changed this first. Refresh and try again.")
    TeamHubErrorCode.VALIDATION_FAILED -> ErrorCopy("team_error_validation_failed", "The hub refused that request as invalid.")
    TeamHubErrorCode.UNSUPPORTED_PROTOCOL_VERSION -> ErrorCopy("team_error_protocol_version", "This app speaks a different team-hub protocol version.")
    TeamHubErrorCode.INVALID_STATE_TRANSITION -> ErrorCopy("team_error_invalid_transition", "That change is not allowed from the issue's current state.")
    TeamHubErrorCode.LEASE_EXPIRED -> ErrorCopy("team_error_lease_expired", "The execution lease on this issue expired.")
    TeamHubErrorCode.LEASE_HELD_BY_OTHER -> ErrorCopy("team_error_lease_held", "Another host holds the lease on this issue.")
    TeamHubErrorCode.HOST_OFFLINE -> ErrorCopy("team_error_host_offline", "The host that runs this issue is offline.")
    TeamHubErrorCode.QUESTION_ALREADY_ANSWERED -> ErrorCopy("team_error_question_answered", "Someone answered this question first.")
    TeamHubErrorCode.QUESTION_NOT_PENDING -> ErrorCopy("team_error_question_not_pending", "This question is no longer open.")
    TeamHubErrorCode.HOST_MISMATCH -> ErrorCopy("team_error_host_mismatch", "This issue belongs to a different host.")
    TeamHubErrorCode.PAYLOAD_TOO_LARGE -> ErrorCopy("team_error_payload_too_large", "That text is too long to send.")
    TeamHubErrorCode.RATE_LIMITED -> ErrorCopy("team_error_rate_limited", "The hub is receiving too many requests. Try again in a moment.")
    TeamHubErrorCode.INTERNAL_ERROR -> ErrorCopy("team_error_internal", "The team hub hit an internal error. Try again in a moment.")
    TeamHubErrorCode.INVALID_PKCE -> ErrorCopy("team_error_invalid_pkce", "The sign-in security check failed. Start sign-in again.")
    TeamHubErrorCode.INVALID_OAUTH_CODE -> ErrorCopy("team_error_invalid_oauth_code", "That GitHub sign-in code expired or was already used. Try signing in again.")
    TeamHubErrorCode.INVALID_REFRESH_TOKEN -> ErrorCopy("team_error_invalid_refresh_token", "Your team refresh token was refused. Sign in again to get a new session.")
    TeamHubErrorCode.ISSUE_NOT_FOUND -> ErrorCopy("team_error_issue_not_found", "That issue is gone.")
    TeamHubErrorCode.HOST_NOT_FOUND -> ErrorCopy("team_error_host_not_found", "The host that would run this is not registered with the hub.")
    TeamHubErrorCode.MEMBER_NOT_FOUND -> ErrorCopy("team_error_member_not_found", "That person is not on this team.")
    TeamHubErrorCode.USER_NOT_FOUND -> ErrorCopy("team_error_user_not_found", "This address has no Whale account yet. Ask them to sign in to the Whale app once, then invite again.")
    TeamHubErrorCode.ALREADY_MEMBER -> ErrorCopy("team_error_already_member", "That person is already on this team.")
    TeamHubErrorCode.NOT_CONFIGURED -> ErrorCopy("team_error_hub_not_configured", "This hub is not configured for that yet.")
    TeamHubErrorCode.NOT_LINKED -> ErrorCopy("team_error_not_linked", "No member of this hub is bound to your Whale account. Ask an admin on that server to link it.")
    TeamHubErrorCode.ACCOUNT_UNAVAILABLE -> ErrorCopy("team_error_account_unavailable", "The hub could not reach the account service to check the sign-in. Try again in a moment.")
}

sealed class TeamHubException(
    override val message: String,
    cause: Throwable? = null,
) : Exception(message, cause), UserFacingError {
    abstract override val stringKey: String
    abstract override val userMessage: String
    open val isSessionGone: Boolean get() = false

    val isQuestionAlreadyAnswered: Boolean
        get() = this is Refused && code == TeamHubErrorCode.QUESTION_ALREADY_ANSWERED
    val isQuestionNotPending: Boolean
        get() = this is Refused && code == TeamHubErrorCode.QUESTION_NOT_PENDING
    val isInvalidStateTransition: Boolean
        get() = this is Refused && (code == TeamHubErrorCode.INVALID_STATE_TRANSITION || status == 422)

    data object MissingSession : TeamHubException("missing team session") {
        override val stringKey = TeamStrings.KEY_MISSING_SESSION
        override val userMessage = TeamStrings.MISSING_SESSION
        override val isSessionGone = true
    }

    data object Unauthorized : TeamHubException("team session unauthorized") {
        override val stringKey = TeamStrings.KEY_UNAUTHORIZED
        override val userMessage = TeamStrings.UNAUTHORIZED
        override val isSessionGone = true
    }

    data object NotConfigured : TeamHubException("team hub not configured") {
        override val stringKey = TeamStrings.KEY_NOT_CONFIGURED
        override val userMessage = TeamStrings.NOT_CONFIGURED
        override val isSessionGone = false
    }

    data class Refused(
        val status: Int,
        val code: TeamHubErrorCode?,
        val serverMessage: String? = null,
    ) : TeamHubException("team hub refused status=" + status + " code=" + (code?.wire ?: "-")) {
        override val stringKey: String
            get() = when {
                code != null -> errorCopyFor(code).key
                status == 401 -> TeamStrings.KEY_UNAUTHORIZED
                else -> TeamStrings.KEY_GENERIC
            }
        override val userMessage: String
            get() = when {
                code != null -> errorCopyFor(code).text
                status == 401 -> TeamStrings.UNAUTHORIZED
                status == 403 -> errorCopyFor(TeamHubErrorCode.FORBIDDEN).text
                status == 429 -> errorCopyFor(TeamHubErrorCode.RATE_LIMITED).text
                status == 422 -> errorCopyFor(TeamHubErrorCode.VALIDATION_FAILED).text
                status == 413 -> errorCopyFor(TeamHubErrorCode.PAYLOAD_TOO_LARGE).text
                else -> TeamStrings.GENERIC
            }
        override val isSessionGone: Boolean
            get() = status == 401 || code == TeamHubErrorCode.UNAUTHORIZED || code == TeamHubErrorCode.INVALID_REFRESH_TOKEN
    }

    data class Transport(val detail: String) : TeamHubException("team transport failure: " + detail) {
        override val stringKey = TeamStrings.KEY_TRANSPORT
        override val userMessage = TeamStrings.TRANSPORT
    }

    data class TlsRejected(val detail: String) : TeamHubException("team tls failure: " + detail) {
        override val stringKey = TeamStrings.KEY_TLS
        override val userMessage = TeamStrings.TLS
    }

    data class Malformed(val detail: String) : TeamHubException("team malformed reply: " + detail) {
        override val stringKey = TeamStrings.KEY_MALFORMED
        override val userMessage = TeamStrings.MALFORMED
    }

    data class InvalidRequest(val detail: String) : TeamHubException("team invalid request: " + detail) {
        override val stringKey = TeamStrings.KEY_INVALID_REQUEST
        override val userMessage: String get() = detail
    }
}

internal fun reqStr(obj: JsonObject, key: String): String =
    obj.string(key)?.takeIf { it.isNotEmpty() } ?: throw TeamHubException.Malformed("missing string " + key)

internal fun reqLong(obj: JsonObject, key: String): Long =
    obj.long(key) ?: throw TeamHubException.Malformed("missing integer " + key)

internal fun reqObj(obj: JsonObject, key: String): JsonObject =
    obj.obj(key) ?: throw TeamHubException.Malformed("missing object " + key)

internal fun reqArr(obj: JsonObject, key: String): List<JsonElement> {
    val arr = obj[key] as? JsonArray ?: throw TeamHubException.Malformed("missing array " + key)
    return arr.toList()
}

internal fun parseObj(text: String): JsonObject = try {
    WireJson.parseToJsonElement(text) as? JsonObject ?: throw TeamHubException.Malformed("reply is not a JSON object")
} catch (e: TeamHubException) {
    throw e
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    throw TeamHubException.Malformed("reply is not JSON")
}

data class TeamMember(
    val id: String,
    val teamId: String,
    val githubUserId: Long,
    val githubUsername: String,
    val mentionHandle: String? = null,
    val displayName: String,
    val avatarUrl: String? = null,
    val accountUserId: String? = null,
    val role: String = "member",
    val status: String = "active",
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val label: String get() = TeamPeopleRow.label(this)

    companion object {
        fun fromJson(obj: JsonObject) = TeamMember(
            id = reqStr(obj, "id"),
            teamId = reqStr(obj, "team_id"),
            githubUserId = reqLong(obj, "github_user_id"),
            githubUsername = obj.string("github_username") ?: "",
            mentionHandle = obj.string("mention_handle"),
            displayName = obj.string("display_name") ?: "",
            avatarUrl = obj.string("avatar_url"),
            accountUserId = obj.string("account_user_id"),
            role = obj.string("role") ?: "member",
            status = obj.string("status") ?: "active",
            createdAtEpochMs = reqLong(obj, "created_at"),
            updatedAtEpochMs = reqLong(obj, "updated_at"),
        )
    }
}

data class TeamHubAgent(
    val id: String,
    val name: String,
    val hostId: String,
    val ownerMemberId: String,
    val hostStatus: String,
) {
    val isHostOnline: Boolean get() = hostStatus == "online"

    companion object {
        fun fromJson(obj: JsonObject) = TeamHubAgent(
            id = reqStr(obj, "id"),
            name = obj.string("name") ?: "",
            hostId = reqStr(obj, "host_id"),
            ownerMemberId = obj.string("owner_member_id") ?: "",
            hostStatus = obj.string("host_status") ?: "offline",
        )
    }
}

enum class TeamIssueStatus(val wire: String, val label: String) {
    TODO("todo", "Todo"),
    ASSIGNED("assigned", "Assigned"),
    WAITING_HOST("waiting_host", "Waiting for host"),
    RUNNING("running", "Running"),
    IN_REVIEW("in_review", "In review"),
    DONE("done", "Done"),
    CANCELED("canceled", "Canceled"),
    FAILED("failed", "Failed");

    val isTerminal: Boolean get() = this == DONE || this == CANCELED || this == FAILED

    companion object {
        fun fromWire(raw: String?): TeamIssueStatus? = entries.firstOrNull { it.wire == raw }
    }
}

enum class TeamAssigneeType(val wire: String) {
    MEMBER("member"),
    AGENT("agent");

    companion object {
        fun fromWire(raw: String?): TeamAssigneeType? = entries.firstOrNull { it.wire == raw }
    }
}

data class TeamIssue(
    val id: String,
    val teamId: String,
    val issueNumber: Int,
    val title: String,
    val description: String = "",
    val status: String,
    val creatorMemberId: String,
    val assigneeType: TeamAssigneeType? = null,
    val assigneeMemberId: String? = null,
    val assigneeAgentId: String? = null,
    val reviewerMemberId: String? = null,
    val executingHostId: String? = null,
    val executionSummary: String? = null,
    val reworkInstructions: String? = null,
    val failureError: String? = null,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val statusKind: TeamIssueStatus? get() = TeamIssueStatus.fromWire(status)
    val statusLabel: String get() = statusKind?.label ?: status
    val reference: String get() = "#" + issueNumber

    fun withStatus(newStatus: String): TeamIssue = copy(status = newStatus)

    fun assigneeLabel(member: (String) -> String?, agent: (String) -> String?): String = when (assigneeType) {
        TeamAssigneeType.MEMBER -> assigneeMemberId?.let(member) ?: "Unassigned"
        TeamAssigneeType.AGENT -> assigneeAgentId?.let { agent(it) ?: "An agent" } ?: "Unassigned"
        null -> "Unassigned"
    }

    companion object {
        fun fromJson(obj: JsonObject): TeamIssue {
            val number = reqLong(obj, "issue_number")
            return TeamIssue(
                id = reqStr(obj, "id"),
                teamId = reqStr(obj, "team_id"),
                issueNumber = number.toInt(),
                title = obj.string("title") ?: "",
                description = obj.string("description") ?: "",
                status = obj.string("status") ?: "",
                creatorMemberId = reqStr(obj, "creator_member_id"),
                assigneeType = TeamAssigneeType.fromWire(obj.string("assignee_type")),
                assigneeMemberId = obj.string("assignee_member_id"),
                assigneeAgentId = obj.string("assignee_agent_id"),
                reviewerMemberId = obj.string("reviewer_member_id"),
                executingHostId = obj.string("executing_host_id"),
                executionSummary = obj.string("execution_summary"),
                reworkInstructions = obj.string("rework_instructions"),
                failureError = obj.string("failure_error"),
                createdAtEpochMs = reqLong(obj, "created_at"),
                updatedAtEpochMs = reqLong(obj, "updated_at"),
            )
        }
    }
}

data class TeamComment(
    val id: String,
    val teamId: String,
    val issueId: String,
    val authorType: String,
    val authorMemberId: String? = null,
    val authorAgentId: String? = null,
    val content: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
) {
    val mentions: List<String> get() = TeamMention.handles(content)

    companion object {
        fun fromJson(obj: JsonObject) = TeamComment(
            id = reqStr(obj, "id"),
            teamId = reqStr(obj, "team_id"),
            issueId = reqStr(obj, "issue_id"),
            authorType = obj.string("author_type") ?: "",
            authorMemberId = obj.string("author_member_id"),
            authorAgentId = obj.string("author_agent_id"),
            content = obj.string("content") ?: "",
            createdAtEpochMs = reqLong(obj, "created_at"),
            updatedAtEpochMs = reqLong(obj, "updated_at"),
        )
    }
}

object TeamMention {
    private val expression = Regex("""(?:^|\s)@([a-zA-Z0-9_-]+)""")

    fun handles(content: String): List<String> =
        expression.findAll(content).map { it.groupValues[1].lowercase() }.toList()

    fun mentions(handle: String, content: String): Boolean {
        val wanted = handle.lowercase()
        return wanted.isNotEmpty() && handles(content).contains(wanted)
    }

    fun mentions(member: TeamMember, content: String): Boolean =
        listOf(member.mentionHandle, member.githubUsername).any { handle ->
            !handle.isNullOrBlank() && mentions(handle, content)
        }
}

enum class TeamQuestionStatus(val wire: String) {
    PENDING("pending"),
    ANSWERED("answered"),
    DISMISSED("dismissed"),
    EXPIRED("expired");

    companion object {
        fun fromWire(raw: String?): TeamQuestionStatus? = entries.firstOrNull { it.wire == raw }
    }
}

data class TeamQuestionOption(val label: String, val description: String? = null) {
    companion object {
        fun fromJson(obj: JsonObject) = TeamQuestionOption(
            label = reqStr(obj, "label"),
            description = obj.string("description"),
        )
    }
}

data class TeamQuestionAnswerValue(val selected: List<String>, val custom: String? = null) {
    companion object {
        fun fromJson(obj: JsonObject): TeamQuestionAnswerValue {
            val selected = (obj["selected"] as? JsonArray)?.mapNotNull {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content
            }.orEmpty()
            return TeamQuestionAnswerValue(selected, obj.string("custom"))
        }
    }
}

class TeamQuestionAnswer private constructor(
    val selected: List<String>,
    val custom: String?,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("selected", JsonArray(selected.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        custom?.let { put("custom", it) }
    }

    companion object {
        fun create(selected: List<String> = emptyList(), custom: String? = null): TeamQuestionAnswer? {
            val chosen = selected.map { it.trim() }.filter { it.isNotEmpty() }
            val text = custom?.trim()?.takeIf { it.isNotEmpty() }
            if (chosen.isEmpty() && text == null) return null
            return TeamQuestionAnswer(chosen, text)
        }
    }
}

data class TeamQuestion(
    val id: String,
    val issueId: String,
    val text: String,
    val options: List<TeamQuestionOption> = emptyList(),
    val multiSelect: Boolean = false,
    val status: String = "pending",
    val answer: TeamQuestionAnswerValue? = null,
    val firstResponderMemberId: String? = null,
    val createdAtEpochMs: Long,
    val answeredAtEpochMs: Long? = null,
) {
    val statusKind: TeamQuestionStatus? get() = TeamQuestionStatus.fromWire(status)
    val isOpen: Boolean get() = statusKind == TeamQuestionStatus.PENDING

    companion object {
        fun fromJson(obj: JsonObject) = TeamQuestion(
            id = reqStr(obj, "id"),
            issueId = reqStr(obj, "issue_id"),
            text = obj.string("text") ?: "",
            options = reqArr(obj, "options").mapNotNull { (it as? JsonObject)?.let(TeamQuestionOption::fromJson) },
            multiSelect = obj.bool("multi_select") ?: false,
            status = obj.string("status") ?: "pending",
            answer = obj.obj("answer")?.let(TeamQuestionAnswerValue::fromJson),
            firstResponderMemberId = obj.string("first_responder_member_id"),
            createdAtEpochMs = reqLong(obj, "created_at"),
            answeredAtEpochMs = obj.long("answered_at"),
        )
    }
}

data class TeamHubTokens(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String = "Bearer",
    val expiresInSeconds: Long = 7_200L,
    val issuedAtEpochMs: Long,
) {
    val expiresAtEpochMs: Long get() = issuedAtEpochMs + expiresInSeconds * 1_000L

    fun isValid(atEpochMs: Long, marginMs: Long = 60_000L): Boolean =
        expiresAtEpochMs - atEpochMs > marginMs

    fun issued(atEpochMs: Long): TeamHubTokens = copy(issuedAtEpochMs = atEpochMs)

    override fun toString(): String =
        "TeamHubTokens(accessToken=<redacted>, refreshToken=<redacted>, expiresInSeconds=" + expiresInSeconds + ")"

    fun toJson(): JsonObject = buildJsonObject {
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("token_type", tokenType)
        put("expires_in", expiresInSeconds)
        put("issued_at", issuedAtEpochMs)
    }

    companion object {
        fun fromJson(obj: JsonObject): TeamHubTokens = TeamHubTokens(
            accessToken = reqStr(obj, "access_token"),
            refreshToken = reqStr(obj, "refresh_token"),
            tokenType = obj.string("token_type") ?: "Bearer",
            expiresInSeconds = obj.long("expires_in") ?: 7_200L,
            issuedAtEpochMs = obj.long("issued_at") ?: 0L,
        )
    }
}

data class TeamHubTokenGrant(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String = "Bearer",
    val expiresInSeconds: Long = 7_200L,
    val member: TeamMember? = null,
) {
    override fun toString(): String =
        "TeamHubTokenGrant(accessToken=<redacted>, refreshToken=<redacted>)"

    fun tokens(issuedAtEpochMs: Long): TeamHubTokens =
        TeamHubTokens(accessToken, refreshToken, tokenType, expiresInSeconds, issuedAtEpochMs)

    companion object {
        fun fromJson(obj: JsonObject): TeamHubTokenGrant = TeamHubTokenGrant(
            accessToken = reqStr(obj, "access_token"),
            refreshToken = reqStr(obj, "refresh_token"),
            tokenType = obj.string("token_type") ?: "Bearer",
            expiresInSeconds = obj.long("expires_in") ?: 7_200L,
            member = obj.obj("member")?.let(TeamMember::fromJson),
        )
    }
}

data class TeamHubReviewReceipt(val status: String? = null) {
    companion object {
        fun fromBody(body: String): TeamHubReviewReceipt {
            if (body.isBlank()) return TeamHubReviewReceipt(null)
            val obj = runCatching { parseObj(body) }.getOrNull() ?: return TeamHubReviewReceipt(null)
            return TeamHubReviewReceipt(obj.string("status"))
        }
    }
}

data class TeamIdentityTeam(val teamId: String, val role: String) {
    companion object {
        fun fromJson(obj: JsonObject) = TeamIdentityTeam(reqStr(obj, "team_id"), obj.string("role") ?: "member")
    }
}

data class TeamIdentity(val member: TeamMember, val teams: List<TeamIdentityTeam>) {
    companion object {
        fun fromJson(obj: JsonObject): TeamIdentity = TeamIdentity(
            member = TeamMember.fromJson(reqObj(obj, "member")),
            teams = reqArr(obj, "teams").mapNotNull { (it as? JsonObject)?.let(TeamIdentityTeam::fromJson) },
        )
    }
}

data class TeamInboxMention(val comment: TeamComment, val issueId: String) {
    val id: String get() = comment.id

    companion object {
        fun fromJson(obj: JsonObject) = TeamInboxMention(
            comment = TeamComment.fromJson(reqObj(obj, "comment")),
            issueId = reqStr(obj, "issue_id"),
        )
    }
}

data class TeamInbox(
    val assigned: List<TeamIssue> = emptyList(),
    val review: List<TeamIssue> = emptyList(),
    val questions: List<TeamQuestion> = emptyList(),
    val mentions: List<TeamInboxMention> = emptyList(),
) {
    val isEmpty: Boolean get() = assigned.isEmpty() && review.isEmpty() && questions.isEmpty() && mentions.isEmpty()

    companion object {
        val EMPTY = TeamInbox()

        fun fromJson(obj: JsonObject) = TeamInbox(
            assigned = reqArr(obj, "assigned").map { TeamIssue.fromJson(it as JsonObject) },
            review = reqArr(obj, "review").map { TeamIssue.fromJson(it as JsonObject) },
            questions = reqArr(obj, "questions").map { TeamQuestion.fromJson(it as JsonObject) },
            mentions = reqArr(obj, "mentions").map { TeamInboxMention.fromJson(it as JsonObject) },
        )
    }
}

data class TeamActivity(
    val id: String,
    val issueId: String,
    val actorType: String,
    val actorId: String? = null,
    val activityType: String,
    val payload: JsonElement = emptyPayload(),
    val createdAtEpochMs: Long,
) {
    companion object {
        fun fromJson(obj: JsonObject) = TeamActivity(
            id = reqStr(obj, "id"),
            issueId = reqStr(obj, "issue_id"),
            actorType = reqStr(obj, "actor_type"),
            actorId = obj.string("actor_id"),
            activityType = reqStr(obj, "activity_type"),
            payload = obj["payload"] ?: emptyPayload(),
            createdAtEpochMs = reqLong(obj, "created_at"),
        )
    }
}

data class TeamActivityPage(val activity: List<TeamActivity>, val nextCursor: String? = null) {
    companion object {
        const val DEFAULT_LIMIT = 50
        fun clampedLimit(limit: Int): Int = limit.coerceIn(1, 100)

        fun fromJson(obj: JsonObject) = TeamActivityPage(
            activity = reqArr(obj, "activity").map { TeamActivity.fromJson(it as JsonObject) },
            nextCursor = obj.string("next_cursor"),
        )
    }
}

data class TeamIssueDraft(
    val title: String,
    val description: String? = null,
    val assigneeType: TeamAssigneeType? = null,
    val assigneeId: String? = null,
    val reviewerMemberId: String? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("title", title)
        description?.let { put("description", it) }
        assigneeType?.let { put("assignee_type", it.wire) }
        assigneeId?.let { put("assignee_id", it) }
        reviewerMemberId?.let { put("reviewer_member_id", it) }
    }
}

data class TeamIssuePatch(
    val title: String? = null,
    val description: String? = null,
    val assigneeType: TeamAssigneeType? = null,
    val assigneeId: String? = null,
    val reviewerMemberId: String? = null,
    val status: TeamIssueStatus? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        title?.let { put("title", it) }
        description?.let { put("description", it) }
        assigneeType?.let { put("assignee_type", it.wire) }
        assigneeId?.let { put("assignee_id", it) }
        reviewerMemberId?.let { put("reviewer_member_id", it) }
        status?.let { put("status", it.wire) }
    }
}

enum class TeamPushEvent(val wire: String) {
    ASSIGNED("assigned"),
    QUESTION_ASKED("question_asked"),
    REVIEW_REQUESTED("review_requested"),
    MENTIONED("mentioned");

    companion object {
        fun fromWire(raw: String?): TeamPushEvent? = entries.firstOrNull { it.wire == raw }
    }
}

data class TeamPushTarget(
    val event: TeamPushEvent,
    val teamId: String?,
    val issueId: String,
    val questionId: String? = null,
) {
    companion object {
        fun fromData(userInfo: Map<String, String>): TeamPushTarget? {
            val event = TeamPushEvent.fromWire(userInfo["event_type"]) ?: return null
            val issueId = userInfo["issue_id"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return TeamPushTarget(
                event = event,
                teamId = userInfo["team_id"]?.trim()?.takeIf { it.isNotEmpty() },
                issueId = issueId,
                questionId = userInfo["question_id"]?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class TeamPushRegistration(
    val platform: String = "android",
    val deviceToken: String,
    val bundleId: String,
    val environment: PushEnvironment,
) {
    override fun toString(): String =
        "TeamPushRegistration(platform=" + platform + ", deviceToken=<redacted>)"

    fun toJson(): JsonObject = buildJsonObject {
        put("platform", platform)
        put("device_token", deviceToken)
        put("bundle_id", bundleId)
        put("environment", environment.wire)
    }
}

data class TeamPeopleRow(
    val id: String,
    val name: String,
    val handle: String?,
    val avatarUrl: String?,
    val role: String,
    val isMe: Boolean,
) {
    companion object {
        fun rows(members: List<TeamMember>, account: AccountUser?): List<TeamPeopleRow> =
            members.map { member -> makeRow(member, isMe(member, account), account) }

        fun signedIn(member: TeamMember?, account: AccountUser?): TeamPeopleRow? =
            member?.let { makeRow(it, isMe(it, account), account) }

        fun isMe(member: TeamMember, account: AccountUser?): Boolean {
            val accountId = account?.id
            return !accountId.isNullOrEmpty() && member.accountUserId == accountId
        }

        fun isAccountBound(members: List<TeamMember>, account: AccountUser?): Boolean {
            if (account?.id.isNullOrEmpty()) return false
            return members.any { isMe(it, account) }
        }

        fun unboundAccountNotice(members: List<TeamMember>, account: AccountUser?): String? {
            if (account?.id.isNullOrEmpty() || members.isEmpty()) return null
            if (isAccountBound(members, account)) return null
            return TeamStrings.UNBOUND_NOTICE
        }

        fun label(member: TeamMember): String {
            val name = nameOf(member, isMe = false, account = null)
            val handle = handleOf(member)
            return if (handle == null || name == handle) name else name + " (@" + handle + ")"
        }

        fun handleOf(member: TeamMember): String? {
            val mention = member.mentionHandle?.trim()?.takeIf { it.isNotEmpty() }
            if (mention != null) {
                return if (TeamMention.handles("@" + mention) == listOf(mention.lowercase())) mention else null
            }
            return member.githubUsername.trim().takeIf { it.isNotEmpty() }
        }

        private fun makeRow(member: TeamMember, me: Boolean, account: AccountUser?): TeamPeopleRow =
            TeamPeopleRow(member.id, nameOf(member, me, account), handleOf(member), member.avatarUrl, member.role, me)

        private fun nameOf(member: TeamMember, isMe: Boolean, account: AccountUser?): String {
            if (isMe) {
                val accountName = accountName(account)
                if (accountName != null) return accountName
            }
            if (member.displayName.trim().isNotEmpty()) return member.displayName
            return handleOf(member) ?: member.githubUsername.trim().takeIf { it.isNotEmpty() } ?: member.displayName
        }

        private fun accountName(account: AccountUser?): String? {
            account ?: return null
            val display = account.displayName?.trim()
            if (!display.isNullOrEmpty()) return display
            val local = account.email?.substringBefore('@')?.trim()
            return local?.takeIf { it.isNotEmpty() }
        }
    }
}
