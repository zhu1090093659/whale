package dev.dsh.whale.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import dev.dsh.whale.MainActivity
import dev.dsh.whale.R

data class ShortcutSession(val id: String, val title: String, val running: Boolean)

class ShortcutController(private val context: Context) {
    fun publish(sessions: List<ShortcutSession>) {
        val shortcuts = sessions.sortedByDescending { it.running }.take(ShortcutManagerCompat.getMaxShortcutCountPerActivity(context)).mapIndexed { index, session ->
            val title = session.title.ifBlank { session.id }
            ShortcutInfoCompat.Builder(context, "session:${session.id}")
                .setShortLabel(title.take(30))
                .setLongLabel(title.take(80))
                .setRank(index)
                .setIcon(IconCompat.createWithResource(context, R.drawable.ic_launcher))
                .setIntent(Intent(context, MainActivity::class.java).apply {
                    action = Intent.ACTION_VIEW
                    data = Uri.parse("whale://session/${session.id}")
                })
                .build()
        }
        ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
    }
}
