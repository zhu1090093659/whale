package dev.dsh.whale.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.dsh.whale.R
import dev.dsh.whale.session.model.NumberedLine
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.delay

private const val MAX_WELL_HEIGHT_DP = 360

@Composable
private fun ansiPalette(palette: CodePalette): AnsiPalette {
    val basic = if (palette.well.luminance() < 0.5f) listOf(
        Color(0xFF0D1117), Color(0xFFFF7B72), Color(0xFF7EE787), Color(0xFFE3B341),
        Color(0xFF79C0FF), Color(0xFFD2A8FF), Color(0xFF56D4DD), Color(0xFFC9D1D9),
        Color(0xFF6E7681), Color(0xFFFFA198), Color(0xFFA5D6FF), Color(0xFFF2CC60),
        Color(0xFFA5D6FF), Color(0xFFE2C5FF), Color(0xFF99E9F2), Color(0xFFF0F6FC),
    ) else listOf(
        Color(0xFF24292F), Color(0xFFCF222E), Color(0xFF116329), Color(0xFF9A6700),
        Color(0xFF0969DA), Color(0xFF8250DF), Color(0xFF1B7C83), Color(0xFF57606A),
        Color(0xFF6E7781), Color(0xFFA40E26), Color(0xFF1A7F37), Color(0xFF7D4E00),
        Color(0xFF218BFF), Color(0xFF8250DF), Color(0xFF1B7C83), Color(0xFF1F2328),
    )
    return AnsiPalette(foreground = palette.text, background = palette.well, basic = basic)
}

/** Lines a folded work row shows before the reader asks for the rest. */
internal const val WELL_PREVIEW_LINES = 14
private const val WRAPPED_PREVIEW_CHARS = 700
private const val SCROLLED_PREVIEW_CHARS = 6_000

/** Hiding two or three lines behind a button costs more than it saves. */
private const val PREVIEW_SLACK_LINES = 3

/** The head of [code] worth drawing first, or null when it is short enough to show whole. One endless line counts as long too. */
internal fun wellPreview(code: String, lines: Int, chars: Int): String? {
    val breaks = generateSequence(code.indexOf('\n')) { code.indexOf('\n', it + 1) }.takeWhile { it >= 0 }.take(lines + PREVIEW_SLACK_LINES).toList()
    val byLine = if (breaks.size < lines + PREVIEW_SLACK_LINES) code.length else breaks[lines - 1]
    val end = if (byLine > chars * 5 / 4) chars else byLine
    return if (end >= code.length) null else code.substring(0, end)
}

/** The one ground every expanded detail sits on: code, output, diffs, lists and results. Stack sections with [WellDivider]. */
@Composable
internal fun WellFrame(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = codePalette().well, contentColor = codePalette().text) {
        Column(content = content)
    }
}

@Composable
internal fun WellDivider() = HorizontalDivider(thickness = 0.75.dp, color = codePalette().outline)

@Composable
internal fun WellHeader(title: String, modifier: Modifier = Modifier, meta: String? = null, actions: @Composable RowScope.() -> Unit = {}) {
    val colors = WhaleTheme.colors
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp).heightIn(min = 34.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            if (meta != null) Text(meta, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Normal), color = colors.textFaint, maxLines = 1, modifier = Modifier.padding(start = 8.dp))
        }
        actions()
    }
}

/** Full-width toggle under a shortened section. */
@Composable
internal fun WellMore(expanded: Boolean, onToggle: () -> Unit) {
    WellDivider()
    Row(
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onToggle).heightIn(min = 38.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(if (expanded) R.string.session_code_show_less else R.string.session_code_show_all), style = MaterialTheme.typography.labelMedium, color = WhaleTheme.colors.accent)
        Icon(if (expanded) WhaleIcons.Up else WhaleIcons.Down, contentDescription = null, tint = WhaleTheme.colors.accent, modifier = Modifier.padding(start = 4.dp).size(14.dp))
    }
}

