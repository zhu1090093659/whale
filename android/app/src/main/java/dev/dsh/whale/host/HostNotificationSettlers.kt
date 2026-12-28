package dev.dsh.whale.host

import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.emptyPayload
import dev.dsh.whale.ops.OpsCapability
import dev.dsh.whale.ops.OpsCode
import dev.dsh.whale.ops.OpsErrorInfo
import dev.dsh.whale.ops.OpsTransport
import dev.dsh.whale.ops.OpsMethod
import dev.dsh.whale.session.model.ApprovalListAnswer
import dev.dsh.whale.session.model.ApprovalPrompt
import dev.dsh.whale.session.model.QuestionAnswer
import dev.dsh.whale.session.model.QuestionRequest
import dev.dsh.whale.session.model.Questions
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface ApprovalSettleOutcome {
    data object Resolved : ApprovalSettleOutcome
    data object NotOpen : ApprovalSettleOutcome
    data class NotSent(val reason: String) : ApprovalSettleOutcome
    data class Uncertain(val reason: String) : ApprovalSettleOutcome
}

/**
 * Settles ONE exact approval id on ONE target host transport.
 * Never falls back to a session-latest card, never approves on another host, never retries a write blindly.
 */
object ApprovalActionSettler {
    suspend fun settle(
        transport: OpsTransport,
        sessionId: String,
        approvalId: String,
        decision: String,
        linkIsLive: Boolean = transport.link.value is LinkState.Live,
    ): ApprovalSettleOutcome {
        if (!linkIsLive) return ApprovalSettleOutcome.NotSent("host link is not live")
        if (!HostDeepLinks.validIdentifier(sessionId) || !HostDeepLinks.validIdentifier(approvalId) || decision !in ApprovalPrompt.DECISIONS) {
            return ApprovalSettleOutcome.NotSent("approval settlement arguments are invalid")
        }
        val preflight = runCatching { transport.request(ProtocolV1.Method.APPROVAL_LIST, emptyPayload()) }
        preflight.onSuccess { body ->
            val pending = ApprovalListAnswer.parse(body)
            if (pending != null && pending.isUsableForReconciliation &&
                pending.rows.none { !it.isSettled && it.id == approvalId && it.sessionID == sessionId }
            ) {
                return ApprovalSettleOutcome.NotOpen
            }
        }.onFailure { error ->
            val info = OpsErrorInfo.from(error)
            val unsupported = info.code == OpsCode.UNKNOWN_METHOD || info.code == ProtocolV1.Code.APPROVAL_LIST_UNAVAILABLE
            if (!unsupported) return ApprovalSettleOutcome.NotSent("approval.list: ${info.code ?: "unavailable"}")
            // Older bridge without approval.list: approval.resolve still carries the exact id (never session-latest).
        }
        return try {
            transport.request(ProtocolV1.Method.APPROVAL_RESOLVE, buildJsonObject {
                put("id", approvalId)
                put("decision", decision)
            })
            ApprovalSettleOutcome.Resolved
        } catch (error: BridgeRequestFailure.Refused) {
            when (error.failure.code) {
                ProtocolV1.Code.APPROVAL_UNKNOWN -> ApprovalSettleOutcome.NotOpen
                else -> ApprovalSettleOutcome.NotSent(error.failure.code)
            }
        } catch (error: BridgeRequestFailure.Timeout) {
            ApprovalSettleOutcome.Uncertain("approval.resolve timed out; verify on host")
        } catch (error: BridgeRequestFailure.Disconnected) {
            ApprovalSettleOutcome.Uncertain("connection dropped during approval.resolve; verify on host")
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            val info = OpsErrorInfo.from(error)
            if (info.code == ProtocolV1.Code.APPROVAL_UNKNOWN) ApprovalSettleOutcome.NotOpen
            else ApprovalSettleOutcome.NotSent(info.code ?: "not-sent")
        }
    }
}

sealed interface QuestionSettleOutcome {
    data object Resolved : QuestionSettleOutcome
    data object NotOpen : QuestionSettleOutcome
    data class NotSent(val reason: String) : QuestionSettleOutcome
    data class Uncertain(val reason: String) : QuestionSettleOutcome
}

/** Re-reads question.list truth on the target host and sends one exact question.answer. */
object QuestionActionSettler {
    suspend fun settle(
        transport: OpsTransport,
        key: String,
        questionId: String,
        option: String?,
        custom: String? = null,
        expectedSessionId: String? = null,
        linkIsLive: Boolean = transport.link.value is LinkState.Live,
    ): QuestionSettleOutcome {
        if (!linkIsLive) return QuestionSettleOutcome.NotSent("host link is not live")
        val parts = key.split('/')
        if (parts.size != 2 || parts.any { !HostDeepLinks.validIdentifier(it) }) return QuestionSettleOutcome.NotSent("question key malformed")
        if (expectedSessionId != null && expectedSessionId != parts[0]) return QuestionSettleOutcome.NotSent("question session mismatch")
        val cleanOption = option?.takeIf { it.isNotBlank() }
        val cleanCustom = custom?.trim()?.takeIf { it.isNotEmpty() }
        if (!HostDeepLinks.validIdentifier(questionId) || (cleanOption == null && cleanCustom == null)) {
            return QuestionSettleOutcome.NotSent("question answer arguments are invalid")
        }
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && ProtocolV1.Capability.QUESTION_LIST !in caps) {
            return QuestionSettleOutcome.NotSent("question.list unsupported on host")
        }
        val list = try {
            Questions.parseList(transport.request(ProtocolV1.Method.QUESTION_LIST, Questions.listRequest))
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            return QuestionSettleOutcome.NotSent("question.list failed (${OpsErrorInfo.from(error).code ?: "error"})")
        } ?: return QuestionSettleOutcome.NotSent("question.list unreadable")

        val request = list.rows.map { it.request }.firstOrNull {
            it.key == key && it.sessionID == parts[0] && it.state != QuestionRequest.STATE_SETTLED
        } ?: return QuestionSettleOutcome.NotOpen
        val question = request.questions.firstOrNull { it.id == questionId } ?: return QuestionSettleOutcome.NotOpen
        if (cleanOption != null && (question.multiSelect || question.options.none { it.label == cleanOption })) {
            return QuestionSettleOutcome.NotOpen
        }
        return try {
            transport.request(
                ProtocolV1.Method.QUESTION_ANSWER,
                Questions.answerRequest(
                    sessionID = request.sessionID,
                    callID = request.callID,
                    answers = listOf(QuestionAnswer(id = questionId, selected = listOfNotNull(cleanOption), custom = cleanCustom)),
                ),
            )
            QuestionSettleOutcome.Resolved
        } catch (error: BridgeRequestFailure.Refused) {
            if (error.failure.code == ProtocolV1.Code.QUESTION_UNKNOWN) QuestionSettleOutcome.NotOpen
            else QuestionSettleOutcome.NotSent(error.failure.code)
        } catch (error: BridgeRequestFailure.Timeout) {
            QuestionSettleOutcome.Uncertain("question.answer timed out; verify on host")
        } catch (error: BridgeRequestFailure.Disconnected) {
            QuestionSettleOutcome.Uncertain("connection dropped during question.answer; verify on host")
        } catch (error: Throwable) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            QuestionSettleOutcome.NotSent(OpsErrorInfo.from(error).code ?: "not-sent")
        }
    }
}
