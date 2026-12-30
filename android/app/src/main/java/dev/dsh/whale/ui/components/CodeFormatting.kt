package dev.dsh.whale.ui.components

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle

enum class DiffLineKind { CONTEXT, ADDED, REMOVED, HUNK, META }

data class UnifiedDiffLine(
    val oldNumber: Int?,
    val newNumber: Int?,
    val kind: DiffLineKind,
    val text: String,
)

private fun sourceLines(text: String?): List<String> {
    if (text.isNullOrEmpty()) return emptyList()
    val body = text.replace("\r\n", "\n").removeSuffix("\n")
    return if (body.isEmpty()) emptyList() else body.split('\n')
}

/** Line diff for edit/write metadata. Large replacements fall back to one removed and one added block. */
internal fun unifiedDiff(oldText: String?, newText: String?): List<UnifiedDiffLine> {
    val before = sourceLines(oldText)
    val after = sourceLines(newText)
    var prefix = 0
    while (prefix < before.size && prefix < after.size && before[prefix] == after[prefix]) prefix += 1
    var suffix = 0
    while (suffix < before.size - prefix && suffix < after.size - prefix && before[before.size - 1 - suffix] == after[after.size - 1 - suffix]) suffix += 1
    val out = ArrayList<UnifiedDiffLine>()
    for (index in 0 until prefix) out += UnifiedDiffLine(index + 1, index + 1, DiffLineKind.CONTEXT, before[index])
    val a = before.subList(prefix, before.size - suffix)
    val b = after.subList(prefix, after.size - suffix)
    var oldNo = prefix + 1
    var newNo = prefix + 1
    if (a.isEmpty() || b.isEmpty() || a.size.toLong() * b.size.toLong() > 1_500_000L) {
        a.forEach { out += UnifiedDiffLine(oldNo++, null, DiffLineKind.REMOVED, it) }
        b.forEach { out += UnifiedDiffLine(null, newNo++, DiffLineKind.ADDED, it) }
    } else {
        val n = a.size
        val m = b.size
        val lcs = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) {
            for (j in m - 1 downTo 0) {
                lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
            }
        }
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                a[i] == b[j] -> { out += UnifiedDiffLine(oldNo++, newNo++, DiffLineKind.CONTEXT, a[i]); i += 1; j += 1 }
                lcs[i + 1][j] >= lcs[i][j + 1] -> out += UnifiedDiffLine(oldNo++, null, DiffLineKind.REMOVED, a[i++])
                else -> out += UnifiedDiffLine(null, newNo++, DiffLineKind.ADDED, b[j++])
            }
        }
        while (i < n) out += UnifiedDiffLine(oldNo++, null, DiffLineKind.REMOVED, a[i++])
        while (j < m) out += UnifiedDiffLine(null, newNo++, DiffLineKind.ADDED, b[j++])
    }
    for (offset in 0 until suffix) {
        val oldIndex = before.size - suffix + offset
        val newIndex = after.size - suffix + offset
        out += UnifiedDiffLine(oldIndex + 1, newIndex + 1, DiffLineKind.CONTEXT, before[oldIndex])
    }
    return out
}

private val HUNK_HEADER = Regex("""^@@ -(\d+)(?:,\d+)? \+(\d+)(?:,\d+)? @@(.*)$""")

/** Parses a fenced ```diff block; this is display only and never used to apply a patch. */
internal fun parseUnifiedDiff(text: String): List<UnifiedDiffLine> {
    val out = ArrayList<UnifiedDiffLine>()
    var oldLine = 0
    var newLine = 0
    var inside = false
    for (line in sourceLines(text)) {
        val hunk = HUNK_HEADER.matchEntire(line)
        if (hunk != null) {
            oldLine = hunk.groupValues[1].toIntOrNull() ?: 0
            newLine = hunk.groupValues[2].toIntOrNull() ?: 0
            inside = true
            out += UnifiedDiffLine(null, null, DiffLineKind.HUNK, line)
        } else if (inside && line.startsWith("+")) {
            out += UnifiedDiffLine(null, newLine++, DiffLineKind.ADDED, line.drop(1))
        } else if (inside && line.startsWith("-")) {
            out += UnifiedDiffLine(oldLine++, null, DiffLineKind.REMOVED, line.drop(1))
        } else if (inside && (line.startsWith(" ") || line.isEmpty())) {
            out += UnifiedDiffLine(oldLine++, newLine++, DiffLineKind.CONTEXT, line.drop(1))
        } else {
            if (line.startsWith("diff --git ") || line.startsWith("--- ") || line.startsWith("+++ ")) inside = false
            out += UnifiedDiffLine(null, null, DiffLineKind.META, line)
        }
    }
    return out
}

