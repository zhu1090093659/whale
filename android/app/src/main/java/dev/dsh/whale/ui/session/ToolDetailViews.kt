package dev.dsh.whale.ui.session

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.NumberedLine
import dev.dsh.whale.session.model.ToolBlock
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.ToolPresenters
import dev.dsh.whale.session.store.SessionState
import dev.dsh.whale.ui.components.CodeSection
import dev.dsh.whale.ui.components.DiffLineKind
import dev.dsh.whale.ui.components.MarkdownText
import dev.dsh.whale.ui.components.UnifiedDiffPanel
import dev.dsh.whale.ui.components.WELL_PREVIEW_LINES
import dev.dsh.whale.ui.components.WellDivider
import dev.dsh.whale.ui.components.WellFrame
import dev.dsh.whale.ui.components.WellHeader
import dev.dsh.whale.ui.components.WellMore
import dev.dsh.whale.ui.components.WhaleIcons
import dev.dsh.whale.ui.components.WhaleSelectionContainer
import dev.dsh.whale.ui.components.unifiedDiff
import dev.dsh.whale.ui.theme.WhaleTheme

private const val LIST_PREVIEW_ROWS = 10
private const val MATCH_PREVIEW_FILES = 6

/** Everything an expanded tool card shows. Each block sits in the same [WellFrame]; a command and its output share one. */
@Composable
internal fun ToolCardDetail(
    card: ToolCard, rawText: String, sessionId: String, sessionStore: SessionStore, state: SessionState, toolActive: Boolean,
) {
    val blocks = card.blocks
    val command = blocks.firstOrNull() as? ToolBlock.Code
    when {
        card.kind == ToolKind.COMMAND && command?.language != null -> WellFrame {
            CodeSection(code = command.text, language = command.language, wrap = true, previewLines = WELL_PREVIEW_LINES)
            blocks.drop(1).filterIsInstance<ToolBlock.Code>().forEach { output ->
                WellDivider()
                CodeSection(code = output.text, terminal = true, wrap = true, previewLines = WELL_PREVIEW_LINES)
            }
        }
        blocks.isNotEmpty() -> blocks.forEach { ToolBlockView(it, card.kind, sessionId, sessionStore, state) }
        rawText.isNotBlank() && card.kind != ToolKind.CODE -> OutputWell(rawText)
        else -> Text(
            stringResource(if (toolActive && card.status == ToolCard.Status.RUNNING) R.string.session_tool_no_output_yet else R.string.session_tool_no_output),
            style = MaterialTheme.typography.bodySmall,
            color = WhaleTheme.colors.textFaint,
            modifier = Modifier.padding(start = 26.dp),
        )
    }
}

/** Raw text nobody formatted: program output, host notes, injected context. */
@Composable
internal fun OutputWell(text: String) {
    val sections = remember(text) { outputSections(text) }
    if (sections.isEmpty()) return
    WellFrame {
        sections.forEachIndexed { index, section ->
            if (index > 0) WellDivider()
            if (section.text.isEmpty()) WellHeader(section.title.orEmpty()) else CodeSection(
                code = section.text,
                language = section.language,
                numbered = section.numbered,
                title = section.title,
                terminal = section.language == null,
                wrap = section.numbered == null,
                previewLines = WELL_PREVIEW_LINES,
            )
        }
    }
}

@Composable
private fun ToolBlockView(block: ToolBlock, kind: ToolKind, sessionId: String, sessionStore: SessionStore, state: SessionState) {
    when (block) {
        is ToolBlock.Text -> if (block.text.isNotBlank()) {
            // A subagent answers in prose; everything else prints.
            if (kind == ToolKind.SUBAGENT) WellFrame { MarkdownText(block.text, Modifier.padding(horizontal = 12.dp, vertical = 11.dp), quiet = true) } else OutputWell(block.text)
        }
        is ToolBlock.Code -> WellFrame {
            CodeSection(
                code = block.text, language = block.language, numbered = block.lines,
                terminal = block.language == null && block.lines == null,
                wrap = block.lines == null && (block.language == null || block.language == "markdown"),
                previewLines = WELL_PREVIEW_LINES,
            )
        }
        is ToolBlock.Diff -> block.hunks.forEach { hunk ->
            val rows = remember(hunk.oldText, hunk.newText) { unifiedDiff(hunk.oldText, hunk.newText) }
            UnifiedDiffPanel(rows = rows, title = shortPath(hunk.path), additions = rows.count { it.kind == DiffLineKind.ADDED }, removals = rows.count { it.kind == DiffLineKind.REMOVED })
        }
        is ToolBlock.Items -> ItemsWell(block, mono = kind == ToolKind.FIND_FILES)
        is ToolBlock.Links -> LinksWell(block)
        is ToolBlock.Matches -> MatchesWell(block)
        is ToolBlock.KeyValues -> WellFrame {
            block.items.forEachIndexed { index, item ->
                if (index > 0) WellDivider()
                WhaleSelectionContainer {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(item.key, style = MaterialTheme.typography.bodySmall, color = WhaleTheme.colors.textMuted)
                        if (item.value.isNotBlank()) Text(item.value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = WhaleTheme.colors.text)
                    }
                }
            }
        }
        is ToolBlock.Image -> ToolImageBlock(ref = block.image, sessionId = sessionId, sessionStore = sessionStore, state = state)
        is ToolBlock.Calls -> CallsWell(block)
    }
}

