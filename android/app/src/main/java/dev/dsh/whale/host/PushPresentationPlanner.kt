package dev.dsh.whale.host

/** Pure decision for FCM data-only push rendering (kept Android-free for JVM unit tests). */
sealed interface PushPresentation {
    data class Approval(
        val sessionId: String,
        val approvalId: String,
        val summary: String,
        val toolName: String,
        val hostId: String?,
        val hostTag: String?,
        val actionsEnabled: Boolean,
    ) : PushPresentation

    data class Question(
        val sessionId: String,
        val callId: String,
        val questionId: String,
        val question: String,
        val hostId: String?,
        val hostTag: String?,
    ) : PushPresentation

    data class Turn(
        val sessionId: String,
        val title: String,
        val text: String,
        val hostId: String?,
        val hostTag: String?,
    ) : PushPresentation
}

object PushPresentationPlanner {
    fun plan(
        data: Map<String, String>,
        notificationTitle: String? = null,
        notificationBody: String? = null,
        isKnownHostId: (String) -> Boolean = { false },
        resolveHostTag: (String?) -> String? = { null },
    ): PushPresentation? {
        val target = HostDeepLinks.pushTarget(data) ?: return null
        val hostId = when {
            target.hostId != null && isKnownHostId(target.hostId) -> target.hostId
            else -> resolveHostTag(target.hostTag)
        }
        val event = data["st"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: data["type"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: target.event
        val title = data["title"]?.takeIf { it.isNotBlank() } ?: notificationTitle ?: "Whale session"
        val body = data["body"]?.takeIf { it.isNotBlank() } ?: notificationBody ?: when (event) {
            "approval" -> "An approval is waiting"
            "question" -> "A question is waiting"
            "turn-error" -> "The turn ended with an error"
            else -> "The turn is ready for review"
        }
        val isApprovalPush = event.equals("approval", ignoreCase = true) ||
            event.equals("approval_request", ignoreCase = true) ||
            data["type"] == "approval" || target.approvalId != null

        return when {
            isApprovalPush -> {
                val aid = target.approvalId
                PushPresentation.Approval(
                    sessionId = target.sessionId,
                    approvalId = if (aid.isNullOrBlank() || target.approvalConflict) "" else aid,
                    summary = body,
                    toolName = data["toolName"]?.takeIf { it.isNotBlank() } ?: "DSH",
                    hostId = hostId,
                    hostTag = target.hostTag,
                    actionsEnabled = !aid.isNullOrBlank() && !target.approvalConflict,
                )
            }
            target.isQuestionEvent -> {
                val key = target.questionKey.orEmpty()
                val callId = if (key.startsWith(target.sessionId + "/")) key.substringAfter('/') else key
                PushPresentation.Question(
                    sessionId = target.sessionId,
                    callId = callId.ifBlank { "pending" },
                    questionId = "",
                    question = body,
                    hostId = hostId,
                    hostTag = target.hostTag,
                )
            }
            else -> PushPresentation.Turn(
                sessionId = target.sessionId,
                title = title,
                text = body,
                hostId = hostId,
                hostTag = target.hostTag,
            )
        }
    }
}