/** A single code block in its own frame, as replies draw it. */
@Composable
internal fun CodeWell(
    code: String,
    language: String? = null,
    modifier: Modifier = Modifier,
) {
    if (language.orEmpty().lowercase() == "diff") {
        UnifiedDiffPanel(rows = remember(code) { parseUnifiedDiff(code) }, modifier = modifier)
        return
    }
    WellFrame(modifier) { CodeSection(code = code, language = language) }
}

/** Caption, wrap and copy over bounded, syntax-coloured text. Give [previewLines] to start with only the head of a long text. */
@Composable
internal fun CodeSection(
    code: String,
    language: String? = null,
    numbered: List<NumberedLine>? = null,
    title: String? = null,
    terminal: Boolean = false,
    wrap: Boolean = false,
    previewLines: Int? = null,
    maxHeight: Dp = MAX_WELL_HEIGHT_DP.dp,
) {
    val palette = codePalette()
    val colors = WhaleTheme.colors
    val ansiColors = ansiPalette(palette)
    val clipboard = LocalClipboardManager.current
    val plain = remember(code, numbered) { numbered?.joinToString("\n") { it.text } ?: code }
    val lineCount = remember(plain) { plain.count { it == '\n' } + 1 }
    var copied by remember { mutableStateOf(false) }
    var wrapped by remember { mutableStateOf(wrap) }
    var whole by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }
    val preview = remember(plain, previewLines, wrapped) {
        previewLines?.let { wellPreview(plain, it, if (wrapped) WRAPPED_PREVIEW_CHARS else SCROLLED_PREVIEW_CHARS) }
    }
    val shown = if (preview != null && !whole) preview else plain
    val colored = remember(shown, language, terminal, palette) {
        if (terminal) ansiText(shown, ansiColors) else highlightCode(shown, language, palette)
    }
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, lineHeight = 19.sp, color = palette.text)
    val gutter = mono.copy(color = palette.muted, textAlign = TextAlign.End)
    val caption = title ?: language?.takeIf { it.isNotBlank() } ?: stringResource(if (terminal) R.string.session_code_output else R.string.session_code_block)
    WellHeader(caption, meta = if (lineCount > 1) stringResource(R.string.session_code_lines, lineCount) else null) {
        IconAction(
            WhaleIcons.Wrap, stringResource(if (wrapped) R.string.session_code_nowrap else R.string.session_code_wrap), { wrapped = !wrapped },
            size = 34.dp, iconSize = 15.dp, tint = if (wrapped) colors.accent else colors.textFaint,
        )
        IconAction(
            if (copied) WhaleIcons.Check else WhaleIcons.Copy, stringResource(if (copied) R.string.session_code_copied else R.string.session_code_copy),
            { clipboard.setText(AnnotatedString(plain)); copied = true },
            size = 34.dp, iconSize = 14.dp, tint = if (copied) colors.success else colors.textFaint,
        )
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = maxWidth
        Box(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(rememberScrollState())) {
            SelectionContainer {
                when {
                    // Wrapped lines differ in height, so each one carries its own number.
                    numbered != null && wrapped -> Column(Modifier.padding(start = 6.dp, end = 12.dp, bottom = 11.dp)) {
                        val rows = remember(colored) { splitLines(colored) }
                        rows.forEachIndexed { index, line ->
                            Row(verticalAlignment = Alignment.Top) {
                                DisableSelection { Text(numbered.getOrNull(index)?.number?.toString().orEmpty(), style = gutter, modifier = Modifier.width(34.dp)) }
                                Text(line, style = mono, modifier = Modifier.weight(1f).padding(start = 12.dp))
                            }
                        }
                    }
                    // Unwrapped text shares one line height, so the numbers stay put while the code scrolls sideways.
                    numbered != null -> Row(Modifier.padding(start = 6.dp, bottom = 11.dp)) {
                        val numbers = remember(shown, numbered) { numbered.take(shown.count { it == '\n' } + 1).joinToString("\n") { it.number.toString() } }
                        DisableSelection { Text(numbers, style = gutter, softWrap = false, modifier = Modifier.widthIn(min = 34.dp)) }
                        Text(colored, style = mono, softWrap = false, modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp))
                    }
                    wrapped -> Text(colored, style = mono, modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 11.dp))
                    else -> Text(
                        colored, style = mono, softWrap = false,
                        modifier = Modifier.horizontalScroll(rememberScrollState()).widthIn(min = available).padding(start = 12.dp, end = 12.dp, bottom = 11.dp),
                    )
                }
            }
        }
    }
    if (preview != null) WellMore(whole) { whole = !whole }
}

