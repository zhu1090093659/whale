package dev.dsh.whale.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Pages draw their own top bar; the frame around them must not add the status bar a second time. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
class CompactFrameInsetsTest {
    @get:Rule val rule = createComposeRule()

    private fun show(showBottomBar: Boolean, imeBottom: Int = 0) {
        lateinit var view: android.view.View
        rule.setContent {
            view = LocalView.current
            CompactFrame(
                showBottomBar = showBottomBar,
                bottomBar = { Box(Modifier.fillMaxWidth().navigationBarsPadding().height(80.dp)) },
            ) {
                Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                    Box(Modifier.fillMaxSize().testTag("page"))
                }
            }
        }
        rule.runOnIdle {
            ViewCompat.dispatchApplyWindowInsets(
                view,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 40, 0, 0))
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 20))
                    .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, imeBottom))
                    .build(),
            )
        }
        rule.waitForIdle()
    }

    private fun assertPage(top: Int, bottomGap: Int) {
        val page = rule.onNodeWithTag("page").getUnclippedBoundsInRoot()
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        assertEquals(top.toFloat(), page.top.value, 0.5f)
        assertEquals(bottomGap.toFloat(), (root.bottom - page.bottom).value, 0.5f)
    }

    @Test fun statusBarIsClearedOnceAndBottomBarIsNotCountedTwice() { show(showBottomBar = true); assertPage(top = 40, bottomGap = 100) }

    @Test fun withoutBottomBarThePageClearsTheNavigationBarItself() { show(showBottomBar = false); assertPage(top = 40, bottomGap = 20) }

    @Test fun keyboardPaddingStartsFromTheScreenEdgeNotFromTheBottomBar() { show(showBottomBar = true, imeBottom = 300); assertPage(top = 40, bottomGap = 300) }
}
