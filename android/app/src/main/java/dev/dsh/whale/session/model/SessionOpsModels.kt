package dev.dsh.whale.session.model

import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import kotlinx.serialization.json.JsonObject

data class FileReferenceItem(val path: String, val isDirectory: Boolean) {
    val label: String get() = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }

    companion object {
        fun parseList(payload: JsonObject): List<FileReferenceItem>? {
            val arr = payload.array("items") ?: return null
            return arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val path = obj.string("path")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                FileReferenceItem(path, obj.string("kind") == "directory")
            }
        }
    }
}

/** Pure Kotlin mirror of @deepseek-ai/dsh-file-reference/grammar. */
object MentionGrammar {
    data class ActiveToken(val prefix: String, val query: String, val quoted: Boolean, val start: Int, val end: Int)

    private val quotedRegex = Regex("(?:^|\\s)(@\"([^\"]*))$")
    private val plainRegex = Regex("(?:^|\\s)(@([^\\s]*))$")

    fun detect(text: String, caret: Int): ActiveToken? {
        val c = caret.coerceIn(0, text.length)
        val before = text.substring(0, c)
        val qm = quotedRegex.find(before)
        if (qm != null) {
            val prefix = qm.groupValues[1]
            return ActiveToken(prefix, qm.groupValues[2], quoted = true, start = c - prefix.length, end = c)
        }
        val pm = plainRegex.find(before) ?: return null
        val prefix = pm.groupValues[1]
        return ActiveToken(prefix, pm.groupValues[2], quoted = false, start = c - prefix.length, end = c)
    }

    /** Format like formatFileMention; openDirectoryQuote keeps a quoted folder open for further drilling. */
    fun formatMention(path: String, isDirectory: Boolean, preserveQuote: Boolean = false, openDirectoryQuote: Boolean = false): String? {
        val normalized = if (isDirectory) path.trimEnd('/') + "/" else path
        if (normalized.any { it.code < 32 || it.code in 127..159 || it == '"' }) return null
        val quoted = preserveQuote || normalized.any { it.isWhitespace() }
        if (!quoted) return "@$normalized"
        if (isDirectory && openDirectoryQuote) return "@\"$normalized"
        return "@\"$normalized\""
    }

    fun drillText(candidatePath: String, active: ActiveToken): String? =
        formatMention(candidatePath, isDirectory = true, preserveQuote = active.quoted, openDirectoryQuote = true)

    fun finalMentionText(candidatePath: String, isDirectory: Boolean, active: ActiveToken, cwd: String?): String? {
        val absolute = absolutePath(candidatePath, cwd)
        return formatMention(absolute, isDirectory, preserveQuote = active.quoted, openDirectoryQuote = false)
    }

    fun absolutePath(path: String, cwd: String?): String {
        val clean = path.trim().removePrefix("./")
        if (clean.startsWith("/") || clean.startsWith("~") || WINDOWS_DRIVE.containsMatchIn(clean)) return clean
        val base = cwd?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return clean
        return "$base/$clean"
    }

    /** Replaces [token] in [text]; returns new text and the caret offset right after [replacement]. */
    fun replaceToken(text: String, token: ActiveToken, replacement: String): Pair<String, Int> {
        val start = token.start.coerceIn(0, text.length)
        val end = token.end.coerceIn(start, text.length)
        val next = text.substring(0, start) + replacement + text.substring(end)
        return next to (start + replacement.length)
    }

    /** Replaces token with [mention] plus exactly one separating space (never doubling an existing space). */
    fun replaceTokenAddingSpace(text: String, token: ActiveToken, mention: String): Pair<String, Int> {
        val start = token.start.coerceIn(0, text.length)
        val end = token.end.coerceIn(start, text.length)
        val alreadySpace = end < text.length && text[end].isWhitespace()
        val inserted = if (alreadySpace) mention else "$mention "
        val next = text.substring(0, start) + inserted + text.substring(end)
        val caret = start + mention.length + 1
        return next to caret.coerceIn(0, next.length)
    }

