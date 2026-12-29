package dev.dsh.whale.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.dsh.whale.ui.theme.WhaleTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class TableAlign { START, CENTER, END }

internal sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Code(val language: String, val text: String) : MarkdownBlock
    data class Quote(val blocks: List<MarkdownBlock>) : MarkdownBlock
    data class ListRow(val level: Int, val marker: String, val text: String, val checked: Boolean? = null) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>, val aligns: List<TableAlign> = emptyList()) : MarkdownBlock
    data object Divider : MarkdownBlock
}

internal data class CodePalette(
    val well: Color,
    val header: Color,
    val text: Color,
    val muted: Color,
    val inlineCode: Color,
    val link: Color,
    val comment: Color,
    val string: Color,
    val number: Color,
    val keyword: Color,
    val functionName: Color,
    val typeName: Color,
    val addedBackground: Color,
    val addedText: Color,
    val removedBackground: Color,
    val removedText: Color,
    val hunkBackground: Color,
    val outline: Color,
)

/** Set inside a card, where a white well would vanish: code and tables then sit on the page ground instead. */
internal val LocalInsetWell = staticCompositionLocalOf { false }

/** Prose style of the Markdown being drawn; null means the conversation body. */
private val LocalProse = staticCompositionLocalOf<TextStyle?> { null }

@Composable
internal fun codePalette(): CodePalette {
    val palette = basePalette()
    return if (LocalInsetWell.current) palette.copy(well = WhaleTheme.colors.canvas) else palette
}

@Composable
private fun basePalette(): CodePalette {
    val scheme = MaterialTheme.colorScheme
    // Follow the actual Material scheme so an explicitly selected theme and previews agree with system dark mode.
    return if (scheme.background.luminance() < 0.5f) CodePalette(
        well = Color(0xFF15171C), header = Color(0xFF1E2128), text = Color(0xFFDEE5F0),
        muted = Color(0xFF8792A3), inlineCode = Color(0xFF9FB9E8).copy(alpha = 0.16f),
        link = Color(0xFF8BB8FF), comment = Color(0xFF8B98AA), string = Color(0xFF8CD6A8),
        number = Color(0xFFF0AD72), keyword = Color(0xFFC8A7FF), functionName = Color(0xFF8DBBFA),
        typeName = Color(0xFF79D3CC), addedBackground = Color(0xFF1D3B2B), addedText = Color(0xFFA8E4B9),
        removedBackground = Color(0xFF442326), removedText = Color(0xFFFFB4AD),
        hunkBackground = Color(0xFF282C35), outline = Color(0xFF2B2F38),
    ) else CodePalette(
        well = Color(0xFFFFFFFF), header = Color(0xFFEFF1F5), text = Color(0xFF20252D),
        muted = Color(0xFF788391), inlineCode = Color(0xFF3567B5).copy(alpha = 0.10f),
        link = Color(0xFF2463C4), comment = Color(0xFF748195), string = Color(0xFF21794A),
        number = Color(0xFFA6531A), keyword = Color(0xFF6B46B8), functionName = Color(0xFF235FAE),
        typeName = Color(0xFF0F7771), addedBackground = Color(0xFFDDF4E5), addedText = Color(0xFF125A35),
        removedBackground = Color(0xFFFCE3E1), removedText = Color(0xFF982C28),
        hunkBackground = Color(0xFFE8EDF5), outline = Color(0xFFE4E7ED),
    )
}

/** [quiet] sets the smaller, muted voice of folded work: thinking and what a tool wrote, next to the reply's own text. */
@Composable
fun MarkdownText(markdown: String, modifier: Modifier = Modifier, quiet: Boolean = false) {
    val blocks = rememberMarkdownBlocks(markdown)
    val prose = if (quiet) MaterialTheme.typography.bodySmall.copy(fontSize = 13.5.sp, lineHeight = 21.sp, color = WhaleTheme.colors.textMuted) else null
    CompositionLocalProvider(LocalProse provides prose) {
        SelectionContainer(modifier) {
            Column {
                blocks.forEachIndexed { index, block ->
                    if (index > 0) Spacer(Modifier.height(gapBetween(blocks[index - 1], block) * if (quiet) 0.75f else 1f))
                    MarkdownBlockView(block)
                }
            }
        }
    }
}

