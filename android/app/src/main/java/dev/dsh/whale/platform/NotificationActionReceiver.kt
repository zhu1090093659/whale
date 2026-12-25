package dev.dsh.whale.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import dev.dsh.whale.WhaleApplication
import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.ProtocolV1
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as WhaleApplication
        val pending = goAsync()
        app.core.scope.launch {
            var clearNotification = false
            try {
                withTimeout(8_000) {
                    when (intent.action) {
                        NotificationController.ACTION_APPROVAL -> app.core.bridge.request(
                            ProtocolV1.Method.APPROVAL_RESOLVE,
                            buildJsonObject {
                                put("id", intent.getStringExtra(NotificationController.EXTRA_ID).orEmpty())
                                put("decision", intent.getStringExtra(NotificationController.EXTRA_DECISION).orEmpty())
                            },
                        )
                        NotificationController.ACTION_QUESTION -> {
                            val custom = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(NotificationController.EXTRA_CUSTOM)?.toString()
                            val selected = intent.getStringExtra(NotificationController.EXTRA_SELECTED)
                            app.core.bridge.request(ProtocolV1.Method.QUESTION_ANSWER, buildJsonObject {
                                put("sessionId", intent.getStringExtra(NotificationController.EXTRA_SESSION_ID).orEmpty())
                                put("callId", intent.getStringExtra(NotificationController.EXTRA_ID).orEmpty())
                                putJsonArray("answers") {
                                    add(buildJsonObject {
                                        put("id", intent.getStringExtra(NotificationController.EXTRA_QUESTION_ID).orEmpty())
                                        put("selected", JsonArray(listOfNotNull(selected).map(::JsonPrimitive)))
                                        if (!custom.isNullOrBlank()) put("custom", custom)
                                    })
                                }
                            })
                        }
                    }
                }
                clearNotification = true
            } catch (error: BridgeRequestFailure.Refused) {
                if (error.failure.code in setOf(ProtocolV1.Code.APPROVAL_UNKNOWN, ProtocolV1.Code.QUESTION_UNKNOWN)) {
                    clearNotification = true
                } else app.core.log.write("PUSH", "notification action failed: ${error.failure.code}")
            } catch (error: Exception) {
                app.core.log.write("PUSH", "notification action failed: ${error.message}")
            } finally {
                if (clearNotification) intent.getStringExtra(NotificationController.EXTRA_NOTIFICATION_KEY)?.let(app.core.notifications::cancel)
                pending.finish()
            }
        }
    }
}