@Composable
private fun CallsWell(block: ToolBlock.Calls) {
    val colors = WhaleTheme.colors
    WellFrame {
        WellHeader(stringResource(R.string.session_tools_started, block.calls.size))
        Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 11.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            block.calls.forEach { call ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(toolKindIcon(call.kind), contentDescription = null, modifier = Modifier.padding(top = 2.5.dp).size(13.dp), tint = colors.textFaint)
                    Text(toolKindLabel(call.kind), style = MaterialTheme.typography.bodySmall, color = colors.textMuted)
                    if (call.detail != call.kind.label) Text(
                        text = if (call.kind in PATH_KINDS && ' ' !in call.detail) shortPath(call.detail) else call.detail,
                        style = monoStyle(), color = colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private val PATH_KINDS = setOf(ToolKind.READ, ToolKind.READ_IMAGE, ToolKind.EDIT, ToolKind.WRITE)

@Composable
private fun monoStyle() = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp)

@Composable
private fun ItemsWell(block: ToolBlock.Items, mono: Boolean) {
    val colors = WhaleTheme.colors
    var whole by remember { mutableStateOf(false) }
    val long = mono && block.items.size > LIST_PREVIEW_ROWS + 2
    WellFrame {
        block.title?.takeIf { it.isNotBlank() }?.let { WellHeader(it) }
                WhaleSelectionContainer {
            Column(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = if (block.title.isNullOrBlank()) 11.dp else 0.dp, bottom = 11.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                (if (long && !whole) block.items.take(LIST_PREVIEW_ROWS) else block.items).forEach { item ->
                    val done = item.startsWith("[x] ")
                    val boxed = done || item.startsWith("[ ] ")
                    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        if (boxed) Box(
                            Modifier.padding(top = 2.5.dp).size(14.dp).border(1.25.dp, if (done) colors.success else colors.textFaint, RoundedCornerShape(4.dp)),
                            contentAlignment = Alignment.Center,
                        ) { if (done) Icon(WhaleIcons.Check, contentDescription = null, tint = colors.success, modifier = Modifier.size(10.dp)) }
                        Text(
                            if (boxed) item.drop(4) else item,
                            style = if (mono) monoStyle() else MaterialTheme.typography.bodySmall,
                            color = if (done) colors.textMuted else colors.text,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        if (long) WellMore(whole) { whole = !whole }
    }
}

@Composable
private fun MatchesWell(block: ToolBlock.Matches) {
    var whole by remember { mutableStateOf(false) }
    val long = block.groups.size > MATCH_PREVIEW_FILES + 1
    WellFrame {
        (if (long && !whole) block.groups.take(MATCH_PREVIEW_FILES) else block.groups).forEachIndexed { index, group ->
            if (index > 0) WellDivider()
            val numbered = remember(group) {
                group.matches.mapNotNull { match -> match.lineNumber?.let { NumberedLine(it, match.text) } }.takeIf { it.size == group.matches.size }
            }
            CodeSection(
                code = remember(group) { group.matches.joinToString("\n") { it.text } },
                language = ToolPresenters.language(of = group.path),
                numbered = numbered,
                title = shortPath(group.path),
                previewLines = WELL_PREVIEW_LINES,
            )
        }
        if (long) WellMore(whole) { whole = !whole }
    }
}

@Composable
private fun LinksWell(block: ToolBlock.Links) {
    val colors = WhaleTheme.colors
    val uriHandler = LocalUriHandler.current
    WellFrame {
        block.links.forEachIndexed { index, link ->
            if (index > 0) WellDivider()
            val openable = link.url.startsWith("https://") || link.url.startsWith("http://")
            Column(
                modifier = Modifier.fillMaxWidth().clickable(enabled = openable) { runCatching { uriHandler.openUri(link.url) } }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(link.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = if (openable) colors.accent else colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(link.url.substringAfter("://").substringBefore("/"), style = MaterialTheme.typography.labelSmall, color = colors.textFaint)
                if (!link.snippet.isNullOrBlank()) Text(link.snippet, style = MaterialTheme.typography.bodySmall, color = colors.textMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
