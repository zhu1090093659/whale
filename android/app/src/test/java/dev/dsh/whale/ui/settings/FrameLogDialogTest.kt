package dev.dsh.whale.ui.settings

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import dev.dsh.whale.R
import dev.dsh.whale.core.EventLog
import dev.dsh.whale.ui.theme.WhaleTheme
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
class FrameLogDialogTest {
    @get:Rule val rule = createComposeRule()

    @Test fun copyAndClearUseTheWholeFormattedLog() {
        val log = EventLog()
        log.write("LINK", "dial first")
        log.write("WARN", "connection failed")
        var clipboard: AnnotatedString? = null
        val manager = object : androidx.compose.ui.platform.ClipboardManager {
            override fun getText(): AnnotatedString? = clipboard
            override fun setText(text: AnnotatedString) { clipboard = text }
        }
        val context = RuntimeEnvironment.getApplication()
        rule.setContent {
            WhaleTheme {
                CompositionLocalProvider(LocalClipboardManager provides manager) {
                    FrameLogDialog(log, onDismiss = {})
                }
            }
        }
        rule.onNodeWithText(context.getString(R.string.connection_copy_log)).performClick()
        val copied = clipboard?.text.orEmpty()
        assertTrue(copied.contains("LINK  dial first"))
        assertTrue(copied.contains("WARN  connection failed"))
        assertTrue(Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}").containsMatchIn(copied))
        rule.onNodeWithText(context.getString(R.string.connection_clear_log)).performClick()
        assertTrue(log.records.value.isEmpty())
        assertFalse(copied.isEmpty())
        rule.onNodeWithText(context.getString(R.string.connection_no_log_records)).assertIsDisplayed()
    }
}