private fun splitLines(text: AnnotatedString): List<AnnotatedString> {
    val out = ArrayList<AnnotatedString>()
    var from = 0
    while (true) {
        val at = text.text.indexOf('\n', from)
        if (at < 0) { out += text.subSequence(from, text.length); return out }
        out += text.subSequence(from, at)
        from = at + 1
    }
}

/** Unified diff card used by both edit tools and ```diff replies. Lines are never reconstructed as a patch. */
@Composable
internal fun UnifiedDiffPanel(
    rows: List<UnifiedDiffLine>,
    modifier: Modifier = Modifier,
    title: String? = null,
    additions: Int? = null,
    removals: Int? = null,
    maxHeight: Dp = MAX_WELL_HEIGHT_DP.dp,
) {
    if (rows.isEmpty()) return
    val palette = codePalette()
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, lineHeight = 19.sp)
    val added = additions ?: rows.count { it.kind == DiffLineKind.ADDED }
    val removed = removals ?: rows.count { it.kind == DiffLineKind.REMOVED }
    WellFrame(modifier) {
        if (title != null) {
            WellHeader(title) {
                val count = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold)
                if (added > 0) Text("+$added", style = count, color = palette.addedText, modifier = Modifier.padding(start = 8.dp))
                if (removed > 0) Text("−$removed", style = count, color = palette.removedText, modifier = Modifier.padding(start = 7.dp))
                Spacer(Modifier.width(8.dp))
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val available = maxWidth
            val vertical = rememberScrollState()
            val horizontal = rememberScrollState()
            Box(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(vertical)) {
                Column(Modifier.horizontalScroll(horizontal).widthIn(min = available).padding(vertical = 6.dp)) {
                    rows.forEach { line ->
                        val background = when (line.kind) {
                            DiffLineKind.ADDED -> palette.addedBackground
                            DiffLineKind.REMOVED -> palette.removedBackground
                            DiffLineKind.HUNK -> palette.hunkBackground
                            else -> Color.Transparent
                        }
                        val foreground = when (line.kind) {
                            DiffLineKind.ADDED -> palette.addedText
                            DiffLineKind.REMOVED -> palette.removedText
                            DiffLineKind.HUNK -> palette.text
                            DiffLineKind.META -> palette.muted
                            DiffLineKind.CONTEXT -> palette.text
                        }
                        val marker = when (line.kind) {
                            DiffLineKind.ADDED -> "+"
                            DiffLineKind.REMOVED -> "−"
                            else -> " "
                        }
                        Row(Modifier.widthIn(min = available).background(background).padding(horizontal = 8.dp), verticalAlignment = Alignment.Top) {
                            if (line.kind == DiffLineKind.HUNK || line.kind == DiffLineKind.META) {
                                Text(line.text, style = mono.copy(color = foreground, fontWeight = if (line.kind == DiffLineKind.HUNK) FontWeight.SemiBold else FontWeight.Normal), softWrap = false)
                            } else {
                                Text(line.oldNumber?.toString().orEmpty(), style = mono.copy(color = palette.muted, textAlign = TextAlign.End), modifier = Modifier.width(28.dp))
                                Text(line.newNumber?.toString().orEmpty(), style = mono.copy(color = palette.muted, textAlign = TextAlign.End), modifier = Modifier.width(30.dp).padding(end = 5.dp))
                                Text(marker, style = mono.copy(color = foreground, fontWeight = FontWeight.SemiBold), modifier = Modifier.width(15.dp))
                                Text(line.text.ifEmpty { " " }, style = mono.copy(color = foreground, fontWeight = if (line.kind == DiffLineKind.ADDED) FontWeight.Medium else FontWeight.Normal), softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}
