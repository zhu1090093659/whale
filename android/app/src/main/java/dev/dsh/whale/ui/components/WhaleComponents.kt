package dev.dsh.whale.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.dsh.whale.ui.theme.WhaleTheme

// ---------- State marks ----------

/** A live dot breathes; a settled one does not, so motion always means "still going". */
@Composable
internal fun StatusDot(color: Color, modifier: Modifier = Modifier, live: Boolean = false, size: Dp = 8.dp) {
    if (!live) {
        Box(modifier.size(size).background(color, CircleShape))
        return
    }
    val halo by rememberInfiniteTransition(label = "dot").animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1_400), RepeatMode.Restart), label = "halo",
    )
    Box(
        modifier.size(size).drawBehind {
            drawCircle(color.copy(alpha = 0.35f * (1f - halo)), radius = this.size.minDimension / 2 * (1f + 1.3f * halo))
            drawCircle(color)
        },
    )
}

@Composable
internal fun StatusPill(label: String, color: Color, modifier: Modifier = Modifier, live: Boolean = false) {
    Row(
        modifier.background(WhaleTheme.colors.soft(color), CircleShape).padding(horizontal = 9.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(color, size = 6.dp, live = live)
        Text(label, color = color, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** A fact about a row (label, count, reference). State belongs in [StatusPill]. */
@Composable
internal fun MetaTag(text: String, modifier: Modifier = Modifier, emphasized: Boolean = false, icon: ImageVector? = null) {
    val colors = WhaleTheme.colors
    val content = if (emphasized) colors.accent else colors.textMuted
    Row(
        modifier.background(if (emphasized) colors.accentSoft else colors.raised, RoundedCornerShape(6.dp)).padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(12.dp))
        Text(text, style = MaterialTheme.typography.labelSmall, color = content, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun IconTile(icon: ImageVector, modifier: Modifier = Modifier, hue: Color? = null, size: Dp = 36.dp) {
    val colors = WhaleTheme.colors
    Box(
        modifier.size(size).background(hue?.let(colors::soft) ?: colors.raised, RoundedCornerShape(size * 0.3f)),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = null, tint = hue ?: colors.textMuted, modifier = Modifier.size(size * 0.5f)) }
}

@Composable
internal fun InitialAvatar(name: String, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val colors = WhaleTheme.colors
    Box(modifier.size(size).background(colors.accentSoft, CircleShape), contentAlignment = Alignment.Center) {
        Text(name.trim().firstOrNull()?.uppercase() ?: "?", color = colors.accent, style = if (size > 44.dp) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleSmall)
    }
}

// ---------- Cards and grouped lists ----------

private val CardRadius = 16.dp

@Composable
internal fun SectionCard(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(CardRadius)
    val color = WhaleTheme.colors.card
    if (onClick != null) Surface(onClick, modifier.fillMaxWidth(), shape = shape, color = color) { Column(content = content) }
    else Surface(modifier.fillMaxWidth(), shape = shape, color = color) { Column(content = content) }
}

/** Shape of one row in a list that reads as a single card but is composed lazily. */
internal fun groupedShape(first: Boolean, last: Boolean): Shape {
    val top = if (first) CardRadius else 0.dp
    val bottom = if (last) CardRadius else 0.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
}

@Composable
internal fun GroupLabel(text: String, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null) {
    Row(modifier.fillMaxWidth().heightIn(min = 28.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = WhaleTheme.colors.textFaint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        trailing?.invoke()
    }
}

/** Inset grouped list: a caption, one card of rows, an optional footnote. */
@Composable
internal fun ListGroup(
    modifier: Modifier = Modifier,
    title: String? = null,
    footer: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth()) {
        if (title != null) GroupLabel(title, Modifier.padding(horizontal = 4.dp).padding(bottom = 4.dp), trailing)
        SectionCard(content = content)
        if (!footer.isNullOrBlank()) Text(
            footer, style = MaterialTheme.typography.labelMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
            color = WhaleTheme.colors.textFaint, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp),
        )
    }
}

@Composable
internal fun RowDivider(startIndent: Dp = 16.dp) = HorizontalDivider(Modifier.padding(start = startIndent), thickness = 0.75.dp, color = WhaleTheme.colors.hairline)

@Composable
internal fun ListRow(
    title: String,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    iconHue: Color? = null,
    subtitle: String? = null,
    value: String? = null,
    danger: Boolean = false,
    enabled: Boolean = true,
    monoSubtitle: Boolean = false,
    chevron: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    subtitleMaxLines: Int = 3,
    titleMaxLines: Int = Int.MAX_VALUE,
) {
    val colors = WhaleTheme.colors
    val ink = when { !enabled -> colors.textFaint; danger -> colors.danger; else -> colors.text }
    Row(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .heightIn(min = 52.dp).padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(13.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = iconHue ?: if (danger) colors.danger else colors.textMuted, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), color = ink,
                maxLines = titleMaxLines, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) Text(
                subtitle, style = MaterialTheme.typography.bodySmall, color = colors.textFaint,
                fontFamily = if (monoSubtitle) FontFamily.Monospace else null,
                maxLines = subtitleMaxLines, overflow = TextOverflow.Ellipsis,
            )
        }
        if (!value.isNullOrBlank()) Text(
            value, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, textAlign = TextAlign.End,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp),
        )
        trailing?.invoke()
        if (chevron) Icon(WhaleIcons.Forward, contentDescription = null, tint = colors.textFaint, modifier = Modifier.size(17.dp))
    }
}

@Composable
internal fun SwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    subtitle: String? = null,
    icon: ImageVector? = null,
) {
    val colors = WhaleTheme.colors
    ListRow(
        title = title, subtitle = subtitle, enabled = enabled, icon = icon,
        modifier = modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
        trailing = {
            Switch(
                checked, onCheckedChange = null, enabled = enabled,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = colors.onAccentFill, checkedTrackColor = colors.accentFill,
                    uncheckedThumbColor = colors.textMuted, uncheckedTrackColor = colors.raised, uncheckedBorderColor = colors.pressed,
                ),
            )
        },
    )
}

