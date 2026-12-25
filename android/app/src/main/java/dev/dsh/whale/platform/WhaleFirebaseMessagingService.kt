package dev.dsh.whale.platform

import android.content.Context
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.team.TeamHubAccountState
import dev.dsh.whale.team.TeamPushTarget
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
        val session = data["s"] ?: data["sessionId"] ?: return
        val event = data["st"] ?: data["type"]
        val title = data["title"] ?: message.notification?.title ?: "Whale session"
        val body = data["body"] ?: message.notification?.body ?: when (event) {
            "approval" -> "An approval is waiting"
            "question" -> "A question is waiting"
            "turn-error" -> "The turn ended with an error"
            else -> "The turn is ready for review"
        }
        // Remote push is a hint only. The session screen reads the live approval/question state.
        notifications.showTurn(session, title, body)
    }
}
