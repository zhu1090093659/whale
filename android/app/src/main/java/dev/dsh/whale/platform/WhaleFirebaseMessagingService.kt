package dev.dsh.whale.platform

import android.content.Context
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.host.PushPresentation
import dev.dsh.whale.host.PushPresentationPlanner
import dev.dsh.whale.team.TeamPushTarget
import dev.dsh.whale.team.TeamHubAccountState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class FcmTokenStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences("whale.fcm.v1", Context.MODE_PRIVATE)
    private val _updates = MutableStateFlow(preferences.getString(KEY_TOKEN, null))
    val updates: StateFlow<String?> = _updates
    var token: String?
        get() = preferences.getString(KEY_TOKEN, null)
        set(value) {
            preferences.edit().putString(KEY_TOKEN, value).apply()
            _updates.value = value
        }
    companion object {
        private const val KEY_TOKEN = "fcm-token"
    }
}

class WhaleFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        (application as WhaleApplication).core.fcmPush.onToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val app = application as WhaleApplication
        val notifications = app.core.notifications
        val data = message.data
        val teamTarget = TeamPushTarget.fromData(data)
        if (teamTarget != null) {
            if (app.services.teamAccount.state.value !is TeamHubAccountState.SignedIn) return
            notifications.showTeamIssue(teamTarget.teamId, teamTarget.issueId, teamTarget.event.wire)
            return
        }
        val plan = PushPresentationPlanner.plan(
            data = data,
            notificationTitle = message.notification?.title,
            notificationBody = message.notification?.body,
            isKnownHostId = { id -> app.services.hosts.host(id) != null },
            resolveHostTag = { tag -> app.services.hostIdForPushTag(tag) },
        )
        if (plan == null) {
            app.core.log.write("PUSH", "FCM data payload lacked a usable session target")
            return
        }
        when (plan) {
            is PushPresentation.Approval -> {
                if (!plan.actionsEnabled) {
                    app.core.log.write("PUSH", "FCM approval push without exact aid; action buttons suppressed")
                }
                notifications.showApproval(
                    sessionId = plan.sessionId, id = plan.approvalId, summary = plan.summary,
                    toolName = plan.toolName, hostId = plan.hostId, hostTag = plan.hostTag,
                    actionsEnabled = plan.actionsEnabled,
                )
            }
            is PushPresentation.Question -> notifications.showQuestion(
                sessionId = plan.sessionId, callId = plan.callId, questionId = plan.questionId,
                question = plan.question, options = emptyList(), actionsEnabled = false,
                hostId = plan.hostId, hostTag = plan.hostTag,
            )
            is PushPresentation.Turn -> notifications.showTurn(
                plan.sessionId, plan.title, plan.text, hostId = plan.hostId, hostTag = plan.hostTag,
            )
        }
        app.services.onPushReceived(
            hostId = when (plan) {
                is PushPresentation.Approval -> plan.hostId
                is PushPresentation.Question -> plan.hostId
                is PushPresentation.Turn -> plan.hostId
            },
            hostTag = when (plan) {
                is PushPresentation.Approval -> plan.hostTag
                is PushPresentation.Question -> plan.hostTag
                is PushPresentation.Turn -> plan.hostTag
            },
            sessionId = when (plan) {
                is PushPresentation.Approval -> plan.sessionId
                is PushPresentation.Question -> plan.sessionId
                is PushPresentation.Turn -> plan.sessionId
            },
        )
    }
}
