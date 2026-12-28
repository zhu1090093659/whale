package dev.dsh.whale.platform

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import dev.dsh.whale.MainActivity
import dev.dsh.whale.R
import dev.dsh.whale.host.HostDeepLinks
import dev.dsh.whale.session.DeepLink

class NotificationController(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)

    init {
        createChannel(CHANNEL_WAITING, "Questions and approvals", NotificationManager.IMPORTANCE_HIGH)
        createChannel(CHANNEL_TURNS, "Session updates", NotificationManager.IMPORTANCE_DEFAULT)
        createChannel(CHANNEL_LIVE, "Active remote sessions", NotificationManager.IMPORTANCE_LOW)
    }

    fun showApproval(
        sessionId: String,
        id: String,
        summary: String,
        toolName: String,
        hostId: String? = null,
        hostTag: String? = null,
        actionsEnabled: Boolean = true,
    ) {
        val safeAid = id.trim().takeIf { it.isNotEmpty() }
        val baseUri = DeepLink.sessionUrl(sessionId, safeAid)
        val uri = HostDeepLinks.sessionUrl(sessionId, hostId = hostId, approvalId = safeAid, hostTag = hostTag) ?: baseUri
        val key = approvalKey(id, hostId)
        val content = contentIntent(uri, key)
        val builder = base(CHANNEL_WAITING, "Approval required", content)
            .setContentText(summary)
            .setSubText(if (hostTag.isNullOrBlank()) toolName else "$toolName · $hostTag")
            .setStyle(NotificationCompat.BigTextStyle().bigText(summary))
        // Never render approve/reject buttons without an exact approval id: silence is not consent.
        if (actionsEnabled && safeAid != null) {
            val allow = actionIntent(ACTION_APPROVAL, safeAid, key).apply {
                putExtra(EXTRA_DECISION, "allowed-once")
                putExtra(EXTRA_SESSION_ID, sessionId)
                hostId?.let { putExtra(EXTRA_HOST_ID, it) }
                hostTag?.let { putExtra(EXTRA_HOST_TAG, it) }
            }
            val reject = actionIntent(ACTION_APPROVAL, safeAid, key).apply {
                putExtra(EXTRA_DECISION, "rejected")
                putExtra(EXTRA_SESSION_ID, sessionId)
                hostId?.let { putExtra(EXTRA_HOST_ID, it) }
                hostTag?.let { putExtra(EXTRA_HOST_TAG, it) }
            }
            builder.addAction(0, "Allow once", PendingIntent.getBroadcast(context, requestCode("$key:allow"), allow, FLAGS))
                .addAction(0, "Reject", PendingIntent.getBroadcast(context, requestCode("$key:reject"), reject, FLAGS))
        }
        post(key, builder.build())
    }

    fun showQuestion(
        sessionId: String,
        callId: String,
        questionId: String,
        question: String,
        options: List<String>,
        actionsEnabled: Boolean = true,
        hostId: String? = null,
        hostTag: String? = null,
    ) {
        val questionKey = "$sessionId/$callId"
        val key = questionNotificationKey(sessionId, callId, questionId, hostId)
        val answerUri = buildString {
            append("whale://answer?session=").append(HostDeepLinks.percentEncode(sessionId))
            append("&key=").append(HostDeepLinks.percentEncode(questionKey))
            hostId?.takeIf { it.isNotBlank() }?.let { append("&hostId=").append(HostDeepLinks.percentEncode(it)) }
            hostTag?.takeIf { it.isNotBlank() }?.let { append("&hostTag=").append(HostDeepLinks.percentEncode(it)) }
        }
        val builder = base(CHANNEL_WAITING, "Question from Whale", contentIntent(answerUri, key))
            .setContentText(question)
            .setStyle(NotificationCompat.BigTextStyle().bigText(question))
        if (actionsEnabled) options.take(2).forEachIndexed { index, option ->
            val intent = actionIntent(ACTION_QUESTION, callId, key).apply {
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_QUESTION_KEY, questionKey)
                putExtra(EXTRA_QUESTION_ID, questionId)
                putExtra(EXTRA_SELECTED, option)
                hostId?.let { putExtra(EXTRA_HOST_ID, it) }
                hostTag?.let { putExtra(EXTRA_HOST_TAG, it) }
            }
            builder.addAction(0, option.take(24), PendingIntent.getBroadcast(context, requestCode("$key:q:$questionId:$index"), intent, FLAGS))
        }
        if (actionsEnabled) {
            val remoteInput = RemoteInput.Builder(EXTRA_CUSTOM).setLabel("Reply").build()
            val custom = actionIntent(ACTION_QUESTION, callId, key).apply {
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_QUESTION_KEY, questionKey)
                putExtra(EXTRA_QUESTION_ID, questionId)
                hostId?.let { putExtra(EXTRA_HOST_ID, it) }
                hostTag?.let { putExtra(EXTRA_HOST_TAG, it) }
            }
            builder.addAction(NotificationCompat.Action.Builder(0, "Custom reply", PendingIntent.getBroadcast(context, requestCode("$key:q:$questionId:custom"), custom, FLAGS_MUTABLE))
                .addRemoteInput(remoteInput).build())
        }
        post(key, builder.build())
    }

    fun showTurn(sessionId: String, title: String, text: String, hostId: String? = null, hostTag: String? = null) {
        val key = turnKey(sessionId, hostId)
        val uri = HostDeepLinks.sessionUrl(sessionId, hostId = hostId, hostTag = hostTag) ?: DeepLink.sessionUrl(sessionId)
        post(key, base(CHANNEL_TURNS, title, contentIntent(uri, key))
            .setContentText(text).setStyle(NotificationCompat.BigTextStyle().bigText(text)).build())
    }

    /** Metadata-only outcome notice when a background notification action could not be confirmed. */
    fun showActionStatus(title: String, message: String) {
        val key = "action-status"
        post(key, base(CHANNEL_TURNS, title, contentIntent("whale://root", key))
            .setContentText(message).setStyle(NotificationCompat.BigTextStyle().bigText(message)).build())
    }

    fun showTeamIssue(teamId: String?, issueId: String, event: String) {
        val uri = Uri.Builder().scheme("whale").authority("team").appendPath("issue").appendPath(issueId).apply {
            teamId?.let { appendQueryParameter("team", it) }
        }.build().toString()
        val body = when (event) {
            "question_asked" -> "A team question is waiting"
            "review_requested" -> "A review is waiting"
            "mentioned" -> "You were mentioned"
            else -> "An issue was assigned to you"
        }
        post("team:$issueId", base(CHANNEL_TURNS, "Team update", contentIntent(uri, "team:$issueId")).setContentText(body).build())
    }

    fun liveNotification(sessionId: String, title: String, detail: String): Notification =
        base(CHANNEL_LIVE, title, contentIntent(DeepLink.sessionUrl(sessionId), "live:$sessionId"))
            .setContentText(detail).setOngoing(true).setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE).build()

    fun cancel(key: String) { manager.cancel(key, NOTIFICATION_ID) }

    private fun base(channel: String, title: String, content: PendingIntent) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_stat_notification)
        .setColor(Color.rgb(65, 118, 230))
        .setContentTitle(title)
        .setContentIntent(content)
        .setAutoCancel(true)
        .setCategory(NotificationCompat.CATEGORY_MESSAGE)
        .setPriority(NotificationCompat.PRIORITY_HIGH)

    private fun contentIntent(uri: String, key: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            data = Uri.parse(uri)
        }
        return PendingIntent.getActivity(context, requestCode(key), intent, FLAGS)
    }

    private fun actionIntent(action: String, id: String, key: String) = Intent(context, NotificationActionReceiver::class.java).apply {
        this.action = action
        data = Uri.parse("whale://notification-action/" + HostDeepLinks.percentEncode(key))
        putExtra(EXTRA_ID, id)
        putExtra(EXTRA_NOTIFICATION_KEY, key)
    }

    private fun post(key: String, notification: Notification) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try { manager.notify(key, NOTIFICATION_ID, notification) } catch (_: SecurityException) { }
    }

    private fun createChannel(id: String, name: String, importance: Int) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(id, name, importance))
    }

    companion object {
        const val CHANNEL_WAITING = "waiting.v1"
        const val CHANNEL_TURNS = "turns.v1"
        const val CHANNEL_LIVE = "live.v1"
        const val ACTION_APPROVAL = "whale.action.APPROVAL"
        const val ACTION_QUESTION = "whale.action.QUESTION"
        const val EXTRA_ID = "id"
        const val EXTRA_DECISION = "decision"
        const val EXTRA_SESSION_ID = "sessionId"
        const val EXTRA_QUESTION_ID = "questionId"
        const val EXTRA_QUESTION_KEY = "questionKey"
        const val EXTRA_SELECTED = "selected"
        const val EXTRA_CUSTOM = "custom"
        const val EXTRA_HOST_ID = "hostId"
        const val EXTRA_HOST_TAG = "hostTag"
        const val EXTRA_NOTIFICATION_KEY = "notificationKey"
        private const val NOTIFICATION_ID = 1
        private const val FLAGS = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        private const val FLAGS_MUTABLE = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE

        fun approvalKey(id: String, hostId: String? = null): String =
            if (hostId.isNullOrBlank()) "approval:$id" else "approval:$hostId:$id"

        fun turnKey(sessionId: String, hostId: String? = null): String =
            if (hostId.isNullOrBlank()) "turn:$sessionId" else "turn:$hostId:$sessionId"

        fun questionNotificationKey(sessionId: String, callId: String, questionId: String, hostId: String? = null): String =
            if (hostId.isNullOrBlank()) "question:$sessionId/$callId:$questionId" else "question:$hostId:$sessionId/$callId:$questionId"

        fun requestCode(key: String): Int = key.hashCode()
    }
}