data class AnsiPalette(val foreground: Color, val background: Color, val basic: List<Color>)

private fun ansi256(index: Int, palette: AnsiPalette): Color? {
    if (index < 0 || index > 255) return null
    if (index < 16) return palette.basic.getOrNull(index)
    if (index < 232) {
        val steps = intArrayOf(0, 95, 135, 175, 215, 255)
        val n = index - 16
        return Color(steps[n / 36], steps[(n / 6) % 6], steps[n % 6])
    }
    val grey = 8 + (index - 232) * 10
    return Color(grey, grey, grey)
}

/** Terminal output: keep colours and emphasis, drop cursor/erase control sequences. */
internal fun ansiText(input: String, palette: AnsiPalette): AnnotatedString = buildAnnotatedString {
    var foreground: Color? = null
    var background: Color? = null
    var bold = false
    var dim = false
    var italic = false
    var underline = false
    var inverse = false
    fun emit(from: Int, to: Int) {
        if (to <= from) return
        var fg = foreground
        var bg = background
        if (inverse) { val swap = fg; fg = bg ?: palette.background; bg = swap ?: palette.foreground }
        val style = SpanStyle(
            color = fg ?: palette.foreground,
            background = bg ?: Color.Transparent,
            fontWeight = if (bold) FontWeight.SemiBold else null,
            fontStyle = if (italic) FontStyle.Italic else null,
            textDecoration = if (underline) TextDecoration.Underline else null,
        )
        val clean = input.substring(from, to).replace("\r", "").filter { it == '\n' || it == '\t' || it >= ' ' }
        withStyle(if (dim) style.copy(color = (fg ?: palette.foreground).copy(alpha = 0.62f)) else style) { append(clean) }
    }
    fun applySgr(parameters: String) {
        val values = if (parameters.isEmpty()) listOf(0) else parameters.split(';').map { it.toIntOrNull() ?: 0 }
        var k = 0
        while (k < values.size) {
            val code = values[k]
            when {
                code == 0 -> { foreground = null; background = null; bold = false; dim = false; italic = false; underline = false; inverse = false }
                code == 1 -> bold = true
                code == 2 -> dim = true
                code == 3 -> italic = true
                code == 4 -> underline = true
                code == 22 -> { bold = false; dim = false }
                code == 23 -> italic = false
                code == 24 -> underline = false
                code == 7 -> inverse = true
                code == 27 -> inverse = false
                code == 39 -> foreground = null
                code == 49 -> background = null
                code in 30..37 -> foreground = palette.basic.getOrNull(code - 30)
                code in 90..97 -> foreground = palette.basic.getOrNull(code - 90 + 8)
                code in 40..47 -> background = palette.basic.getOrNull(code - 40)
                code in 100..107 -> background = palette.basic.getOrNull(code - 100 + 8)
                code == 38 || code == 48 -> {
                    val isForeground = code == 38
                    val mode = values.getOrNull(k + 1)
                    val picked = if (mode == 5) ansi256(values.getOrNull(k + 2) ?: -1, palette) else if (mode == 2) {
                        val r = values.getOrNull(k + 2)?.coerceIn(0, 255)
                        val g = values.getOrNull(k + 3)?.coerceIn(0, 255)
                        val b = values.getOrNull(k + 4)?.coerceIn(0, 255)
                        if (r != null && g != null && b != null) Color(r, g, b) else null
                    } else null
                    if (isForeground) foreground = picked else background = picked
                    k += if (mode == 5) 2 else if (mode == 2) 4 else 0
                }
            }
            k += 1
        }
    }
    var cursor = 0
    while (cursor < input.length) {
        val escape = input.indexOf('\u001b', cursor)
        if (escape < 0) { emit(cursor, input.length); break }
        emit(cursor, escape)
        if (escape + 1 >= input.length) break
        when (input[escape + 1]) {
            '[' -> {
                var end = escape + 2
                while (end < input.length && input[end].code !in 0x40..0x7E) end += 1
                if (end < input.length) {
                    if (input[end] == 'm') applySgr(input.substring(escape + 2, end))
                    cursor = end + 1
                } else cursor = input.length
            }
            ']' -> {
                val bell = input.indexOf('\u0007', escape + 2)
                val st = input.indexOf("\u001b\\", escape + 2)
                cursor = when {
                    bell < 0 && st < 0 -> input.length
                    bell < 0 -> st + 2
                    st < 0 -> bell + 1
                    else -> minOf(bell + 1, st + 2)
                }
            }
            else -> cursor = escape + 2
        }
    }
}
