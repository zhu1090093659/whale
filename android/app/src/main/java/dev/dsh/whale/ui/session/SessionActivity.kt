package dev.dsh.whale.ui.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.dsh.whale.R
import dev.dsh.whale.session.model.ToolBlock
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.TranscriptItem
import dev.dsh.whale.ui.components.IconAction
import dev.dsh.whale.ui.components.LocalInsetWell
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSheet
import dev.dsh.whale.ui.theme.WhaleTheme

@Composable
internal fun ActivitySummary(
    group: ToolRunGroup,
    expanded: Boolean,
    setExpanded: (Boolean) -> Unit,
    open: () -> Unit,
    content: @Composable (TimelineItem.Row, RunEdge) -> Unit,
) {
    val colors = WhaleTheme.colors
    val kinds = group.members.mapNotNull { it.item.card?.kind }.distinct().take(2)
    val tools = kinds.map { toolKindLabel(it) }.joinToString(" · ")
    val label = when {
        group.members.singleOrNull()?.item?.kind == TranscriptItem.Kind.REASONING -> stringResource(R.string.session_reasoning_label)
        group.toolCount == 0 && group.members.size == 1 -> stringResource(R.string.session_turn_activity)
        group.toolCount == 0 -> stringResource(R.string.session_activity_steps, group.members.size)
        group.toolCount > 1 -> stringResource(R.string.session_activity_more, tools, group.toolCount)
        else -> tools
    }
    val status = stringResource(when {
        group.running -> R.string.session_status_running_state
        group.members.any { it.item.isError || it.item.card?.status == ToolCard.Status.FAILED } -> R.string.session_status_failed_cd
        group.members.any { it.item.card?.status == ToolCard.Status.RUNNING } -> R.string.session_activity_unconfirmed
        else -> R.string.session_status_finished_state
    })
    val thought = group.members.singleOrNull()?.item?.takeIf { it.kind == TranscriptItem.Kind.REASONING }
    val toggle = stringResource(if (expanded) R.string.session_collapse_group else R.string.session_expand_group)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clickable(role = Role.Button, onClickLabel = toggle) { setExpanded(!expanded) }
                    .semantics { stateDescription = status }.heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (group.running && (!expanded || thought != null)) {
                    CircularProgressIndicator(Modifier.size(15.dp), strokeWidth = 1.5.dp, color = colors.running)
                } else Icon(WhaleIcons.Context, null, Modifier.size(16.dp), tint = colors.textMuted)
                Text(label, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodySmall,
                    color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (group.members.any { it.item.isError || it.item.card?.status == ToolCard.Status.FAILED }) {
                    Icon(WhaleIcons.Error, stringResource(R.string.session_status_failed_cd), Modifier.size(15.dp), tint = colors.danger)
                }
                FoldChevron(expanded, null)
            }
            IconAction(WhaleIcons.External, stringResource(R.string.session_open_activity, label), open,
                tint = colors.textMuted, iconSize = 17.dp)
        }
        if (expanded) ActivityWindow(group, thought, keepOpen = { setExpanded(true) }, content)
    }
}

internal val ActivityWindowHeight = 220.dp
internal val LocalKeepActivityOpen = compositionLocalOf<(() -> Unit)?> { null }

@Composable
private fun ActivityWindow(
    group: ToolRunGroup,
    thought: TranscriptItem?,
    keepOpen: () -> Unit,
    content: @Composable (TimelineItem.Row, RunEdge) -> Unit,
) {
    val list = rememberActivityList(group)
    var following by remember { mutableStateOf(true) }
    val dragged by list.interactionSource.collectIsDraggedAsState()
    LaunchedEffect(list) {
        snapshotFlow { list.canScrollForward to dragged }.collect { (more, byHand) ->
            if (!more) following = true else if (byHand) following = false
        }
    }
    // Only a single streaming thought grows downward. Process steps arrive at the top.
    LaunchedEffect(list, group.running, thought != null) {
        if (!group.running || thought == null) return@LaunchedEffect
        snapshotFlow {
            val info = list.layoutInfo
            info.totalItemsCount to info.visibleItemsInfo.lastOrNull()?.let { it.offset + it.size }
        }.collect { (count, _) ->
            if (following && count > 0 && list.canScrollForward && !list.isScrollInProgress) {
                list.scrollToItem(count - 1, TAIL_OFFSET)
            }
        }
    }
    CompositionLocalProvider(LocalKeepActivityOpen provides { following = false; keepOpen() }) {
        LazyColumn(
            Modifier.fillMaxWidth().heightIn(max = ActivityWindowHeight).fadedTop(WhaleTheme.colors.canvas) { list.canScrollBackward },
            state = list,
        ) {
            if (thought != null) {
                item { MarkdownText(thought.text, quiet = true) }
            } else activitySteps(group, content)
        }
    }
}

@Composable
private fun rememberActivityList(group: ToolRunGroup): LazyListState {
    val list = rememberLazyListState()
    val newest = group.members.last().key
    // Keep the reader’s anchor when inspecting older steps, but follow new work at the top.
    val atTop = remember(list, newest) { !list.canScrollBackward && !list.isScrollInProgress }
    LaunchedEffect(list, newest) {
        if (atTop) list.scrollToItem(0)
    }
    return list
}

