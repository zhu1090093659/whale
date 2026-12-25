package dev.dsh.whale.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import dev.dsh.whale.MainActivity
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.boolOrNull
import dev.dsh.whale.core.int
import dev.dsh.whale.core.string
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

data class WidgetSession(val id: String, val title: String, val running: Boolean)
data class WidgetSnapshot(val sessions: List<WidgetSession>, val waitingCount: Int)

class WidgetSnapshotStore(private val context: Context) {
    private val file = File(context.filesDir, "widget-snapshot.json")

    suspend fun write(snapshot: WidgetSnapshot) = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("version", 1)
            put("waitingCount", snapshot.waitingCount)
            putJsonArray("sessions") {
                snapshot.sessions.take(6).forEach { session -> add(buildJsonObject {
                    put("id", session.id)
                    put("title", session.title)
                    put("running", session.running)
                }) }
            }
        }
        val temporary = File(file.parentFile, "${file.name}.tmp")
        temporary.writeText(body.toString())
        if (!temporary.renameTo(file)) throw IllegalStateException("could not update widget snapshot")
        WhaleWidget().updateAll(context)
    }

    suspend fun read(): WidgetSnapshot = withContext(Dispatchers.IO) {
        val root = runCatching { WireJson.parseToJsonElement(file.readText()) as? JsonObject }.getOrNull() ?: return@withContext WidgetSnapshot(emptyList(), 0)
        val sessions = root.array("sessions")?.mapNotNull { value ->
            val item = value as? JsonObject ?: return@mapNotNull null
            val id = item.string("id") ?: return@mapNotNull null
            WidgetSession(id, item.string("title")?.ifBlank { null } ?: id, item["running"].boolOrNull == true)
        }.orEmpty()
        WidgetSnapshot(sessions, root.int("waitingCount") ?: 0)
    }
}

class WhaleWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val snapshot = WidgetSnapshotStore(context).read()
        provideContent { WhaleWidgetContent(snapshot) }
    }
}

@Composable
private fun WhaleWidgetContent(snapshot: WidgetSnapshot) {
    val context = androidx.glance.LocalContext.current
    Column(GlanceModifier.fillMaxSize().background(GlanceTheme.colors.background).padding(16.dp)) {
        Row(GlanceModifier.fillMaxWidth()) {
            Text("Whale", style = TextStyle(color = GlanceTheme.colors.onSurface, fontWeight = FontWeight.Bold))
            Spacer(GlanceModifier.defaultWeight())
            if (snapshot.waitingCount > 0) Text("${snapshot.waitingCount} waiting", style = TextStyle(color = GlanceTheme.colors.primary))
        }
        Spacer(GlanceModifier.height(12.dp))
        if (snapshot.sessions.isEmpty()) {
            Text("No recent sessions", style = TextStyle(color = GlanceTheme.colors.onSurfaceVariant))
        } else snapshot.sessions.take(4).forEach { session ->
            val intent = Intent(context, MainActivity::class.java).apply { data = Uri.parse("whale://session/${session.id}") }
            Row(GlanceModifier.fillMaxWidth().padding(vertical = 8.dp).clickable(actionStartActivity(intent))) {
                Text(if (session.running) "●" else "○", style = TextStyle(color = if (session.running) GlanceTheme.colors.primary else GlanceTheme.colors.onSurfaceVariant))
                Spacer(GlanceModifier.padding(horizontal = 4.dp))
                Text(session.title, maxLines = 1, style = TextStyle(color = GlanceTheme.colors.onSurface))
            }
        }
    }
}

class WhaleWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = WhaleWidget()
}