@Composable
private fun rememberMarkdownBlocks(markdown: String): List<MarkdownBlock> {
    // Unkeyed on purpose: while a reply streams, the last parse stays on screen until the next one is ready.
    var parsed by remember {
        mutableStateOf(if (markdown.length <= INLINE_PARSE_LIMIT) ParsedMarkdown(markdown, parseMarkdown(markdown)) else ParsedMarkdown(null, emptyList()))
    }
    LaunchedEffect(markdown) {
        if (parsed.source != markdown) parsed = ParsedMarkdown(markdown, withContext(Dispatchers.Default) { parseMarkdown(markdown) })
    }
    return parsed.blocks
}

/** Parse the accumulated document as one unit: fences and tables can span read windows. */
@Composable
internal fun MarkdownDocument(markdown: String, state: LazyListState, modifier: Modifier = Modifier) {
    val blocks = rememberMarkdownBlocks(markdown)
    CompositionLocalProvider(LocalInsetWell provides true) {
        SelectionContainer(modifier) {
            LazyColumn(state = state, contentPadding = PaddingValues(16.dp)) {
                itemsIndexed(blocks, contentType = { _, block -> block::class }) { index, block ->
                    if (index > 0) Spacer(Modifier.height(gapBetween(blocks[index - 1], block)))
                    MarkdownBlockView(block)
                }
            }
        }
    }
}

private class ParsedMarkdown(val source: String?, val blocks: List<MarkdownBlock>)
private const val INLINE_PARSE_LIMIT = 6_000

private fun gapBetween(above: MarkdownBlock, below: MarkdownBlock): Dp = when {
    above is MarkdownBlock.ListRow && below is MarkdownBlock.ListRow -> 5.dp
    above is MarkdownBlock.Quote || below is MarkdownBlock.Quote -> 12.dp
    below is MarkdownBlock.Heading -> 18.dp
    above is MarkdownBlock.Heading -> 8.dp
    below is MarkdownBlock.Code || above is MarkdownBlock.Code -> 12.dp
    else -> 10.dp
}

/** Conversation body: a little larger and looser than bodyMedium, which sets CJK lines too tight. */
@Composable
fun proseTextStyle(): TextStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 15.5.sp, lineHeight = 24.sp, letterSpacing = 0.sp)

@Composable
private fun MarkdownBlockView(block: MarkdownBlock, compact: Boolean = false) {
    val palette = codePalette()
    val quiet = LocalProse.current
    val prose = quiet ?: proseTextStyle()
    when (block) {
        is MarkdownBlock.Paragraph -> Text(
            remember(block.text, palette) { inlineMarkdown(block.text, palette) },
            style = if (compact && quiet == null) prose.copy(fontSize = 14.5.sp, lineHeight = 22.sp) else prose,
        )
        is MarkdownBlock.Heading -> {
            val size = if (quiet != null) 14.5.sp else when (block.level) { 1 -> 21.sp; 2 -> 18.sp; 3 -> 16.5.sp; else -> 15.5.sp }
            Text(
                remember(block.text, palette) { inlineMarkdown(block.text, palette) },
                style = prose.copy(fontSize = size, lineHeight = size * 1.42f, fontWeight = FontWeight.Bold, letterSpacing = (-0.1).sp),
                modifier = Modifier.padding(top = if (block.level <= 2) 4.dp else 2.dp),
            )
        }
        is MarkdownBlock.Code -> CodeWell(code = block.text, language = block.language.ifBlank { null })
        is MarkdownBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(11.dp)) {
            Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(palette.muted.copy(alpha = 0.55f)))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                block.blocks.forEach { child -> MarkdownBlockView(child, compact = true) }
            }
        }
        is MarkdownBlock.ListRow -> {
            val indent = (block.level.coerceIn(0, 5) * 15).dp
            val rowModifier = Modifier.fillMaxWidth().padding(start = indent)
            if (block.checked != null) {
                Row(rowModifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    val tint = if (block.checked) MaterialTheme.colorScheme.primary else palette.muted
                    Box(
                        Modifier.padding(top = 3.dp).size(17.dp).clip(RoundedCornerShape(5.dp))
                            .background(if (block.checked) MaterialTheme.colorScheme.primary else Color.Transparent)
                            .border(1.25.dp, if (block.checked) MaterialTheme.colorScheme.primary else palette.muted, RoundedCornerShape(5.dp)),
                        contentAlignment = Alignment.Center,
                    ) { if (block.checked) Icon(WhaleIcons.Check, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(13.dp)) }
                    Text(
                        remember(block.text, palette) { inlineMarkdown(block.text, palette) },
                        style = prose.copy(color = if (block.checked) palette.muted else prose.color),
                        modifier = Modifier.weight(1f),
                    )
                }
            } else {
                Row(rowModifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Text(block.marker, style = prose.copy(fontWeight = FontWeight.SemiBold), color = palette.muted, modifier = Modifier.widthIn(min = 10.dp))
                    Text(remember(block.text, palette) { inlineMarkdown(block.text, palette) }, style = prose, modifier = Modifier.weight(1f))
                }
            }
        }
        is MarkdownBlock.Table -> MarkdownTable(block, palette)
        MarkdownBlock.Divider -> HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp), color = palette.outline)
    }
}

