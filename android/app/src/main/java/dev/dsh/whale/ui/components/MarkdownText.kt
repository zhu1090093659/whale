package dev.dsh.whale.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface MarkdownBlock {
    data class Paragraph(val text: String) : MarkdownBlock
    data class Heading(val level: Int, val text: String) : MarkdownBlock
    data class Code(val language: String, val text: String) : MarkdownBlock
    data class Quote(val text: String) : MarkdownBlock
    data class ListRow(val ordered: Boolean, val marker: String, val text: String) : MarkdownBlock
    data class Table(val headers: List<String>, val rows: List<List<String>>) : MarkdownBlock
    data object Divider : MarkdownBlock
}

@Composable
fun MarkdownText(markdown: String, modifier: Modifier = Modifier) {
    val blocks by produceState(initialValue = emptyList<MarkdownBlock>(), markdown) {
        value = withContext(Dispatchers.Default) { parseMarkdown(markdown) }
    }
    SelectionContainer(modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            blocks.forEach { block -> MarkdownBlockView(block) }
        }
    }
}

@Composable
private fun MarkdownBlockView(block: MarkdownBlock) {
    when (block) {
        is MarkdownBlock.Paragraph -> {
            val rendered = remember(block.text) { inlineMarkdown(block.text) }
            Text(rendered, style = MaterialTheme.typography.bodyMedium)
        }
        is MarkdownBlock.Heading -> {
            val rendered = remember(block.text) { inlineMarkdown(block.text) }
            val style = when (block.level) {
                1 -> MaterialTheme.typography.headlineSmall
                2 -> MaterialTheme.typography.titleLarge
                3 -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.titleSmall
            }
            Text(rendered, style = style)
        }
        is MarkdownBlock.Code -> CodeBlock(block)
        is MarkdownBlock.Quote -> {
            val rendered = remember(block.text) { inlineMarkdown(block.text) }
            Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), RoundedCornerShape(8.dp)).padding(12.dp)) {
                Text(rendered, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
        }
        is MarkdownBlock.ListRow -> {
            val rendered = remember(block.text) { inlineMarkdown(block.text) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(block.marker, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.primary)
                Text(rendered, style = MaterialTheme.typography.bodyMedium)
            }
        }
        is MarkdownBlock.Table -> MarkdownTable(block)
        MarkdownBlock.Divider -> HorizontalDivider()
    }
}

@Composable
private fun CodeBlock(block: MarkdownBlock.Code) {
    val highlighted = remember(block.text, block.language) { highlightCode(block.text, block.language) }
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (block.language.isNotBlank()) Text(block.language, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            highlighted,
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
    }
}

