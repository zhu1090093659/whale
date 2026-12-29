package dev.dsh.whale.host

import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.JobStatus
import dev.dsh.whale.session.model.JobView
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.RemoteSession
import dev.dsh.whale.session.model.Roster

data class HostSessionSummaryRow(
    val hostId: String,
    val sessionId: String,
    val title: String,
    val running: Boolean,
    val updatedAt: Double,
) {
    val id: String get() = "$hostId:$sessionId"
    val deepLinkUrl: String? get() = HostDeepLinks.sessionUrl(sessionId, hostId = hostId)
}

data class HostApprovalSummary(
    val hostId: String,
    val approvalId: String,
    val sessionId: String,
    val toolName: String,
    val summary: String,
    val createdAt: Long? = null,
) {
    val id: String get() = "$hostId:$approvalId"
}

data class HostQuestionSummary(
    val hostId: String,
    val key: String,
    val sessionId: String,
    val questionId: String,
    val title: String,
)

data class HostFailureSummary(
    val hostId: String,
    val jobId: String,
    val sessionId: String?,
    val label: String,
    val finishedAt: Double? = null,
) {
    val id: String get() = "$hostId:$jobId"
}

data class HostAggregateSummary(
    val hostId: String,
    val isLive: Boolean,
    val linkWord: String,
    val sessions: List<HostSessionSummaryRow> = emptyList(),
    val approvals: List<HostApprovalSummary> = emptyList(),
    val questions: List<HostQuestionSummary> = emptyList(),
    val failedJobs: List<HostFailureSummary> = emptyList(),
    val hostTag: String? = null,
    val lastUpdatedAtMs: Long? = null,
    val failureText: String? = null,
) {
    val runningCount: Int get() = sessions.count { it.running }
    val waitingCount: Int get() = approvals.size + questions.size
    val failureCount: Int get() = failedJobs.size + (if (failureText == null) 0 else 1)
    val hasAttention: Boolean get() = waitingCount > 0 || failureCount > 0

    val statusLine: String
        get() {
            val parts = mutableListOf<String>()
            if (runningCount > 0) parts += "$runningCount running"
            if (approvals.isNotEmpty()) parts += "${approvals.size} approval${if (approvals.size == 1) "" else "s"}"
            if (questions.isNotEmpty()) parts += "${questions.size} question${if (questions.size == 1) "" else "s"}"
            if (failureCount > 0) parts += "$failureCount failed"
            return if (parts.isEmpty()) (if (isLive) "Idle" else linkWord) else parts.joinToString(" · ")
        }

    companion object {
        fun build(
            hostId: String,
            isLive: Boolean,
            linkWord: String,
            rawSessions: List<RemoteSession>,
            rawApprovals: List<ApprovalPrompt>,
            rawQuestions: List<QuestionRequest> = emptyList(),
            rawJobs: List<JobView> = emptyList(),
            hostTag: String? = null,
            lastUpdatedAtMs: Long? = System.currentTimeMillis(),
            failureText: String? = null,
        ): HostAggregateSummary {
            val visible = rawSessions.filter { it.archived != true }
            // Keep background runs under the same parent as the session roster, including nested runs.
            val running = Roster.runningIDs(visible)
            val rows = visible.map {
                HostSessionSummaryRow(hostId, it.id, it.title, !it.isSubagent && it.id in running, it.updatedAt)
            }
            val approvals = rawApprovals.filter { !it.isSettled && it.id.isNotEmpty() && it.sessionID.isNotEmpty() }.map {
                HostApprovalSummary(hostId, it.id, it.sessionID, it.toolName, it.summary, it.createdAt)
            }
            val questions = rawQuestions.filter { it.state != QuestionRequest.STATE_SETTLED && it.key.isNotEmpty() }.map { request ->
                val first = request.questions.firstOrNull()
                val header = first?.header?.trim()?.takeIf { it.isNotEmpty() }
                val title = header ?: first?.question?.trim()?.takeIf { it.isNotEmpty() } ?: request.key
                HostQuestionSummary(hostId, request.key, request.sessionID, first?.id.orEmpty(), title)
            }
            val failures = rawJobs.filter { it.status == JobStatus.Failed }.sortedByDescending {
                it.finishedAt ?: it.startedAt ?: 0.0
            }.take(20).map {
                HostFailureSummary(hostId, it.id, it.ownerSessionID, it.title, it.finishedAt)
            }
            return HostAggregateSummary(
                hostId = hostId, isLive = isLive, linkWord = linkWord, sessions = rows,
                approvals = approvals, questions = questions, failedJobs = failures,
                hostTag = hostTag, lastUpdatedAtMs = lastUpdatedAtMs, failureText = failureText,
            )
        }
    }
}