private fun cellWeight(cell: String): Int = cell.replace("**", "").replace("__", "").replace("`", "").fold(0) { total, ch -> total + if (ch.code > 0x2E80) 2 else 1 }

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table, palette: CodePalette) {
    val count = table.headers.size
    val baseWidths = remember(table) { List(count) { index ->
        val longest = (listOf(table.headers.getOrElse(index) { "" }) + table.rows.map { it.getOrElse(index) { "" } }).maxOfOrNull { cellWeight(it) } ?: 8
        (longest.coerceIn(8, 28) * 6.7f + 28f).dp
    } }
    val bodyStyle = LocalProse.current?.copy(fontSize = 13.sp, lineHeight = 19.sp) ?: proseTextStyle().copy(fontSize = 14.sp, lineHeight = 21.sp)
    val shape = RoundedCornerShape(12.dp)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val extra = count.takeIf { it > 0 }?.let { ((maxWidth - baseWidths.fold(0.dp) { total, width -> total + width }) / it).coerceAtLeast(0.dp) } ?: 0.dp
        val widths = baseWidths.map { it + extra }
        Box(Modifier.fillMaxWidth().clip(shape).border(1.dp, palette.outline, shape).horizontalScroll(rememberScrollState())) {
            Column(Modifier.background(palette.well)) {
                Row(Modifier.background(palette.header)) {
                    table.headers.forEachIndexed { index, cell ->
                        Text(
                            remember(cell, palette) { inlineMarkdown(cell, palette) },
                            style = bodyStyle.copy(fontWeight = FontWeight.SemiBold),
                            textAlign = table.aligns.getOrNull(index)?.toTextAlign() ?: TextAlign.Start,
                            modifier = Modifier.width(widths.getOrElse(index) { 120.dp }).padding(horizontal = 11.dp, vertical = 10.dp),
                        )
                    }
                }
                HorizontalDivider(color = palette.outline)
                table.rows.forEachIndexed { rowIndex, cells ->
                    Row(Modifier.background(if (rowIndex % 2 == 1) palette.header.copy(alpha = 0.42f) else Color.Transparent)) {
                        table.headers.indices.forEach { index ->
                            val cell = cells.getOrElse(index) { "" }
                            Text(
                                remember(cell, palette) { inlineMarkdown(cell, palette) },
                                style = bodyStyle.copy(color = palette.text),
                                textAlign = table.aligns.getOrNull(index)?.toTextAlign() ?: TextAlign.Start,
                                modifier = Modifier.width(widths.getOrElse(index) { 120.dp }).padding(horizontal = 11.dp, vertical = 9.dp),
                            )
                        }
                    }
                    if (rowIndex < table.rows.lastIndex) HorizontalDivider(color = palette.outline.copy(alpha = 0.72f))
                }
            }
        }
    }
}

private fun TableAlign.toTextAlign(): TextAlign = when (this) {
    TableAlign.START -> TextAlign.Start
    TableAlign.CENTER -> TextAlign.Center
    TableAlign.END -> TextAlign.End
}