private fun LazyListScope.activitySteps(group: ToolRunGroup, content: @Composable (TimelineItem.Row, RunEdge) -> Unit) {
    itemsIndexed(group.members.asReversed(), key = { _, row -> row.key }) { index, row ->
        val edge = when (index) {
            0 -> if (group.members.size == 1) RunEdge.SINGLE else RunEdge.FIRST
            group.members.lastIndex -> RunEdge.LAST
            else -> RunEdge.MIDDLE
        }
        CompositionLocalProvider(LocalActivityItem provides row.item) { content(row, edge) }
    }
}

internal val LocalActivityItem = compositionLocalOf<TranscriptItem?> { null }

@Composable
internal fun TurnActivitySheet(
    group: ToolRunGroup,
    onDismiss: () -> Unit,
    content: @Composable (TimelineItem.Row, RunEdge) -> Unit,
) {
    WhaleSheet(onDismissRequest = onDismiss, allowPartial = true) {
        SessionSheetTitle(stringResource(R.string.session_turn_activity), onDismiss)
        HorizontalDivider(color = WhaleTheme.colors.hairline)
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = rememberActivityList(group),
            contentPadding = PaddingValues(vertical = 12.dp)) {
            activitySteps(group, content)
        }
    }
}

@Composable
internal fun ActivityStep(
    item: TranscriptItem, edge: RunEdge, icon: ImageVector, title: String, detail: String?, titleColor: Color,
    expanded: Boolean, onToggle: (() -> Unit)?, toggleDescription: String?, status: String?,
    trailing: @Composable () -> Unit, content: (@Composable ColumnScope.() -> Unit)?,
) {
    val colors = WhaleTheme.colors
    val card = item.card
    val command = if (card?.kind == ToolKind.COMMAND) (card.blocks.firstOrNull() as? ToolBlock.Code)?.takeIf { it.language != null }?.text else null
    val keepOpen = LocalKeepActivityOpen.current
    val summary = command ?: detail
    val duration = item.timing?.let { formatElapsed((it.completedAt - it.startedAt).toLong()) }
    Column(Modifier.fillMaxWidth().drawBehind {
        val x = 25.dp.toPx()
        if (!edge.opens) drawLine(colors.hairline, Offset(x, 0f), Offset(x, 12.dp.toPx()), 1.dp.toPx())
        if (!edge.closes) drawLine(colors.hairline, Offset(x, 34.dp.toPx()), Offset(x, size.height), 1.dp.toPx())
    }) {
        Row(
            Modifier.fillMaxWidth().then(if (onToggle == null) Modifier else Modifier.clickable(
                role = Role.Button, onClickLabel = toggleDescription,
                onClick = { if (!expanded) keepOpen?.invoke(); onToggle() },
            )).semantics { if (status != null) stateDescription = status }
                .heightIn(min = 48.dp).padding(horizontal = 17.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(icon, null, Modifier.padding(top = 3.dp).size(16.dp), tint = titleColor)
            Column(Modifier.weight(1f)) {
                val repeatsHeader = keepOpen != null && edge == RunEdge.SINGLE && card != null &&
                    card.kind != ToolKind.OTHER && !summary.isNullOrBlank()
                if (!repeatsHeader) Text(title, style = MaterialTheme.typography.labelMedium, color = titleColor)
                if (!summary.isNullOrBlank()) Text(summary, style = MaterialTheme.typography.bodyMedium,
                    color = if (card == null) colors.textMuted else colors.text,
                    maxLines = if (command != null) 8 else 2, overflow = TextOverflow.Ellipsis)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (duration != null) RowMetaText(duration)
                trailing()
                if (onToggle != null) FoldChevron(expanded, null, Modifier.padding(start = 6.dp).size(15.dp))
            }
        }
        if (content != null) CompositionLocalProvider(LocalInsetWell provides true) {
            Column(Modifier.fillMaxWidth().padding(start = 43.dp, end = 16.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
        }
    }
}

@Composable
internal fun SessionChecklist(steps: List<PlanStep>, sessionId: String) {
    val colors = WhaleTheme.colors
    val completed = steps.count { it.status == "completed" }
    var expanded by remember(sessionId) { mutableStateOf(false) }
    val active = steps.firstOrNull { it.status == "in_progress" }
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
            .heightIn(min = 44.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            Icon(WhaleIcons.Todos, null, Modifier.size(17.dp), tint = colors.textMuted)
            Text(if (!expanded && active != null) active.title else stringResource(R.string.session_plan),
                Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            RowMetaText("$completed/${steps.size}")
            FoldChevron(expanded, null)
        }
        if (expanded) {
            HorizontalDivider(color = colors.hairline)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 208.dp), contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)) {
                items(steps.size) { index ->
                    val step = steps[index]
                    val (icon, description, tint) = when (step.status) {
                        "completed" -> Triple(WhaleIcons.Completed, R.string.session_status_finished_state, colors.textMuted)
                        "in_progress" -> Triple(WhaleIcons.Queued, R.string.session_status_running_state, colors.running)
                        else -> Triple(WhaleIcons.Pending, R.string.session_plan_pending, colors.textFaint)
                    }
                    Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        Icon(icon, stringResource(description), Modifier.padding(top = 2.dp).size(16.dp), tint = tint)
                        Text(step.title, style = MaterialTheme.typography.bodySmall, color = if (step.status == "completed") colors.textMuted else colors.text)
                    }
                }
            }
        }
        HorizontalDivider(color = colors.hairline)
    }
}
