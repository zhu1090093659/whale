package dev.dsh.whale.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.dsh.whale.ui.theme.WhaleTheme

internal enum class ButtonTone { Accent, Danger }

private val ButtonShape = RoundedCornerShape(12.dp)

@Composable
private fun WhaleButtonFrame(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    compact: Boolean,
    container: Color,
    content: Color,
    contentPadding: PaddingValues?,
    label: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = if (compact) 34.dp else 44.dp),
        enabled = enabled,
        shape = if (compact) RoundedCornerShape(10.dp) else ButtonShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = if (container == Color.Transparent) container else WhaleTheme.colors.raised.copy(alpha = 0.7f),
            disabledContentColor = WhaleTheme.colors.textFaint.copy(alpha = 0.6f),
        ),
        elevation = null,
        contentPadding = contentPadding ?: PaddingValues(horizontal = if (compact) 12.dp else 16.dp, vertical = if (compact) 6.dp else 10.dp),
        content = label,
    )
}

/** The one filled action on a screen or sheet. */
@Composable
internal fun PrimaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: ButtonTone = ButtonTone.Accent,
    compact: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = WhaleTheme.colors
    val danger = tone == ButtonTone.Danger
    WhaleButtonFrame(
        onClick, modifier, enabled, compact,
        container = if (danger) MaterialTheme.colorScheme.error else colors.accentFill,
        content = if (danger) MaterialTheme.colorScheme.onError else colors.onAccentFill,
        contentPadding = null, label = content,
    )
}

/** Everything else that needs a visible target: a quiet neutral fill, no outline. */
@Composable
internal fun SecondaryButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tone: ButtonTone = ButtonTone.Accent,
    compact: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val colors = WhaleTheme.colors
    val danger = tone == ButtonTone.Danger
    WhaleButtonFrame(
        onClick, modifier, enabled, compact,
        container = if (danger) colors.soft(colors.danger) else colors.raised,
        content = if (danger) colors.danger else colors.text,
        contentPadding = null, label = content,
    )
}

/** Text-only action, for dialogs and inline follow-ups. */
@Composable
internal fun QuietButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
    content: @Composable RowScope.() -> Unit,
) = WhaleButtonFrame(
    onClick, modifier, enabled, compact = true,
    container = Color.Transparent, content = WhaleTheme.colors.accent,
    contentPadding = contentPadding, label = content,
)

/** Icon plus label with the shared gap; swaps the icon for a spinner while the action runs. */
@Composable
internal fun RowScope.ButtonLabel(text: String, icon: ImageVector? = null, busy: Boolean = false) {
    if (busy) {
        CircularProgressIndicator(Modifier.padding(end = 8.dp).size(16.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
    } else if (icon != null) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(end = 7.dp).size(17.dp))
    }
    Text(text, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun IconAction(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color = WhaleTheme.colors.text,
    size: Dp = 40.dp,
    iconSize: Dp = 21.dp,
    /** Marks a control whose hidden settings differ from the default. */
    flagged: Boolean = false,
) {
    IconButton(
        onClick = onClick,
        modifier = modifier.size(size),
        enabled = enabled,
        colors = IconButtonDefaults.iconButtonColors(contentColor = tint, disabledContentColor = tint.copy(alpha = 0.35f)),
    ) {
        Box {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(iconSize))
            if (flagged) Box(Modifier.align(Alignment.TopEnd).size(7.dp).background(WhaleTheme.colors.accentFill, CircleShape))
        }
    }
}

@Composable
internal fun FilterPill(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val colors = WhaleTheme.colors
    val container by animateColorAsState(if (selected) colors.accentSoft else colors.raised, label = "pill")
    Surface(
        selected = selected,
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        shape = CircleShape,
        color = container,
        contentColor = when {
            !enabled -> colors.textFaint.copy(alpha = 0.6f)
            selected -> colors.accent
            else -> colors.textMuted
        },
    ) {
        Row(
            Modifier.heightIn(min = 34.dp).padding(horizontal = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            leadingIcon?.invoke()
            androidx.compose.material3.ProvideTextStyle(MaterialTheme.typography.labelLarge.copy(fontSize = MaterialTheme.typography.bodySmall.fontSize)) { label() }
            trailingIcon?.invoke()
        }
    }
}

/** Two to four sibling views of one page. Anything longer is a scrolling row of [FilterPill]s. */
@Composable
internal fun SegmentedTabs(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = WhaleTheme.colors
    Row(
        modifier.fillMaxWidth().background(colors.raised, RoundedCornerShape(12.dp)).padding(3.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            val container by animateColorAsState(
                when { !selected -> Color.Transparent; colors.isDark -> Color(0xFF363B46); else -> colors.card },
                label = "segment",
            )
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(9.dp)).background(container)
                    .selectable(selected, interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { onSelect(index) }
                    .heightIn(min = 36.dp).padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) colors.text else colors.textMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}