private val HEADING = Regex("^(#{1,6})\\s+(.+)$")
private val HORIZONTAL_RULE = Regex("^([-*_])(?:\\s*\\1){2,}$")
private val TASK_ROW = Regex("^[-*+]\\s+\\[([ xX])]\\s+(.+)$")
private val BULLET_ROW = Regex("^[-*+]\\s+(.+)$")
private val ORDERED_ROW = Regex("^(\\d+)[.)]\\s+(.+)$")
private val TABLE_SEPARATOR = Regex("^:?-{3,}:?$")
// Underscores only emphasize at word edges, otherwise snake_case_names lose characters.
private val INLINE_MARKDOWN = Regex("""(!?\[[^]]*]\([^)]+\)|`[^`\n]+`|\*\*.+?\*\*|(?<!\w)__(?=\S).+?__(?!\w)|~~.+?~~|<(?:https?://|mailto:)[^>\s]+>|\[[^]]+]\([^)]+\)|(?<!\*)\*(?=[^\s*])[^*\n]*?(?<=\S)\*(?!\*)|(?<![\w_])_(?=\S)[^_\n]+?_(?![\w_]))""")
private val BARE_URL = Regex("https?://[^\\s<>()]+[^\\s<>().,;:!?'\"]")
private val CODE_TOKENS = Regex("""(?s)/\*.*?\*/|//[^\n]*|#[^\n]*|"(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'|`[^`\n]*`|\b\d+(?:[._]\d+)*(?:[eE][+-]?\d+)?\b|[A-Za-z_][A-Za-z0-9_]*""")

private fun parseTableAlign(line: String): List<TableAlign>? {
    val cells = splitTableRow(line.trim())
    if (cells.isEmpty() || !cells.all { TABLE_SEPARATOR.matches(it.replace(" ", "")) }) return null
    return cells.map { cell ->
        val value = cell.trim()
        when { value.startsWith(":") && value.endsWith(":") -> TableAlign.CENTER; value.endsWith(":") -> TableAlign.END; else -> TableAlign.START }
    }
}

internal fun parseMarkdown(source: String): List<MarkdownBlock> = parseMarkdown(source.removePrefix("\uFEFF"), 0)

private fun parseMarkdown(source: String, quoteDepth: Int): List<MarkdownBlock> {
    val lines = source.replace("\r\n", "\n").split('\n')
    val blocks = mutableListOf<MarkdownBlock>()
    var index = 0
    fun flushParagraph(buffer: MutableList<String>) {
        if (buffer.isNotEmpty()) {
            blocks += MarkdownBlock.Paragraph(buffer.joinToString("\n").trim())
            buffer.clear()
        }
    }
    val paragraph = mutableListOf<String>()
    while (index < lines.size) {
        val line = lines[index]
        val trimmed = line.trim()
        val fenceMarker = trimmed.takeWhile { it == '`' || it == '~' }
        if (fenceMarker.length >= 3 && (fenceMarker.all { it == '`' } || fenceMarker.all { it == '~' })) {
            flushParagraph(paragraph)
            val language = trimmed.drop(fenceMarker.length).trim().substringBefore(' ').take(32)
            val code = mutableListOf<String>()
            index += 1
            while (index < lines.size) {
                val closing = lines[index].trim()
                val marker = closing.takeWhile { it == fenceMarker[0] }
                if (marker.length >= fenceMarker.length && closing.drop(marker.length).isBlank()) { index += 1; break }
                code += lines[index]
                index += 1
            }
            blocks += MarkdownBlock.Code(language, code.joinToString("\n"))
            continue
        }
        if (trimmed.isEmpty()) { flushParagraph(paragraph); index += 1; continue }
        if (index + 1 < lines.size && trimmed.contains('|')) {
            val aligns = parseTableAlign(lines[index + 1])
            val headers = if (aligns != null) splitTableRow(trimmed) else emptyList()
            if (aligns != null && aligns.size == headers.size) {
                flushParagraph(paragraph)
                index += 2
                val rows = mutableListOf<List<String>>()
                while (index < lines.size && lines[index].trim().contains('|') && lines[index].isNotBlank()) {
                    rows += splitTableRow(lines[index].trim())
                    index += 1
                }
                blocks += MarkdownBlock.Table(headers, rows, aligns)
                continue
            }
        }
        val heading = HEADING.find(trimmed)
        if (heading != null) {
            flushParagraph(paragraph)
            blocks += MarkdownBlock.Heading(heading.groupValues[1].length, heading.groupValues[2])
            index += 1
            continue
        }
        if (paragraph.isNotEmpty() && (trimmed.all { it == '=' } || trimmed.all { it == '-' })) {
            blocks += MarkdownBlock.Heading(if (trimmed.first() == '=') 1 else 2, paragraph.joinToString("\n").trim())
            paragraph.clear()
            index += 1
            continue
        }
        if (HORIZONTAL_RULE.matches(trimmed)) { flushParagraph(paragraph); blocks += MarkdownBlock.Divider; index += 1; continue }
        if (quoteDepth < 8 && trimmed.startsWith(">")) {
            flushParagraph(paragraph)
            val quote = mutableListOf<String>()
            while (index < lines.size && lines[index].trim().startsWith(">")) { quote += lines[index].trim().removePrefix(">").trimStart(); index += 1 }
            blocks += MarkdownBlock.Quote(parseMarkdown(quote.joinToString("\n"), quoteDepth + 1))
            continue
        }
        val task = TASK_ROW.find(trimmed)
        if (task != null) {
            flushParagraph(paragraph)
            blocks += MarkdownBlock.ListRow(listLevel(line), "", task.groupValues[2], checked = task.groupValues[1].lowercase() == "x")
            index += 1
            continue
        }
        val bullet = BULLET_ROW.find(trimmed)
        if (bullet != null) { flushParagraph(paragraph); blocks += MarkdownBlock.ListRow(listLevel(line), "•", bullet.groupValues[1]); index += 1; continue }
        val ordered = ORDERED_ROW.find(trimmed)
        if (ordered != null) { flushParagraph(paragraph); blocks += MarkdownBlock.ListRow(listLevel(line), ordered.groupValues[1] + ".", ordered.groupValues[2]); index += 1; continue }
        val openRow = blocks.lastOrNull() as? MarkdownBlock.ListRow
        if (openRow != null && paragraph.isEmpty() && line.startsWith("  ") && lines[index - 1].isNotBlank()) {
            blocks[blocks.lastIndex] = openRow.copy(text = openRow.text + "\n" + trimmed)
            index += 1
            continue
        }
        paragraph += line
        index += 1
    }
    flushParagraph(paragraph)
    return blocks
}

