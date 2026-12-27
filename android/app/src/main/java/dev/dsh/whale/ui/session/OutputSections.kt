package dev.dsh.whale.ui.session

import dev.dsh.whale.session.model.NumberedLine
import dev.dsh.whale.session.model.ToolPresenters

/** One readable part of a tool's raw output. [numbered] is set when the text carried its own line numbers. */
data class OutputSection(
    val title: String? = null,
    val text: String,
    val language: String? = null,
    val numbered: List<NumberedLine>? = null,
)

// `[OBS | tool=code_run | target=… | status=ok]`: the card's own row already says all of it.
private val ENVELOPE_LINE = Regex("""^\[[A-Z]+ \| tool=.*]$""")
private val SECTION_TITLE = Regex("""^={3} (\S.*?)(?: ={3})?$""")
private val NUMBERED_LINE = Regex("""^\s*(\d{1,7})(?:: |:$|\t|→)(.*)$""")
private const val MIN_NUMBERED_LINES = 3

/**
 * Splits what a program printed into the parts its author meant: `=== file ===` headings become titled sections and
 * `12: code` listings become numbered, highlighted code. Text that follows neither habit comes back as it was.
 */
fun outputSections(raw: String): List<OutputSection> {
    val lines = raw.replace("\r\n", "\n").split('\n').toMutableList()
    if (lines.size > 1 && ENVELOPE_LINE.matches(lines.first().trim())) lines.removeAt(0)
    val out = ArrayList<OutputSection>()
    var title: String? = null
    val body = ArrayList<String>()
    fun flush() {
        val text = body.dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        body.clear()
        if (text.isNotEmpty()) out += sectionsOf(title, text) else title?.let { out += OutputSection(it, "") }
    }
    for (line in lines) {
        val heading = SECTION_TITLE.matchEntire(line.trimEnd())
        if (heading == null) { body += line; continue }
        flush()
        title = heading.groupValues[1]
    }
    flush()
    return out
}

private fun sectionsOf(title: String?, lines: List<String>): List<OutputSection> {
    val language = title?.let { ToolPresenters.language(of = it) }
    val listing = ArrayList<NumberedLine>()
    for (line in lines) {
        val match = NUMBERED_LINE.matchEntire(line) ?: break
        val number = match.groupValues[1].toInt()
        if (listing.isNotEmpty() && number <= listing.last().number) break
        listing += NumberedLine(number, match.groupValues[2])
    }
    if (listing.size < MIN_NUMBERED_LINES) return listOf(OutputSection(title, lines.joinToString("\n"), language))
    val code = OutputSection(title, listing.joinToString("\n") { it.text }, language, listing)
    val rest = lines.drop(listing.size).dropWhile { it.isBlank() }
    return if (rest.isEmpty()) listOf(code) else listOf(code, OutputSection(null, rest.joinToString("\n")))
}
