package dev.dsh.whale.platform

import android.content.Context
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.host.PushPreferencesWire
import dev.dsh.whale.host.PushPresentation
import dev.dsh.whale.host.PushPresentationPlanner
import dev.dsh.whale.team.TeamHubAccountState
import dev.dsh.whale.team.TeamPushTarget

internal object FcmBackend {
    fun initialState(context: Context): FcmAvailability = try {
        val result = GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context)
        if (result == ConnectionResult.SUCCESS) FcmAvailability.REQUESTING else FcmAvailability.NO_PLAY_SERVICES
    } catch (_: Exception) {
        FcmAvailability.NO_PLAY_SERVICES
    }

    fun requestToken(callback: (String?) -> Unit) {
        try {
            val messaging = FirebaseMessaging.getInstance()
            messaging.isAutoInitEnabled = true
            messaging.token.addOnCompleteListener { callback(if (it.isSuccessful) it.result else null) }
        } catch (_: Exception) {
            callback(null)
        }
    }
}

class WhaleFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        (application as WhaleApplication).services.fcmPush.onToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val app = application as WhaleApplication
        val services = app.services
        if (!services.fcmPush.enabled) return
        val notifications = app.core.notifications
        val data = message.data
        val teamTarget = TeamPushTarget.fromData(data)
        if (teamTarget != null) {
            if (services.teamAccount.state.value !is TeamHubAccountState.SignedIn) return
            notifications.showTeamIssue(teamTarget.teamId, teamTarget.issueId, teamTarget.event.wire)
            return
        }
        val plan = PushPresentationPlanner.plan(
            data = data,
            notificationTitle = message.notification?.title,
            notificationBody = message.notification?.body,
            isKnownHostId = { id -> services.hosts.host(id) != null },
            resolveHostTag = services::hostIdForPushTag,
            singleHostId = services.hosts.hosts.singleOrNull()?.id,
        ) ?: return
        // Legacy notifications without a host marker are ambiguous once there are multiple pairings.
        val hostId = plan.hostId ?: return
        services.onPushReceived(hostId, plan.hostTag, plan.sessionId)
        if (hostId == services.hosts.activeId && app.core.notificationCoordinator.isVisible(plan.sessionId)) return
        val event = when (plan) {
            is PushPresentation.Approval -> "approval"
            is PushPresentation.Question -> "question"
            is PushPresentation.Turn -> "turn"
        }
        if (!PushPreferencesWire.shouldDeliverLocally(services.pushPreferences.value, event, plan.sessionId)) return
        when (plan) {
            is PushPresentation.Approval -> notifications.showApproval(
                sessionId = plan.sessionId, id = plan.approvalId, summary = plan.summary,
                toolName = plan.toolName, hostId = hostId, hostTag = plan.hostTag, actionsEnabled = plan.actionsEnabled,
            )
            is PushPresentation.Question -> notifications.showQuestion(
                sessionId = plan.sessionId, callId = plan.callId, questionId = plan.questionId,
                question = plan.question, options = emptyList(), actionsEnabled = false,
                hostId = hostId, hostTag = plan.hostTag,
            )
            is PushPresentation.Turn -> notifications.showTurn(
                plan.sessionId, plan.title, plan.text, hostId = hostId, hostTag = plan.hostTag,
            )
        }
    }
}