private fun listLevel(line: String): Int {
    val indent = line.takeWhile { it == ' ' || it == '\t' }.sumOf { if (it == '\t') 4L else 1L }.toInt()
    return ((indent + 1) / 3).coerceIn(0, 5)
}

private fun splitTableRow(line: String): List<String> {
    val text = line.trim().removePrefix("|").removeSuffix("|")
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var escaped = false
    var code = false
    text.forEach { char ->
        when {
            escaped -> { current.append(char); escaped = false }
            char == '\\' -> { escaped = true; current.append(char) }
            char == '`' -> { code = !code; current.append(char) }
            char == '|' && !code -> { cells += current.toString().trim(); current.clear() }
            else -> current.append(char)
        }
    }
    cells += current.toString().trim()
    return cells
}

private fun inlineMarkdown(text: String, palette: CodePalette): AnnotatedString = buildAnnotatedString { appendInline(text, palette) }

private fun AnnotatedString.Builder.appendPlain(text: String, palette: CodePalette) {
    var from = 0
    BARE_URL.findAll(text).forEach { match ->
        append(text.substring(from, match.range.first))
        withLink(LinkAnnotation.Url(match.value)) {
            withStyle(SpanStyle(color = palette.link)) { append(match.value) }
        }
        from = match.range.last + 1
    }
    append(text.substring(from))
}

private fun AnnotatedString.Builder.appendInline(text: String, palette: CodePalette) {
    var cursor = 0
    INLINE_MARKDOWN.findAll(text).forEach { match ->
        appendPlain(text.substring(cursor, match.range.first), palette)
        val value = match.value
        when {
            value.startsWith("![") -> {
                val close = value.indexOf("](")
                val label = value.substring(2, close).ifBlank { "图片" }
                val url = value.substring(close + 2, value.length - 1)
                if (url.startsWith("https://") || url.startsWith("http://")) withLink(LinkAnnotation.Url(url)) {
                    withStyle(SpanStyle(color = palette.link)) { append("▧ $label") }
                } else append("▧ $label")
            }
            value.startsWith("**") || value.startsWith("__") -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { appendInline(value.drop(2).dropLast(2), palette) }
            value.startsWith("~~") -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough, color = palette.muted)) { append(value.drop(2).dropLast(2)) }
            value.startsWith("`") -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 0.9.em, background = palette.inlineCode, color = palette.text)) { append(value.drop(1).dropLast(1)) }
            value.startsWith("<") && value.endsWith(">") -> {
                val url = value.drop(1).dropLast(1)
                withLink(LinkAnnotation.Url(url)) { withStyle(SpanStyle(color = palette.link)) { append(url.removePrefix("mailto:")) } }
            }
            value.startsWith("[") -> {
                val close = value.indexOf("](")
                val label = value.substring(1, close)
                val url = value.substring(close + 2, value.length - 1)
                if (url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:")) {
                    withLink(LinkAnnotation.Url(url)) { withStyle(SpanStyle(color = palette.link)) { appendInline(label, palette) } }
                } else append(label)
            }
            else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { appendInline(value.drop(1).dropLast(1), palette) }
        }
        cursor = match.range.last + 1
    }
    appendPlain(text.substring(cursor), palette)
}

