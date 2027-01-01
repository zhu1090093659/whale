package dev.dsh.whale.ui.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.core.EventLogText
import dev.dsh.whale.ui.components.QuietButton

@Composable
internal fun FrameLogDialog(log: EventLog, onDismiss: () -> Unit) {
    val records by log.records.collectAsState()
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.connection_frame_log)) },
        text = {
            if (records.isEmpty()) {
                Text(stringResource(R.string.connection_no_log_records), style = MaterialTheme.typography.bodyMedium)
            } else {
                LazyColumn(Modifier.height(420.dp)) {
                    items(records.asReversed()) { record ->
                        Text(
                            EventLogText.line(record),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(vertical = 4.dp),
                        )
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            QuietButton(onClick = onDismiss) { Text(stringResource(R.string.connection_close)) }
        },
        dismissButton = {
            Row {
                QuietButton(
                    enabled = records.isNotEmpty(),
                    onClick = {
                        clipboard.setText(AnnotatedString(EventLogText.copyText(records)))
                        copied = true
                    },
                ) {
                    Text(stringResource(if (copied) R.string.connection_log_copied else R.string.connection_copy_log))
                }
                QuietButton(
                    enabled = records.isNotEmpty(),
                    onClick = {
                        log.clear()
                        copied = false
                    },
                ) { Text(stringResource(R.string.connection_clear_log)) }
            }
        },
    )
}
