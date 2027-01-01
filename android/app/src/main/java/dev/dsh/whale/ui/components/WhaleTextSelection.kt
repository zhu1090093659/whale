package dev.dsh.whale.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbarStatus

private val LocalWhaleSelectionReset = staticCompositionLocalOf { 0 }

/** Recreates only an active selection when its surrounding reading area asks to dismiss it. */
@Composable
internal fun WhaleSelectionContainer(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    key(LocalWhaleSelectionReset.current) {
        SelectionContainer(modifier, content = content)
    }
}

/** A plain layout owner: unlike an enclosing SelectionContainer, this cannot trap LazyColumn in a layout loop. */
@Composable
internal fun WhaleSelectionDismissArea(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    var reset by remember { mutableStateOf(0) }
    val toolbar = LocalTextToolbar.current
    CompositionLocalProvider(LocalWhaleSelectionReset provides reset) {
        Box(modifier.pointerInput(toolbar) {
            detectTapGestures {
                if (toolbar.status == TextToolbarStatus.Shown) {
                    toolbar.hide()
                    reset += 1
                }
            }
        }) { content() }
    }
}