@Composable
private fun MarkdownTable(table: MarkdownBlock.Table) {
    Column(Modifier.horizontalScroll(rememberScrollState()).background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), RoundedCornerShape(10.dp)).padding(8.dp)) {
        Row { table.headers.forEach { cell -> Text(inlineMarkdown(cell), Modifier.width(160.dp).padding(8.dp), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold) } }
        HorizontalDivider()
        table.rows.forEach { row ->
            Row {
                table.headers.indices.forEach { index ->
                    Text(inlineMarkdown(row.getOrElse(index) { "" }), Modifier.width(160.dp).padding(8.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private val HEADING = Regex("^(#{1,6})\\s+(.+)$")
private val HORIZONTAL_RULE = Regex("^([-*_])(?:\\s*\\1){2,}$")
private val TASK_ROW = Regex("^[-*+]\\s+\\[([ xX])]\\s+(.+)$")
private val BULLET_ROW = Regex("^[-*+]\\s+(.+)$")
private val ORDERED_ROW = Regex("^(\\d+)[.)]\\s+(.+)$")
private val TABLE_SEPARATOR = Regex("^:?-{3,}:?$")
private val INLINE_MARKDOWN = Regex("(\\*\\*.+?\\*\\*|__.+?__|~~.+?~~|`.+?`|\\[[^]]+]\\([^)]+\\)|(?<!\\*)\\*[^*]+?\\*(?!\\*)|(?<!_)_[^_]+?_(?!_))")
private val CODE_TOKENS = Regex("""(//[^\n]*|#[^\n]*|/\*[\s\S]*?\*/|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\b\d+(?:\.\d+)?\b|[A-Za-z_][A-Za-z0-9_]*)""")

private fun parseMarkdown(source: String): List<MarkdownBlock> {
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
        if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
            flushParagraph(paragraph)
            val fence = trimmed.take(3)
            val language = trimmed.drop(3).trim().take(32)
            val code = mutableListOf<String>()
            index += 1
            while (index < lines.size && !lines[index].trim().startsWith(fence)) { code += lines[index]; index += 1 }
            if (index < lines.size) index += 1
            blocks += MarkdownBlock.Code(language, code.joinToString("\n"))
            continue
        }
        if (trimmed.isEmpty()) { flushParagraph(paragraph); index += 1; continue }
        if (index + 1 < lines.size && trimmed.contains('|') && isTableSeparator(lines[index + 1])) {
            flushParagraph(paragraph)
            val headers = splitTableRow(trimmed)
            index += 2
            val rows = mutableListOf<List<String>>()
            while (index < lines.size && lines[index].trim().contains('|') && lines[index].isNotBlank()) {
                rows += splitTableRow(lines[index].trim())
                index += 1
            }
            blocks += MarkdownBlock.Table(headers, rows)
            continue
        }
        val heading = HEADING.find(trimmed)
        if (heading != null) {
            flushParagraph(paragraph)
            blocks += MarkdownBlock.Heading(heading.groupValues[1].length, heading.groupValues[2])
            index += 1
            continue
        }
        if (HORIZONTAL_RULE.matches(trimmed)) { flushParagraph(paragraph); blocks += MarkdownBlock.Divider; index += 1; continue }
        if (trimmed.startsWith(">")) {
            flushParagraph(paragraph)
            val quote = mutableListOf<String>()
            while (index < lines.size && lines[index].trim().startsWith(">")) { quote += lines[index].trim().removePrefix(">").trimStart(); index += 1 }
            blocks += MarkdownBlock.Quote(quote.joinToString("\n"))
            continue
        }
        val task = TASK_ROW.find(trimmed)
        if (task != null) {
            flushParagraph(paragraph)
            val checked = task.groupValues[1].lowercase() == "x"
            blocks += MarkdownBlock.ListRow(false, if (checked) "[x]" else "[ ]", task.groupValues[2])
            index += 1
            continue
        }
        val bullet = BULLET_ROW.find(trimmed)
        if (bullet != null) { flushParagraph(paragraph); blocks += MarkdownBlock.ListRow(false, "•", bullet.groupValues[1]); index += 1; continue }
        val ordered = ORDERED_ROW.find(trimmed)
        if (ordered != null) { flushParagraph(paragraph); blocks += MarkdownBlock.ListRow(true, ordered.groupValues[1] + ".", ordered.groupValues[2]); index += 1; continue }
        paragraph += line
        index += 1
    }
    flushParagraph(paragraph)
    return blocks
}

private fun isTableSeparator(line: String): Boolean {
    val cells = splitTableRow(line.trim())
    return cells.isNotEmpty() && cells.all { TABLE_SEPARATOR.matches(it.replace(" ", "")) }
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

private fun inlineMarkdown(text: String): AnnotatedString = buildAnnotatedString {
    var cursor = 0
    INLINE_MARKDOWN.findAll(text).forEach { match ->
        append(text.substring(cursor, match.range.first))
        val value = match.value
        when {
            value.startsWith("**") || value.startsWith("__") -> withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(value.drop(2).dropLast(2)) }
            value.startsWith("~~") -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(value.drop(2).dropLast(2)) }
            value.startsWith("`") -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = Color(0x224176E6))) { append(value.drop(1).dropLast(1)) }
            value.startsWith("[") -> {
                val close = value.indexOf("](")
                val label = value.substring(1, close)
                val url = value.substring(close + 2, value.length - 1)
                if (url.startsWith("https://") || url.startsWith("http://") || url.startsWith("mailto:")) {
                    withLink(LinkAnnotation.Url(url)) { withStyle(SpanStyle(color = Color(0xFF4176E6), textDecoration = TextDecoration.Underline)) { append(label) } }
                } else append(label)
            }
            else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(value.drop(1).dropLast(1)) }
        }
        cursor = match.range.last + 1
    }
    append(text.substring(cursor))
}

private fun highlightCode(code: String, language: String): AnnotatedString {
    val keywords = when (language.lowercase()) {
        "kt", "kotlin" -> "fun val var class object interface data sealed private public internal override suspend init return if else when for while try catch throw import package null true false this super"
        "swift" -> "func let var class struct enum protocol extension private public internal override init return if else switch case for while try catch throw import nil true false self some any async await"
        "py", "python" -> "def class lambda return if elif else for while try except raise import from as None True False self async await with yield pass break continue"
        "go" -> "func var const type struct interface package import return if else for range go defer select switch case nil true false chan map"
        else -> "function const let var class interface type extends implements return if else switch case for while try catch throw import from export new null undefined true false async await public private static void int long boolean"
    }.split(' ').toSet()
    return buildAnnotatedString {
        var cursor = 0
        CODE_TOKENS.findAll(code).forEach { match ->
            append(code.substring(cursor, match.range.first))
            val token = match.value
            val style = when {
                token.startsWith("//") || token.startsWith("#") || token.startsWith("/*") -> SpanStyle(color = Color(0xFF7A8494), fontStyle = FontStyle.Italic)
                token.startsWith("\"") || token.startsWith("'") -> SpanStyle(color = Color(0xFF2C7A4B))
                token.firstOrNull()?.isDigit() == true -> SpanStyle(color = Color(0xFF9A4E00))
                token in keywords -> SpanStyle(color = Color(0xFF7A3E9D), fontWeight = FontWeight.SemiBold)
                else -> null
            }
            if (style == null) append(token) else withStyle(style) { append(token) }
            cursor = match.range.last + 1
        }
        append(code.substring(cursor))
    }
}
