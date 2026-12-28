package dev.dsh.whale.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.core.LinkState
import dev.dsh.whale.host.ApprovalActionSettler
import dev.dsh.whale.host.ApprovalSettleOutcome
import dev.dsh.whale.host.QuestionActionSettler
import dev.dsh.whale.host.QuestionSettleOutcome
import dev.dsh.whale.ops.BridgeClientOpsTransport
import dev.dsh.whale.ops.OpsTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/** Executes one exact approval/question action on the originating host, never on another host and never blindly retried. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as WhaleApplication
        val pending = goAsync()
        app.core.scope.launch {
            var clearNotification = false
            try {
                withTimeout(9_000L) {
                    when (intent.action) {
                        NotificationController.ACTION_APPROVAL -> {
                            val target = resolveTargetTransport(app, intent)
                            if (target == null) {
                                clearNotification = false
                                app.core.notifications.showActionStatus("Approval not sent", "Target host is not connected or could not be identified.")
                            } else {
                                val approvalId = intent.getStringExtra(NotificationController.EXTRA_ID).orEmpty()
                                val sessionId = intent.getStringExtra(NotificationController.EXTRA_SESSION_ID).orEmpty()
                                val decision = intent.getStringExtra(NotificationController.EXTRA_DECISION).orEmpty()
                                when (val result = ApprovalActionSettler.settle(target.transport, sessionId, approvalId, decision, linkIsLive = target.isLive)) {
                                    ApprovalSettleOutcome.Resolved -> {
                                        clearNotification = true
                                        app.core.log.write("PUSH", "notification approval settled on target host")
                                    }
                                    ApprovalSettleOutcome.NotOpen -> {
                                        clearNotification = true
                                        app.core.log.write("PUSH", "notification approval already closed; nothing sent")
                                    }
                                    is ApprovalSettleOutcome.Uncertain -> {
                                        clearNotification = true
                                        app.core.notifications.showActionStatus("Approval unconfirmed", "Connection dropped or timed out. Check the host before retrying; nothing was re-sent.")
                                    }
                                    is ApprovalSettleOutcome.NotSent -> {
                                        app.core.log.write("PUSH", "notification approval not sent")
                                        app.core.notifications.showActionStatus("Approval not sent", "The host did not accept the decision. Open Whale to inspect.")
                                    }
                                }
                            }
                        }
                        NotificationController.ACTION_QUESTION -> {
                            val target = resolveTargetTransport(app, intent)
                            if (target == null) {
                                app.core.notifications.showActionStatus("Reply not sent", "Target host is not connected or could not be identified.")
                            } else {
                                val sessionId = intent.getStringExtra(NotificationController.EXTRA_SESSION_ID).orEmpty()
                                val callId = intent.getStringExtra(NotificationController.EXTRA_ID).orEmpty()
                                val key = intent.getStringExtra(NotificationController.EXTRA_QUESTION_KEY)?.takeIf { it.isNotBlank() }
                                    ?: "$sessionId/$callId"
                                val custom = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(NotificationController.EXTRA_CUSTOM)?.toString()
                                val selected = intent.getStringExtra(NotificationController.EXTRA_SELECTED)
                                val questionId = intent.getStringExtra(NotificationController.EXTRA_QUESTION_ID).orEmpty()
                                when (val result = QuestionActionSettler.settle(
                                    transport = target.transport, key = key, questionId = questionId,
                                    option = selected, custom = custom, expectedSessionId = sessionId, linkIsLive = target.isLive,
                                )) {
                                    QuestionSettleOutcome.Resolved -> { clearNotification = true }
                                    QuestionSettleOutcome.NotOpen -> { clearNotification = true }
                                    is QuestionSettleOutcome.Uncertain -> {
                                        clearNotification = true
                                        app.core.notifications.showActionStatus("Reply unconfirmed", "Connection dropped or timed out. Check the host before retrying; nothing was re-sent.")
                                    }
                                    is QuestionSettleOutcome.NotSent -> {
                                        app.core.notifications.showActionStatus("Reply not sent", "The host did not accept the answer. Open Whale to inspect.")
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                app.core.log.write("PUSH", "notification action failed: ${error.javaClass.simpleName}")
            } finally {
                if (clearNotification) intent.getStringExtra(NotificationController.EXTRA_NOTIFICATION_KEY)?.let(app.core.notifications::cancel)
                pending.finish()
            }
        }
    }

    private class Target(val transport: OpsTransport, val isLive: Boolean)

    private suspend fun resolveTargetTransport(app: WhaleApplication, intent: Intent): Target? {
        val services = app.services
        val explicitHostId = intent.getStringExtra(NotificationController.EXTRA_HOST_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val hostTag = intent.getStringExtra(NotificationController.EXTRA_HOST_TAG)?.trim()?.takeIf { it.isNotEmpty() }
        val hostId = when {
            explicitHostId != null -> services.hosts.host(explicitHostId)?.id ?: return null
            hostTag != null -> services.hostIdForPushTag(hostTag) ?: return null
            else -> services.hosts.activeId
        }
        if (hostId == null || hostId == services.hosts.activeId) {
            val live = app.core.bridge.link.value.let { it is LinkState.Live && it.paired }
            return Target(BridgeClientOpsTransport(app.core.bridge), live)
        }
        // Non-active host: only use its controlled pool socket; never send to the active socket by mistake.
        val transport = services.liveTransportForHost(hostId, timeoutMs = 4_000L) ?: return null
        return Target(transport, true)
    }
}
