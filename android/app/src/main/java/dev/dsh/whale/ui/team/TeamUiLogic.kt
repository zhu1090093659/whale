package dev.dsh.whale.ui.team

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import dev.dsh.whale.team.TeamActivity
import dev.dsh.whale.team.TeamIssue
import dev.dsh.whale.team.TeamIssueStatus
import dev.dsh.whale.team.TeamHubProtocol
import dev.dsh.whale.team.TeamAssigneeType

internal object TeamUiLogic {
    private val formatter: DateTimeFormatter =
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)

    fun formatEpochMillis(epochMs: Long?): String? {
        if (epochMs == null || epochMs <= 0L) return null
        return runCatching { formatter.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault())) }.getOrNull()
    }

    fun relativeTime(epochMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (epochMs <= 0L) return ""
        val diffSeconds = (nowMs - epochMs) / 1_000L
        if (diffSeconds < -60L) {
            val ahead = -diffSeconds
            return when {
                ahead < 3_600L -> "in ${ahead / 60L}m"
                ahead < 86_400L -> "in ${ahead / 3_600L}h"
                else -> formatEpochMillis(epochMs).orEmpty()
            }
        }
        return when {
            diffSeconds < 45L -> "just now"
            diffSeconds < 3_600L -> "${(diffSeconds / 60L).coerceAtLeast(1L)}m ago"
            diffSeconds < 86_400L -> "${diffSeconds / 3_600L}h ago"
            diffSeconds < 7 * 86_400L -> "${diffSeconds / 86_400L}d ago"
            else -> formatEpochMillis(epochMs).orEmpty()
        }
    }

    fun reconnectDelaySeconds(attempt: Int): Long {
        val safeAttempt = attempt.coerceIn(1, 6)
        return minOf(1L shl (safeAttempt - 1), 30L)
    }

    fun toggleQuestionOption(multiSelect: Boolean, current: Set<String>, label: String): Set<String> =
        if (multiSelect) {
            if (label in current) current - label else current + label
        } else {
            if (label in current) emptySet() else setOf(label)
        }

    fun canSubmitAnswer(selected: Collection<String>, custom: String): Boolean =
        selected.isNotEmpty() || custom.trim().isNotEmpty()

    fun orderedSelectedOptions(options: List<String>, selected: Set<String>): List<String> =
        options.filter { it in selected }

    data class MentionEdit(val text: String, val cursor: Int)

    fun insertMention(
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        rawHandle: String,
    ): MentionEdit {
        val handle = rawHandle.trim().removePrefix("@")
        if (handle.isEmpty()) return MentionEdit(text, selectionStart.coerceIn(0, text.length))
        val start = minOf(selectionStart, selectionEnd).coerceIn(0, text.length)
        val end = maxOf(selectionStart, selectionEnd).coerceIn(start, text.length)
        val leading = if (start > 0 && !text[start - 1].isWhitespace()) " " else ""
        val trailingNeeded = end >= text.length || !text[end].isWhitespace()
        val trailing = if (trailingNeeded) " " else ""
        val inserted = leading + "@" + handle + trailing
        val updated = text.substring(0, start) + inserted + text.substring(end)
        val cursor = start + inserted.length + (if (trailingNeeded) 0 else 1)
        return MentionEdit(updated, cursor)
    }

    fun filterIssues(
        issues: List<TeamIssue>,
        status: TeamIssueStatus?,
        assigneeMemberId: String?,
    ): List<TeamIssue> = issues.filter { issue ->
        val statusOk = status == null || issue.statusKind == status
        val assigneeOk = assigneeMemberId == null ||
            (issue.assigneeType == TeamAssigneeType.MEMBER && issue.assigneeMemberId == assigneeMemberId)
        statusOk && assigneeOk
    }

    fun activitySentence(
        activity: TeamActivity,
        memberNames: Map<String, String>,
        agentNames: Map<String, String>,
    ): String {
        val actor = when (activity.actorType) {
            "member" -> activity.actorId?.let { memberNames[it] } ?: "A teammate"
            "agent" -> activity.actorId?.let { agentNames[it] } ?: "An agent"
            "host" -> "The host"
            else -> "The hub"
        }
        return when (activity.activityType) {
            "issue.assigned" -> "$actor assigned this issue"
            "issue.waiting_host" -> "Waiting for the execution host"
            "issue.claimed" -> "$actor started work"
            "issue.host_offline" -> "The execution host went offline"
            "issue.settled_in_review", "issue.submitted_for_review" -> "$actor submitted this for review"
            "issue.approved" -> "$actor approved this"
            "issue.rework_requested" -> "$actor sent this back with rework instructions"
            "issue.completed" -> "$actor completed this"
            "issue.canceled" -> "$actor canceled this"
            "issue.failed" -> "Execution failed"
            "issue.retried" -> "$actor retried the execution"
            "comment.created" -> "$actor commented"
            "question.created" -> "An agent asked a question"
            "question.answered" -> "$actor answered the question"
            "question.expired" -> "A question expired unanswered"
            "question.withdrawn" -> "The agent withdrew its question"
            "comment.mentioned" -> "$actor mentioned a teammate"
            else -> activity.activityType
        }
    }

    fun isHubCallbackTarget(raw: String, redirectUri: String = TeamHubProtocol.AUTH_CALLBACK_URL): Boolean {
        val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: return false
        val expected = runCatching { URI(redirectUri) }.getOrNull() ?: return false
        return uri.scheme?.lowercase() == expected.scheme?.lowercase() &&
            uri.host?.lowercase() == expected.host?.lowercase() &&
            (uri.path.orEmpty()) == expected.path.orEmpty()
    }

    sealed interface HubOAuthCallback {
        data class Code(val code: String) : HubOAuthCallback
        data class Failure(val message: String) : HubOAuthCallback
        data object Mismatch : HubOAuthCallback
    }

    fun parseHubOAuthCallback(
        raw: String,
        expectedState: String,
        redirectUri: String = TeamHubProtocol.AUTH_CALLBACK_URL,
    ): HubOAuthCallback {
        val trimmed = raw.trim()
        val normalized = if (!trimmed.contains("://") && trimmed.contains("=")) {
            redirectUri + (if ("?" in redirectUri) "&" else "?") + trimmed
        } else trimmed
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return HubOAuthCallback.Failure("The sign-in callback link could not be read.")
        val expected = runCatching { URI(redirectUri) }.getOrNull() ?: return HubOAuthCallback.Failure("Hub redirect URI is invalid.")
        if (uri.scheme?.lowercase() != expected.scheme?.lowercase() ||
            uri.host?.lowercase() != expected.host?.lowercase() ||
            uri.path.orEmpty() != expected.path.orEmpty()
        ) return HubOAuthCallback.Mismatch
        val query = decodeParams(uri.rawQuery)
        val fragment = decodeParams(uri.rawFragment)
        val state = fragment["state"] ?: query["state"]
        if (state.isNullOrEmpty() || expectedState.isEmpty() || state != expectedState) return HubOAuthCallback.Mismatch
        val error = fragment["error"] ?: query["error"]
        if (error != null) {
            val description = fragment["error_description"] ?: query["error_description"]
            return HubOAuthCallback.Failure(
                if (!description.isNullOrBlank()) description else "Hub sign-in was refused ($error).",
            )
        }
        val code = (fragment["code"] ?: query["code"])?.trim().orEmpty()
        return if (code.isEmpty()) HubOAuthCallback.Failure("The hub did not return an authorization code.")
        else HubOAuthCallback.Code(code)
    }

    private fun decodeParams(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split("&")) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = runCatching {
                URLDecoder.decode(if (eq >= 0) part.substring(0, eq) else part, StandardCharsets.UTF_8.name())
            }.getOrNull() ?: continue
            val value = runCatching {
                URLDecoder.decode(if (eq >= 0) part.substring(eq + 1) else "", StandardCharsets.UTF_8.name())
            }.getOrNull() ?: continue
            out[key] = value
        }
        return out
    }
}