private fun keywordsFor(language: String): Set<String> {
    val raw = when (language.lowercase()) {
            "kt", "kotlin" -> "fun val var class object interface data sealed private public internal override suspend init return if else when for while try catch throw finally import package null true false this super is as in out enum companion by lateinit"
            "swift" -> "func let var class struct enum protocol extension private public internal override init return if else switch case for while try catch throw finally import nil true false self some any async await guard defer in where repeat"
            "py", "python" -> "def class lambda return if elif else for while try except finally raise import from as None True False self async await with yield pass break continue match case and or not in is"
            "go" -> "func var const type struct interface package import return if else for range go defer select switch case nil true false chan map default fallthrough break continue"
            "rust", "rs" -> "fn let mut pub struct enum trait impl for while loop if else match return use mod crate const static async await move where type true false self Self break continue unsafe"
            "ts", "tsx", "typescript", "js", "jsx", "javascript" -> "function const let var class interface type extends implements return if else switch case for while try catch finally throw import from export new null undefined true false async await public private protected static readonly as in of typeof instanceof void enum declare namespace"
            "java", "c", "cpp", "c++", "csharp", "cs", "kotlin" -> "class interface enum public private protected static final abstract return if else switch case for while do try catch finally throw import package new null true false void int long boolean double float char byte short extends implements this super break continue default synchronized volatile"
            "bash", "sh", "shell", "zsh" -> "if then else elif fi for while do done case esac in function local export readonly return exit set unset trap source alias true false"
            "powershell" -> "function param begin process end if elseif else foreach for while do switch try catch finally throw return break continue class enum true false null filter"
            "sql" -> "select from where join left right inner outer on as group by order having limit offset insert into values update set delete create table alter drop index view primary key foreign references distinct union all and or not null true false case when then else end"
            "json" -> "true false null"
            "yaml", "yml", "toml" -> "true false null yes no on off"
            "css", "scss" -> "important media supports keyframes import from to and not only"
            else -> "function const let var class interface type extends implements return if else switch case for while try catch finally throw import from export new null undefined true false async await public private static void int long boolean"
    }
    return raw.split(' ').toSet()
}

/** Lightweight syntax colouring for prose code blocks and tool source/output wells. */
internal fun highlightCode(code: String, language: String?, palette: CodePalette): AnnotatedString {
    val lang = language.orEmpty().lowercase()
    val keywords = keywordsFor(lang)
    val hashComments = lang in setOf("py", "python", "bash", "sh", "shell", "zsh", "yaml", "yml", "toml", "rb", "ruby", "r", "perl", "powershell", "ps1", "dockerfile", "makefile")
    return buildAnnotatedString {
        var cursor = 0
        CODE_TOKENS.findAll(code).forEach { match ->
            append(code.substring(cursor, match.range.first))
            val token = match.value
            val isHashComment = token.startsWith("#")
            val style = when {
                token.startsWith("//") || token.startsWith("/*") || (isHashComment && hashComments) -> SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
                token.startsWith("\"") || token.startsWith("'") || token.startsWith("`") -> SpanStyle(color = palette.string)
                token.firstOrNull()?.isDigit() == true -> SpanStyle(color = palette.number)
                token in keywords -> SpanStyle(color = palette.keyword, fontWeight = FontWeight.SemiBold)
                token.firstOrNull()?.isUpperCase() == true -> SpanStyle(color = palette.typeName)
                code.getOrNull(match.range.last + 1) == '(' -> SpanStyle(color = palette.functionName)
                else -> null
            }
            if (style == null) append(token) else withStyle(style) { append(token) }
            cursor = match.range.last + 1
        }
        append(code.substring(cursor))
    }
}
