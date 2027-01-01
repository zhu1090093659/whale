package dev.dsh.whale.ui.session

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.dsh.whale.R
import dev.dsh.whale.session.model.SubagentThread
import dev.dsh.whale.ui.theme.WhaleTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
class SubagentThreadTitleTest {
    @get:Rule val rule = createComposeRule()

    @Test fun missingTitleNeverFallsBackToAnEightCharacterSessionId() {
        val context = RuntimeEnvironment.getApplication()
        rule.setContent {
            WhaleTheme {
                ThreadsSheet(
                    threads = listOf(SubagentThread(childId = "16a161f1"), SubagentThread(childId = "b4c13fba", label = "Research the parser")),
                    onOpenSession = {}, onDismiss = {},
                )
            }
        }
        rule.onNodeWithText(context.getString(R.string.session_subagent_fallback_title)).assertIsDisplayed()
        rule.onNodeWithText("Research the parser").assertIsDisplayed()
        rule.onNodeWithText("16a161f1").assertDoesNotExist()
        rule.onNodeWithText("b4c13fba").assertDoesNotExist()
    }
}