    private val WINDOWS_DRIVE = Regex("^[A-Za-z]:/")
}

data class QueueItem(val itemId: String, val placement: String, val text: String, val rpcId: String? = null) {
    companion object {
        fun parseList(payload: JsonObject): List<QueueItem> = payload.array("items").orEmpty().mapNotNull { el ->
            val obj = el as? JsonObject ?: return@mapNotNull null
            // Non-user next-step context (e.g. job completion) is not an editable prompt.
            if (obj.string("placement") == "context") return@mapNotNull null
            val id = obj.string("itemId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            QueueItem(
                itemId = id,
                placement = obj.string("placement") ?: "queued",
                text = obj.string("text") ?: "",
                rpcId = obj.string("rpcId")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class SearchHighlight(val start: Int, val end: Int)

data class GlobalSearchMatch(
    val sessionId: String,
    val title: String?,
    val field: String,
    val snippet: String,
    val highlights: List<SearchHighlight> = emptyList(),
)

data class GlobalSearchPage(
    val items: List<GlobalSearchMatch>,
    val hasMore: Boolean,
    val available: Boolean,
    val complete: Boolean,
    val nextCursor: String?,
) {
    companion object {
        fun parse(payload: JsonObject): GlobalSearchPage? {
            val arr = payload.array("items") ?: return null
            val items = arr.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val sid = obj.string("sessionId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                val spans = obj.array("highlights").orEmpty().mapNotNull { spanEl ->
                    val s = (spanEl as? JsonObject)?.int("start")
                    val e = (spanEl as? JsonObject)?.int("end")
                    if (s != null && e != null && s >= 0 && e >= s) SearchHighlight(s, e) else null
                }
                GlobalSearchMatch(sid, obj.string("title"), obj.string("field") ?: "title", obj.string("snippet") ?: "", spans)
            }
            return GlobalSearchPage(items, payload.bool("hasMore") == true, payload.bool("available") == true, payload.bool("complete") == true, payload.string("nextCursor")?.takeIf { it.isNotEmpty() })
        }
    }
}

data class GlobalSearchState(
    val query: String = "",
    val items: List<GlobalSearchMatch> = emptyList(),
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val hasMore: Boolean = false,
    val nextCursor: String? = null,
    val available: Boolean = true,
    val complete: Boolean = false,
    val searched: Boolean = false,
    val error: String? = null,
)

/** Short plain-text preview for collapsed subagent closing notices: never renders full Markdown while folded. */
object SubagentClosingPreview {
    const val MAX_PREVIEW_CHARS = 160

    /** Extracts the closing message body from a subagent-settled notice, aligned with iOS ThreadReference. */
    fun closingMessage(markdown: String): String {
        val lines = markdown.split('\n')
        for ((index, line) in lines.withIndex()) {
            val trimmed = line.trim()
            val lower = trimmed.lowercase()
            if (lower == "its closing message:" || (trimmed.length <= 40 && lower.endsWith("closing message:"))) {
                val rest = lines.drop(index + 1).joinToString("\n").trim()
                if (rest.isNotEmpty()) return rest
            }
        }
        return markdown.trim()
    }

    fun of(markdown: String, maxChars: Int = MAX_PREVIEW_CHARS): String {
        val text = closingMessage(markdown)
            .replace(Regex("```[A-Za-z0-9_+-]*\\n?"), " ")
            .replace(Regex("!\\[([^]]*)\\]\\([^)]*\\)"), "$" + "1")
            .replace(Regex("\\[([^]]+)\\]\\([^)]*\\)"), "$" + "1")
            .replace(Regex("(?m)^\\s{0,3}#{1,6}\\s+"), "")
            .replace(Regex("(?m)^\\s*>+\\s*"), "")
            .replace(Regex("(?m)^\\s*(?:[-*+] |\\d+\\. )"), "")
            .replace(Regex("[*_`~]{1,3}"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (text.length <= maxChars) return text
        return text.take((maxChars - 1).coerceAtLeast(1)).trimEnd() + "…"
    }
}