// ---------- Notices and empty pages ----------

internal enum class NoticeTone { Neutral, Accent, Warning, Error }

/** The single inline message of the app: what happened, and at most one way forward. */
@Composable
internal fun NoticeBanner(
    text: String,
    modifier: Modifier = Modifier,
    tone: NoticeTone = NoticeTone.Neutral,
    title: String? = null,
    busy: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    dismissDescription: String? = null,
    onDismiss: (() -> Unit)? = null,
) {
    val colors = WhaleTheme.colors
    val hue = when (tone) {
        NoticeTone.Neutral -> colors.textMuted
        NoticeTone.Accent -> colors.accent
        NoticeTone.Warning -> colors.warning
        NoticeTone.Error -> colors.danger
    }
    Row(
        modifier.fillMaxWidth()
            .background(if (tone == NoticeTone.Neutral) colors.raised else colors.soft(hue), RoundedCornerShape(14.dp))
            .padding(start = 14.dp, end = if (onDismiss != null) 6.dp else 14.dp, top = 11.dp, bottom = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (busy) CircularProgressIndicator(Modifier.padding(top = 1.dp).size(16.dp), strokeWidth = 2.dp, color = hue)
        else Icon(
            when (tone) { NoticeTone.Warning -> WhaleIcons.Warning; NoticeTone.Error -> WhaleIcons.Error; else -> WhaleIcons.Info },
            contentDescription = null, tint = hue, modifier = Modifier.padding(top = 1.dp).size(17.dp),
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (!title.isNullOrBlank()) Text(title, style = MaterialTheme.typography.labelLarge, color = colors.text)
            SelectionContainer { Text(text, style = MaterialTheme.typography.bodySmall, color = if (title.isNullOrBlank()) colors.text else colors.textMuted) }
            if (actionLabel != null && onAction != null) Text(
                actionLabel, style = MaterialTheme.typography.labelLarge, color = if (tone == NoticeTone.Neutral) colors.accent else hue,
                modifier = Modifier.clickable(role = Role.Button, onClick = onAction).heightIn(min = 32.dp).padding(vertical = 6.dp),
            )
        }
        if (onDismiss != null) IconAction(WhaleIcons.Close, dismissDescription, onDismiss, size = 28.dp, iconSize = 15.dp, tint = colors.textMuted)
    }
}

@Composable
internal fun EmptyState(title: String, detail: String, modifier: Modifier = Modifier, icon: ImageVector = WhaleIcons.Empty) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        IconTile(icon, Modifier.padding(bottom = 10.dp), size = 52.dp)
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textMuted, textAlign = TextAlign.Center, modifier = Modifier.widthIn(max = 320.dp))
    }
}

private val MarkdownMarks = Regex("(`{1,3}[A-Za-z]*)|(\\*\\*|__|~~)|(^\\s{0,3}(#{1,6}|>|[-*+]|\\d+[.)])\\s+(\\[[ xX]]\\s+)?)|^\\s*[-*_]{3,}\\s*$", RegexOption.MULTILINE)
private val MarkdownLink = Regex("!?\\[([^]]*)]\\([^)]*\\)")

/** One flowing line for a card preview: raw heading marks and backticks are noise at two lines. */
internal fun plainPreview(markdown: String, limit: Int = 240): String =
    markdown.take(limit * 4).replace(MarkdownLink, "$1").replace(MarkdownMarks, "")
        .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ").take(limit)
