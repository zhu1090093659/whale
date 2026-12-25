package dev.dsh.whale.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

/** Shared code/result well: language caption, copy, optional wrap, bounded scrolling and syntax colour. */
@Composable
internal fun CodeWell(
    code: String,
    language: String? = null,
    numbered: List<NumberedLine>? = null,
    terminal: Boolean = false,
    modifier: Modifier = Modifier,
    maxHeight: Dp = MAX_WELL_HEIGHT_DP.dp,
) {
    if (language.orEmpty().lowercase() == "diff" && numbered == null) {
        UnifiedDiffPanel(rows = remember(code) { parseUnifiedDiff(code) }, modifier = modifier)
        return
    }
    val palette = codePalette()
    val ansiColors = ansiPalette(palette)
    val clipboard = LocalClipboardManager.current
    val plain = numbered?.joinToString("\n") { it.text } ?: code
    var copied by remember { mutableStateOf(false) }
    var wrapped by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(1_400); copied = false } }
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp, lineHeight = 20.sp)
    val caption = language?.takeIf { it.isNotBlank() } ?: if (terminal) stringResource(R.string.session_code_output) else stringResource(R.string.session_code_block)
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = palette.well) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().background(palette.header).padding(start = 12.dp, end = 4.dp).heightIn(min = 38.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(caption, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (!terminal) TextButton(
                    onClick = { wrapped = !wrapped },
                    contentPadding = PaddingValues(horizontal = 7.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) { Text(if (wrapped) stringResource(R.string.session_code_nowrap) else stringResource(R.string.session_code_wrap), style = MaterialTheme.typography.labelSmall, color = palette.muted) }
                TextButton(
                    onClick = { clipboard.setText(AnnotatedString(plain)); copied = true },
                    contentPadding = PaddingValues(horizontal = 7.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) {
                    Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy, contentDescription = null, tint = if (copied) MaterialTheme.colorScheme.primary else palette.muted, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(if (copied) R.string.session_code_copied else R.string.session_code_copy), style = MaterialTheme.typography.labelSmall, color = if (copied) MaterialTheme.colorScheme.primary else palette.muted)
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val available = maxWidth
                val vertical = rememberScrollState()
                val horizontal = rememberScrollState()
                val bodyModifier = if (wrapped) Modifier.fillMaxWidth() else Modifier.horizontalScroll(horizontal).widthIn(min = available)
                Box(Modifier.fillMaxWidth().heightIn(max = maxHeight).verticalScroll(vertical)) {
                    SelectionContainer {
                        Box(bodyModifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                            when {
                                numbered != null -> Column {
                                    numbered.forEach { line ->
                                        val colored = remember(line.text, language, palette) { highlightCode(line.text, language, palette) }
                                        Row(verticalAlignment = Alignment.Top) {
                                            Text(
                                                line.number.toString(),
                                                style = mono.copy(color = palette.muted, textAlign = TextAlign.End),
                                                modifier = Modifier.width(38.dp).padding(end = 10.dp),
                                            )
                                            Text(
                                                colored,
                                                style = mono.copy(color = palette.text),
                                                softWrap = wrapped,
                                                modifier = if (wrapped) Modifier.weight(1f) else Modifier,
                                            )
                                        }
                                    }
                                }
                                terminal -> Text(
                                    remember(code, palette, ansiColors) { ansiText(code, ansiColors) },
                                    style = mono.copy(color = palette.text),
                                    softWrap = wrapped,
                                )
                                else -> Text(
                                    remember(code, language, palette) { highlightCode(code, language, palette) },
                                    style = mono.copy(color = palette.text),
                                    softWrap = wrapped,
                                )
                            }
                        }
                    }
                }
            }
        }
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
    maxHeight: Dp = 420.dp,
) {
    if (rows.isEmpty()) return
    val palette = codePalette()
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.5.sp, lineHeight = 19.sp)
    val added = additions ?: rows.count { it.kind == DiffLineKind.ADDED }
    val removed = removals ?: rows.count { it.kind == DiffLineKind.REMOVED }
    Surface(modifier = modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = palette.well) {
        Column {
            if (title != null) {
                Row(Modifier.fillMaxWidth().background(palette.header).padding(horizontal = 12.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(title, style = mono.copy(fontWeight = FontWeight.SemiBold, color = palette.text), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (added > 0) Text("+$added", style = mono.copy(fontWeight = FontWeight.SemiBold), color = palette.addedText, modifier = Modifier.padding(start = 8.dp))
                    if (removed > 0) Text("−$removed", style = mono.copy(fontWeight = FontWeight.SemiBold), color = palette.removedText, modifier = Modifier.padding(start = 7.dp))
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
}
