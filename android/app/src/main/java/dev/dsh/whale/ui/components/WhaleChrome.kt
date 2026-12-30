@file:OptIn(ExperimentalMaterial3Api::class)

package dev.dsh.whale.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Badge
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.ui.theme.WhaleTheme

// ---------- Page chrome ----------

/** Head of a tab's root page: large title on the canvas, no bar surface. */
@Composable
internal fun PageHeader(
    title: String,
    modifier: Modifier = Modifier,
    status: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).heightIn(min = 60.dp).padding(start = 20.dp, end = 10.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                title, style = MaterialTheme.typography.headlineLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false).semantics { heading() },
            )
            status?.invoke()
        }
        actions()
    }
}

/** Bar of any page below a root. The inset is a no-op when a parent already cleared the status bar. */
@Composable
internal fun WhaleTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    backIcon: ImageVector = WhaleIcons.Back,
    backDescription: String? = null,
    subtitle: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).heightIn(min = 56.dp).padding(start = if (onBack != null) 6.dp else 20.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (onBack != null) IconAction(backIcon, backDescription, onBack, size = 44.dp)
        Column(Modifier.weight(1f).padding(horizontal = if (onBack != null) 4.dp else 0.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
            subtitle?.invoke()
        }
        actions()
    }
}

internal data class NavEntry(val label: String, val icon: ImageVector, val badge: Int = 0)

@Composable
internal fun WhaleBottomBar(entries: List<NavEntry>, selectedIndex: Int, onSelect: (Int) -> Unit) {
    val colors = WhaleTheme.colors
    Column(Modifier.fillMaxWidth().background(colors.canvas)) {
        HorizontalDivider(thickness = 0.75.dp, color = colors.hairline)
        Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.navigationBars).selectableGroup()) {
            entries.forEachIndexed { index, entry ->
                val tint = if (index == selectedIndex) colors.accent else colors.textFaint
                Column(
                    Modifier.weight(1f).selectable(index == selectedIndex, role = Role.Tab) { onSelect(index) }.heightIn(min = 58.dp).padding(top = 9.dp, bottom = 7.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    NavIcon(entry, tint)
                    Text(entry.label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
internal fun NavIcon(entry: NavEntry, tint: Color) {
    Box {
        Icon(entry.icon, contentDescription = null, tint = tint, modifier = Modifier.size(23.dp))
        if (entry.badge > 0) Badge(
            Modifier.align(Alignment.TopEnd).padding(start = 15.dp), containerColor = WhaleTheme.colors.accentFill, contentColor = WhaleTheme.colors.onAccentFill,
        ) { Text(if (entry.badge > 99) "99+" else entry.badge.toString()) }
    }
}

/** The page's create action, always bottom right and always labelled. */
@Composable
internal fun CreateButton(label: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ExtendedFloatingActionButton(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        containerColor = WhaleTheme.colors.accentFill,
        contentColor = WhaleTheme.colors.onAccentFill,
        elevation = FloatingActionButtonDefaults.elevation(3.dp, 2.dp, 3.dp, 4.dp),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.padding(end = 9.dp).size(19.dp))
        Text(label, style = MaterialTheme.typography.titleSmall)
    }
}

// ---------- Overlays ----------

/** Always opens fully: half-open sheets hide the action at their foot. */
@Composable
internal fun WhaleSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    allowPartial: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = WhaleTheme.colors
    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = !allowPartial),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        containerColor = if (colors.isDark) Color(0xFF101216) else colors.canvas,
        contentColor = colors.text,
        tonalElevation = 0.dp,
        dragHandle = { Box(Modifier.padding(top = 10.dp, bottom = 8.dp).size(width = 36.dp, height = 4.dp).background(colors.pressed, CircleShape)) },
        content = content,
    )
}

@Composable
internal fun WhaleMenu(expanded: Boolean, onDismissRequest: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val colors = WhaleTheme.colors
    DropdownMenu(
        expanded = expanded, onDismissRequest = onDismissRequest, modifier = modifier,
        shape = RoundedCornerShape(16.dp), containerColor = if (colors.isDark) colors.raised else colors.card,
        tonalElevation = 0.dp, shadowElevation = 10.dp, border = BorderStroke(0.75.dp, if (colors.isDark) colors.pressed else colors.hairline),
        content = content,
    )
}

@Composable
internal fun WhaleMenuItem(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    danger: Boolean = false,
    /** Null for an action; true or false for one option among several. */
    checked: Boolean? = null,
) {
    val colors = WhaleTheme.colors
    val ink = if (danger) colors.danger else colors.text
    DropdownMenuItem(
        text = { Text(label, style = MaterialTheme.typography.bodyMedium) },
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        leadingIcon = icon?.let { { Icon(it, contentDescription = null, modifier = Modifier.size(18.dp)) } },
        trailingIcon = if (checked == true) ({ Icon(WhaleIcons.Check, contentDescription = null, modifier = Modifier.size(17.dp)) }) else null,
        colors = MenuDefaults.itemColors(
            textColor = ink, leadingIconColor = if (danger) colors.danger else colors.textMuted, trailingIconColor = colors.accent,
            disabledTextColor = colors.textFaint, disabledLeadingIconColor = colors.textFaint,
        ),
    )
}

/** The usual hairline vanishes on a menu's lighter ground. */
@Composable
internal fun MenuDivider() = HorizontalDivider(Modifier.padding(vertical = 4.dp), thickness = 0.75.dp, color = WhaleTheme.colors.pressed)

@Composable
internal fun MenuCaption(text: String) = Text(
    text, style = MaterialTheme.typography.labelSmall, color = WhaleTheme.colors.textFaint,
    modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 4.dp),
)