data class HostTodoItem(
    val hostId: String,
    val hostAlias: String,
    val kind: Kind,
    val targetId: String,
    val sessionId: String?,
    val approvalId: String?,
    val questionKey: String?,
    val title: String,
    val detail: String,
    val timestampMs: Double,
) {
    enum class Kind(val wire: String) {
        APPROVAL("approval"), QUESTION("question"), FAILED_JOB("failedJob"), HOST_FAILURE("hostFailure")
    }

    val id: String get() = "$hostId|${kind.wire}|$targetId"
    val deepLinkUrl: String?
        get() {
            val sid = sessionId ?: return null
            return HostDeepLinks.sessionUrl(sid, hostId = hostId, approvalId = approvalId, questionKey = questionKey)
        }
}

data class MultiHostOverview(
    val hostCount: Int,
    val liveHostCount: Int,
    val runningCount: Int,
    val waitingCount: Int,
    val failureCount: Int,
    val todos: List<HostTodoItem>,
    val runningRows: List<HostSessionSummaryRow>,
    val byHost: Map<String, HostAggregateSummary> = emptyMap(),
)

object MultiHostAggregator {
    fun overview(
        summaries: List<HostAggregateSummary>,
        aliases: Map<String, String> = emptyMap(),
        preferredOrder: List<String> = emptyList(),
    ): MultiHostOverview {
        val byId = LinkedHashMap<String, HostAggregateSummary>()
        for (summary in summaries) byId[summary.hostId] = summary
        val orderedIds = (preferredOrder.filter { it in byId } + byId.keys.filter { it !in preferredOrder }.sorted()).distinct()
        val ordered = orderedIds.mapNotNull { byId[it] }
        val todos = mutableListOf<HostTodoItem>()
        for (summary in ordered) {
            val alias = aliases[summary.hostId] ?: summary.hostTag ?: summary.hostId
            val stamp = (summary.lastUpdatedAtMs ?: 0L).toDouble()
            for (approval in summary.approvals) {
                todos += HostTodoItem(
                    summary.hostId, alias, HostTodoItem.Kind.APPROVAL, approval.approvalId,
                    approval.sessionId, approval.approvalId, null, approval.summary, approval.toolName,
                    (approval.createdAt ?: summary.lastUpdatedAtMs ?: 0L).toDouble(),
                )
            }
            for (question in summary.questions) {
                todos += HostTodoItem(
                    summary.hostId, alias, HostTodoItem.Kind.QUESTION, question.key,
                    question.sessionId, null, question.key, question.title, "Waiting for an answer", stamp,
                )
            }
            for (failure in summary.failedJobs) {
                todos += HostTodoItem(
                    summary.hostId, alias, HostTodoItem.Kind.FAILED_JOB, failure.jobId,
                    failure.sessionId, null, null, failure.label, "Background job failed", failure.finishedAt ?: 0.0,
                )
            }
            if (summary.failureText != null && !summary.isLive) {
                todos += HostTodoItem(
                    summary.hostId, alias, HostTodoItem.Kind.HOST_FAILURE, summary.hostId,
                    null, null, null, summary.failureText, "Host unreachable", stamp,
                )
            }
        }
        val rank = mapOf(
            HostTodoItem.Kind.APPROVAL to 0,
            HostTodoItem.Kind.QUESTION to 1,
            HostTodoItem.Kind.FAILED_JOB to 2,
            HostTodoItem.Kind.HOST_FAILURE to 3,
        )
        val sorted = todos.sortedWith(
            compareBy<HostTodoItem> { rank[it.kind] ?: 9 }
                .thenByDescending { it.timestampMs }
                .thenBy { it.hostId }
                .thenBy { it.targetId },
        )
        val runningRows = ordered.flatMap { it.sessions }.filter { it.running }.sortedWith(
            compareByDescending<HostSessionSummaryRow> { it.updatedAt }.thenBy { it.id },
        )
        return MultiHostOverview(
            hostCount = ordered.size,
            liveHostCount = ordered.count { it.isLive },
            runningCount = ordered.sumOf { it.runningCount },
            waitingCount = ordered.sumOf { it.waitingCount },
            failureCount = ordered.sumOf { it.failureCount },
            todos = sorted,
            runningRows = runningRows,
            byHost = byId,
        )
    }
}

data class HostRefreshPolicy(
    val autoIntervalMs: Long = 20_000L,
    val eventMinimumGapMs: Long = 10_000L,
) {
    fun shouldAutoRefresh(nowMs: Long, lastAttemptMs: Long?): Boolean =
        lastAttemptMs == null || nowMs - lastAttemptMs >= autoIntervalMs

    fun shouldRefreshForEvent(nowMs: Long, lastEventRefreshMs: Long?): Boolean =
        lastEventRefreshMs == null || nowMs - lastEventRefreshMs >= eventMinimumGapMs
}
