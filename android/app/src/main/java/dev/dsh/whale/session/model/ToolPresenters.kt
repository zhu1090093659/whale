package dev.dsh.whale.session.model

import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class ToolKind(val label: String) {
    COMMAND(SessionStrings.TOOL_LABEL_COMMAND),
    CODE(SessionStrings.TOOL_LABEL_CODE),
    READ(SessionStrings.TOOL_LABEL_READ),
    READ_IMAGE(SessionStrings.TOOL_LABEL_READ_IMAGE),
    EDIT(SessionStrings.TOOL_LABEL_EDIT),
    WRITE(SessionStrings.TOOL_LABEL_WRITE),
    SEARCH(SessionStrings.TOOL_LABEL_SEARCH),
    FIND_FILES(SessionStrings.TOOL_LABEL_FIND_FILES),
    WEB_SEARCH(SessionStrings.TOOL_LABEL_WEB_SEARCH),
    QUESTION(SessionStrings.TOOL_LABEL_QUESTION),
    TODOS(SessionStrings.TOOL_LABEL_TODOS),
    SKILL(SessionStrings.TOOL_LABEL_SKILL),
    SUBAGENT(SessionStrings.TOOL_LABEL_SUBAGENT),
    IMAGE(SessionStrings.TOOL_LABEL_IMAGE),
    JOB_OUTPUT(SessionStrings.TOOL_LABEL_JOB_OUTPUT),
    JOB_LIST(SessionStrings.TOOL_LABEL_JOB_LIST),
    OTHER(SessionStrings.TOOL_LABEL_OTHER);

    companion object {
        fun of(toolName: String): ToolKind = when (toolName) {
            "bash", "win_bash", "bash_persistent", "pwsh", "pwsh_persistent" -> COMMAND
            "run_code", "code_run" -> CODE
            "read" -> READ
            "read_image" -> READ_IMAGE
            "edit", "apply_patch", "str_replace_editor" -> EDIT
            "write" -> WRITE
            "grep" -> SEARCH
            "glob" -> FIND_FILES
            "web_search", "advanced_search", "multi_search", "research" -> WEB_SEARCH
            "ask_user_question" -> QUESTION
            "todo_write" -> TODOS
            "skill" -> SKILL
            "subagent" -> SUBAGENT
            "codex_image_generate", "antigravity_image_generate" -> IMAGE
            "job_output" -> JOB_OUTPUT
            "job_list" -> JOB_LIST
            else -> OTHER
        }
    }
}

data class NumberedLine(val number: Int, val text: String)
data class DiffHunk(val path: String, val oldText: String? = null, val newText: String? = null)
data class LinkItem(val url: String, val title: String, val snippet: String? = null)
data class MatchLine(val lineNumber: Int? = null, val text: String)
data class MatchGroup(val path: String, val matches: List<MatchLine>)
data class KeyValue(val key: String, val value: String)
data class ImageRef(
    val path: String,
    val mediaType: String? = null,
    val bytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
)
data class ToolCallLine(val kind: ToolKind, val detail: String)

sealed interface ToolBlock {
    data class Text(val text: String) : ToolBlock
    data class Code(val language: String?, val text: String, val lines: List<NumberedLine>? = null) : ToolBlock
    data class Diff(val hunks: List<DiffHunk>) : ToolBlock
    data class Items(val title: String?, val items: List<String>) : ToolBlock
    data class Links(val links: List<LinkItem>) : ToolBlock
    data class Matches(val groups: List<MatchGroup>) : ToolBlock
    data class KeyValues(val items: List<KeyValue>) : ToolBlock
    data class Image(val image: ImageRef) : ToolBlock
    data class Calls(val calls: List<ToolCallLine>) : ToolBlock
}

data class ToolCard(
    val name: String,
    val summary: String,
    val notes: List<String> = emptyList(),
    val blocks: List<ToolBlock> = emptyList(),
    val status: Status = Status.OK,
    val filePath: String? = null,
) {
    enum class Status { RUNNING, OK, FAILED }

    val kind: ToolKind get() = ToolKind.of(name)
    val title: String get() = if (kind == ToolKind.OTHER) name else kind.label
}

object ToolCardCodec {
    fun toJson(card: ToolCard): JsonObject = buildJsonObject {
        put("name", card.name)
        put("summary", card.summary)
        card.filePath?.let { put("filePath", it) }
        put("notes", JsonArray(card.notes.map { JsonPrimitive(it) }))
        put("status", card.status.name.lowercase())
        put("blocks", JsonArray(card.blocks.map { blockJson(it) }))
    }

    fun fromJson(obj: JsonObject): ToolCard? {
        val name = obj.string("name") ?: return null
        val status = when (obj.string("status")) {
            "running" -> ToolCard.Status.RUNNING
            "failed" -> ToolCard.Status.FAILED
            else -> ToolCard.Status.OK
        }
        val blocks = obj.array("blocks")?.mapNotNull { (it as? JsonObject)?.let(::blockFromJson) } ?: emptyList()
        val notes = obj.array("notes")?.mapNotNull { it.stringOrNull } ?: emptyList()
        return ToolCard(name, obj.string("summary") ?: "", notes, blocks, status, obj.string("filePath"))
    }

    private fun blockJson(block: ToolBlock): JsonObject = when (block) {
        is ToolBlock.Text -> buildJsonObject { put("type", "text"); put("text", block.text) }
        is ToolBlock.Code -> buildJsonObject {
            put("type", "code")
            block.language?.let { put("language", it) }
            put("text", block.text)
            block.lines?.let { lines ->
                put("lines", JsonArray(lines.map { l -> buildJsonObject { put("number", l.number); put("text", l.text) } }))
            }
        }
        is ToolBlock.Diff -> buildJsonObject {
            put("type", "diff")
            put("hunks", JsonArray(block.hunks.map { h ->
                buildJsonObject {
                    put("path", h.path)
                    h.oldText?.let { put("oldText", it) }
                    h.newText?.let { put("newText", it) }
                }
            }))
        }
        is ToolBlock.Items -> buildJsonObject {
            put("type", "items")
            block.title?.let { put("title", it) }
            put("items", JsonArray(block.items.map { JsonPrimitive(it) }))
        }
        is ToolBlock.Links -> buildJsonObject {
            put("type", "links")
            put("links", JsonArray(block.links.map { l ->
                buildJsonObject {
                    put("url", l.url)
                    put("title", l.title)
                    l.snippet?.let { put("snippet", it) }
                }
            }))
        }
        is ToolBlock.Matches -> buildJsonObject {
            put("type", "matches")
            put("groups", JsonArray(block.groups.map { g ->
                buildJsonObject {
                    put("path", g.path)
                    put("matches", JsonArray(g.matches.map { m ->
                        buildJsonObject {
                            m.lineNumber?.let { put("lineNumber", it) }
                            put("text", m.text)
                        }
                    }))
                }
            }))
        }
        is ToolBlock.KeyValues -> buildJsonObject {
            put("type", "keyValues")
            put("items", JsonArray(block.items.map { kv -> buildJsonObject { put("key", kv.key); put("value", kv.value) } }))
        }
        is ToolBlock.Image -> buildJsonObject {
            put("type", "image")
            put("image", buildJsonObject {
                put("path", block.image.path)
                block.image.mediaType?.let { put("mediaType", it) }
                block.image.bytes?.let { put("bytes", it) }
                block.image.width?.let { put("width", it) }
                block.image.height?.let { put("height", it) }
            })
        }
        is ToolBlock.Calls -> buildJsonObject {
            put("type", "calls")
            put("calls", JsonArray(block.calls.map { c -> buildJsonObject { put("kind", c.kind.name); put("detail", c.detail) } }))
        }
    }

    private fun blockFromJson(obj: JsonObject): ToolBlock? = when (obj.string("type")) {
        "text" -> ToolBlock.Text(obj.string("text") ?: "")
        "code" -> ToolBlock.Code(
            language = obj.string("language"),
            text = obj.string("text") ?: "",
            lines = obj.array("lines")?.mapNotNull { row ->
                (row as? JsonObject)?.let { r -> val n = r.int("number") ?: return@mapNotNull null; NumberedLine(n, r.string("text") ?: "") }
            },
        )
        "diff" -> ToolBlock.Diff(
            obj.array("hunks")?.mapNotNull { row ->
                (row as? JsonObject)?.let { r -> val p = r.string("path") ?: return@mapNotNull null; DiffHunk(p, r.string("oldText"), r.string("newText")) }
            }.orEmpty(),
        )
        "items" -> ToolBlock.Items(obj.string("title"), obj.array("items")?.mapNotNull { it.stringOrNull }.orEmpty())
        "links" -> ToolBlock.Links(
            obj.array("links")?.mapNotNull { row ->
                (row as? JsonObject)?.let { r -> val u = r.string("url") ?: return@mapNotNull null; LinkItem(u, r.string("title") ?: u, r.string("snippet")) }
            }.orEmpty(),
        )
        "matches" -> ToolBlock.Matches(
            obj.array("groups")?.mapNotNull { row ->
                (row as? JsonObject)?.let { r ->
                    val p = r.string("path") ?: return@mapNotNull null
                    val ms = r.array("matches")?.mapNotNull { m ->
                        (m as? JsonObject)?.let { mm -> MatchLine(mm.int("lineNumber"), mm.string("text") ?: "") }
                    }.orEmpty()
                    MatchGroup(p, ms)
                }
            }.orEmpty(),
        )
        "keyValues" -> ToolBlock.KeyValues(
            obj.array("items")?.mapNotNull { row ->
                (row as? JsonObject)?.let { r -> val k = r.string("key") ?: return@mapNotNull null; KeyValue(k, r.string("value") ?: "") }
            }.orEmpty(),
        )
        "image" -> obj.obj("image")?.let { im ->
            val p = im.string("path") ?: return null
            ToolBlock.Image(ImageRef(p, im.string("mediaType"), im["bytes"].longOrNull, im.int("width"), im.int("height")))
        }
        "calls" -> ToolBlock.Calls(
            obj.array("calls")?.mapNotNull { row ->
                (row as? JsonObject)?.let { r ->
                    val kindName = r.string("kind") ?: return@mapNotNull null
                    val kind = ToolKind.entries.firstOrNull { it.name == kindName } ?: ToolKind.OTHER
                    ToolCallLine(kind, r.string("detail") ?: "")
                }
            }.orEmpty(),
        )
        else -> null
    }
}

data class ToolCallInput(
    val name: String,
    val arguments: String,
    val result: String = "",
    val isError: Boolean = false,
    val hasResult: Boolean = false,
    val meta: JsonObject? = null,
    private val predecodedArgs: JsonElement? = null,
) {
    val args: JsonObject?
        get() {
            (predecodedArgs as? JsonObject)?.let { return it }
            if (arguments.isEmpty()) return null
            return runCatching { WireJson.parseToJsonElement(arguments) as? JsonObject }.getOrNull()
        }

    companion object {
        fun withPredecoded(
            name: String,
            arguments: String,
            predecodedArgs: JsonElement?,
            result: String = "",
            isError: Boolean = false,
            hasResult: Boolean = false,
            meta: JsonObject? = null,
        ): ToolCallInput = ToolCallInput(name, arguments, result, isError, hasResult, meta, predecodedArgs)
    }
}

object ToolPresenters {
    private val registryNames = listOf(
        "bash", "win_bash", "bash_persistent", "pwsh", "pwsh_persistent", "run_code", "code_run",
        "read", "read_image", "edit", "apply_patch", "write", "str_replace_editor",
        "grep", "glob", "web_search", "advanced_search", "multi_search", "research",
        "ask_user_question", "todo_write", "skill", "subagent",
        "codex_image_generate", "antigravity_image_generate",
    )

    val covered: List<String> get() = registryNames.sorted()

    fun card(input: ToolCallInput): ToolCard {
        val base = when (input.name) {
            "bash", "win_bash", "bash_persistent", "pwsh", "pwsh_persistent", "run_code", "code_run" -> shell(input)
            "read" -> read(input)
            "read_image" -> readImage(input)
            "edit", "apply_patch" -> edit(input)
            "write" -> write(input)
            "str_replace_editor" -> editor(input)
            "grep" -> grep(input)
            "glob" -> glob(input)
            "web_search", "advanced_search", "multi_search", "research" -> search(input)
            "ask_user_question" -> askUser(input)
            "todo_write" -> todos(input)
            "skill" -> skill(input)
            "subagent" -> subagent(input)
            "codex_image_generate", "antigravity_image_generate" -> imageGeneration(input)
            else -> generic(input)
        }
        val path = when (base.kind) {
            ToolKind.READ, ToolKind.EDIT, ToolKind.WRITE -> if (base.blocks.any { it is ToolBlock.Diff }) null else {
                input.meta?.string("path") ?: input.args?.let { it.string("file_path") ?: it.string("path") }
                    ?: if (base.kind == ToolKind.READ) envelope(input.result)?.path else null
            }
            else -> null
        }
        return base.copy(
            filePath = path,
            status = if (input.isError) ToolCard.Status.FAILED else if (input.hasResult) ToolCard.Status.OK else ToolCard.Status.RUNNING,
        )
    }

    private const val INNER_CALL_LIMIT = 12

    private fun shell(input: ToolCallInput): ToolCard {
        val args = input.args
        val command = args?.string("command") ?: args?.string("code") ?: args?.string("script") ?: ""
        val description = args?.string("description") ?: ""
        val program = input.name == "run_code" || input.name == "code_run"
        val calls = if (program) innerCalls(command) else emptyList()
        val language = when {
            program -> "typescript"
            input.name.startsWith("pwsh") -> "powershell"
            else -> "bash"
        }
        val blocks = ArrayList<ToolBlock>()
        if (program) {
            if (calls.isNotEmpty()) blocks.add(ToolBlock.Calls(calls))
        } else if (command.isNotEmpty()) {
            blocks.add(ToolBlock.Code(language, trimTrailingNewlines(command)))
        }
        if (input.result.isNotEmpty()) {
            val result = trimTrailingNewlines(input.result)
            blocks.add(if (program) ToolBlock.Text(result) else ToolBlock.Code(null, result))
        }
        val summary = when {
            description.isNotEmpty() -> description
            program && calls.isNotEmpty() -> calls.take(3).joinToString(" · ") { it.kind.label } +
                if (calls.size > 3) " +${calls.size - 3}" else ""
            program -> "Runs code"
            else -> firstLine(command)
        }
        return ToolCard(input.name, summary, exitNote(input.result), blocks)
    }

    internal fun innerCalls(code: String): List<ToolCallLine> {
        if (code.isEmpty()) return emptyList()
        val bytes = code.toByteArray(Charsets.UTF_8)
        val calls = ArrayList<ToolCallLine>()
        var index = 0
        val count = bytes.size
        while (index < count && calls.size < INNER_CALL_LIMIT) {
            val b = bytes[index].toInt() and 0xff
            if (b == 0x22 || b == 0x27 || b == 0x60 || b == 0x2F) {
                val skip = SourceScan.skipLiteral(bytes, index, count)
                if (skip != null) {
                    index = skip
                    continue
                }
            }
            if (b == 0x74) {
                val call = SourceScan.toolCall(bytes, index, count)
                if (call != null) {
                    val kind = ToolKind.of(call.name)
                    calls.add(ToolCallLine(kind, callDetail(call.name, kind, bytes, call.argStart, call.argEnd)))
                    index = call.end
                    continue
                }
            }
            index += 1
        }
        return calls
    }

    private fun callDetail(name: String, kind: ToolKind, bytes: ByteArray, start: Int, end: Int): String {
        fun str(key: String): String? = SourceScan.stringProperty(key, bytes, start, end)
            ?.trim()?.takeIf { it.isNotEmpty() }?.let { firstLine(it, 200) }

        str("description")?.let { return it }
        val subject: String? = when (kind) {
            ToolKind.COMMAND -> str("command")
            ToolKind.READ, ToolKind.READ_IMAGE, ToolKind.EDIT, ToolKind.WRITE -> str("file_path") ?: str("path")
            ToolKind.SEARCH, ToolKind.FIND_FILES -> str("pattern")
            ToolKind.WEB_SEARCH -> str("query") ?: SourceScan.firstArrayString("queries", bytes, start, end)?.let { firstLine(it, 200) }
            ToolKind.SUBAGENT -> str("agent_id")
            ToolKind.JOB_OUTPUT -> str("job_id")
            ToolKind.TODOS -> SourceScan.arrayCount("todos", bytes, start, end)?.let { "${it} items" }
            ToolKind.SKILL -> str("name")
            ToolKind.OTHER -> name
            else -> null
        }
        return subject ?: kind.label
    }

    private fun read(input: ToolCallInput): ToolCard {
        val path = input.meta?.string("path") ?: input.args?.string("file_path") ?: envelope(input.result)?.path.orEmpty()
        val language = language(of = path)
        val linesElement = input.meta?.array("lines")
        if (linesElement != null) {
            val numbered = linesElement.mapNotNull { row ->
                (row as? JsonObject)?.let { val n = it.int("number") ?: return@mapNotNull null; NumberedLine(n, it.string("text") ?: "") }
            }
            val total = input.meta?.int("totalLines")
            val notes = ArrayList<String>()
            notes.add("${numbered.size} lines")
            if (total != null && total != numbered.size) notes.add("of $total")
            return ToolCard(
                input.name, shortPath(path), notes,
                listOf(ToolBlock.Code(language, numbered.joinToString("\n") { it.text }, numbered)),
            )
        }
        val content = envelope(input.result)?.content ?: input.result
        return ToolCard(
            input.name, shortPath(if (path.isEmpty()) firstLine(content) else path),
            blocks = if (content.isEmpty()) emptyList() else listOf(ToolBlock.Code(language, trimTrailingNewlines(content))),
        )
    }

    private fun readImage(input: ToolCallInput): ToolCard {
        val path = input.meta?.string("path") ?: input.args?.string("file_path") ?: envelope(input.result)?.path.orEmpty()
        val ref = ImageRef(
            path = path,
            mediaType = input.meta?.string("mediaType") ?: envelope(input.result)?.type,
            bytes = input.meta?.int("bytes")?.toLong() ?: input.meta?.int("size")?.toLong(),
            width = input.meta?.int("width"),
            height = input.meta?.int("height"),
        )
        val notes = ArrayList<String>()
        if (ref.width != null && ref.height != null) notes.add("${ref.width}x${ref.height}")
        ref.bytes?.let { notes.add(byteCount(it)) }
        return ToolCard(input.name, shortPath(path), notes, if (path.isEmpty()) textBlocks(input.result) else listOf(ToolBlock.Image(ref)))
    }

    private fun edit(input: ToolCallInput): ToolCard {
        val path = input.meta?.string("path") ?: input.args?.string("file_path").orEmpty()
        val hunks = diffHunks(input.meta)
        if (hunks.isNotEmpty()) {
            return ToolCard(
                input.name, shortPath(if (path.isEmpty()) hunks.first().path else path),
                listOf("${hunks.size} hunk" + if (hunks.size == 1) "" else "s"),
                listOf(ToolBlock.Diff(hunks)),
            )
        }
        return ToolCard(input.name, shortPath(path), blocks = textBlocks(input.result))
    }

    private fun write(input: ToolCallInput): ToolCard {
        val metaPath = input.meta?.string("path")
        val operation = input.meta?.string("operation")
        val hunks = diffHunks(input.meta)
        if (hunks.isNotEmpty()) {
            val path = metaPath ?: input.args?.string("file_path") ?: ""
            return ToolCard(
                input.name, shortPath(if (path.isEmpty()) hunks.first().path else path),
                listOf(operation ?: ("${hunks.size} hunk" + if (hunks.size == 1) "" else "s")),
                listOf(ToolBlock.Diff(hunks)),
            )
        }
        val args = input.args
        val path = metaPath ?: args?.string("file_path") ?: ""
        val content = args?.string("content")
        if (operation == "create" && content != null && path.isNotBlank()) {
            return ToolCard(input.name, shortPath(path), listOf(operation), listOf(ToolBlock.Diff(listOf(DiffHunk(path, null, content)))))
        }
        val size = content?.length ?: 0
        val notes = when {
            operation != null -> listOf(operation)
            size > 0 -> listOf("${size} chars")
            else -> emptyList()
        }
        return ToolCard(input.name, shortPath(path), notes, textBlocks(input.result))
    }

    private fun editor(input: ToolCallInput): ToolCard {
        val args = input.args
        val command = args?.string("command") ?: ""
        val path = args?.string("file_path") ?: args?.string("path") ?: ""
        return ToolCard(input.name, listOf(command, shortPath(path)).filter { it.isNotEmpty() }.joinToString(" "), blocks = textBlocks(input.result))
    }

    private fun grep(input: ToolCallInput): ToolCard {
        val pattern = input.args?.string("pattern") ?: ""
        val groups = matchGroups(input.meta)
        if (groups.isNotEmpty()) {
            val hits = groups.sumOf { it.matches.size }
            return ToolCard(
                input.name, pattern,
                listOf("${hits} match" + if (hits == 1) "" else "es", "${groups.size} file" + if (groups.size == 1) "" else "s"),
                listOf(ToolBlock.Matches(groups)),
            )
        }
        return ToolCard(input.name, pattern, blocks = textBlocks(input.result))
    }

    private fun glob(input: ToolCallInput): ToolCard {
        val args = input.args
        val pattern = args?.string("pattern") ?: ""
        val scope = args?.string("path") ?: ""
        val paths = input.meta?.array("paths")?.mapNotNull { it.stringOrNull } ?: emptyList()
        if (paths.isNotEmpty()) {
            return ToolCard(
                input.name, listOf(pattern, shortPath(scope)).filter { it.isNotEmpty() }.joinToString(" in "),
                listOf("${paths.size} paths"), listOf(ToolBlock.Items(null, paths)),
            )
        }
        return ToolCard(input.name, pattern, blocks = textBlocks(input.result))
    }

    private fun search(input: ToolCallInput): ToolCard {
        val args = input.args
        val query = args?.string("query")
            ?: args?.array("queries")?.mapNotNull { it.stringOrNull }?.joinToString(" · ")
            ?: ""
        val sources = input.meta?.array("sources") ?: emptyList()
        val links = sources.mapNotNull { row ->
            (row as? JsonObject)?.let { source ->
                val url = source.string("url")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                LinkItem(url, source.string("title") ?: url, source.string("snippet"))
            }
        }
        if (links.isNotEmpty()) {
            return ToolCard(input.name, firstLine(query), listOf("${links.size} sources"), listOf(ToolBlock.Links(links)))
        }
        return ToolCard(input.name, firstLine(query), blocks = textBlocks(input.result))
    }

    private data class ParsedAnswer(val selected: List<String>, val custom: String?)

    private fun askUser(input: ToolCallInput): ToolCard {
        val questions = input.args?.array("questions") ?: emptyList()
        val answers = answersByID(input.result)
        val pairs = ArrayList<KeyValue>()
        val optionBlocks = ArrayList<ToolBlock>()
        for (q in questions) {
            val question = q as? JsonObject ?: continue
            val id = question.string("id") ?: ""
            val answer = answers[id]
            val header = question.string("header")
            val body = question.string("question") ?: id
            val multiSelect = question.bool("multiSelect") ?: false
            pairs.add(KeyValue(if (header != null) "$header: $body" else body, answer?.let { answerText(it, multiSelect) } ?: ""))
            val labels = question.array("options")?.mapNotNull { (it as? JsonObject)?.string("label") } ?: emptyList()
            if (labels.isEmpty()) continue
            val marked = if (answer != null) markedLabels(answer, multiSelect) else emptySet()
            optionBlocks.add(ToolBlock.Items(if (questions.size == 1) null else (header ?: body), labels.map { if (it in marked) "[x] $it" else it }))
        }
        val blocks = if (pairs.isEmpty()) textBlocks(input.result) else listOf(ToolBlock.KeyValues(pairs)) + optionBlocks
        return ToolCard(input.name, if (questions.size == 1) "1 question" else "${questions.size} questions", blocks = blocks)
    }

    private fun todos(input: ToolCallInput): ToolCard {
        val todos = input.args?.array("todos") ?: emptyList()
        val items = todos.map { row ->
            val obj = row as? JsonObject
            val mark = if (obj?.string("status") == "completed") "[x]" else "[ ]"
            "$mark ${obj?.string("content") ?: ""}"
        }
        return ToolCard(input.name, "${items.size} items", blocks = if (items.isEmpty()) textBlocks(input.result) else listOf(ToolBlock.Items(null, items)))
    }

    private fun skill(input: ToolCallInput): ToolCard {
        val name = input.args?.string("name") ?: ""
        val content = envelope(input.result)?.content ?: input.result
        return ToolCard(input.name, name, blocks = if (content.isEmpty()) emptyList() else listOf(ToolBlock.Code("markdown", trimTrailingNewlines(content))))
    }

    private fun subagent(input: ToolCallInput): ToolCard {
        val args = input.args
        val description = args?.string("description") ?: ""
        val prompt = args?.string("prompt") ?: ""
        return ToolCard(input.name, if (description.isEmpty()) firstLine(prompt) else description, blocks = if (input.result.isEmpty()) emptyList() else listOf(ToolBlock.Text(trimTrailingNewlines(input.result))))
    }

    private fun imageGeneration(input: ToolCallInput): ToolCard {
        val prompt = input.args?.string("prompt") ?: ""
        val path = firstPath(inText = input.result)
        val blocks = ArrayList<ToolBlock>()
        if (path != null) blocks.add(ToolBlock.Image(ImageRef(path)))
        if (input.result.isNotEmpty()) blocks.add(ToolBlock.Text(trimTrailingNewlines(input.result)))
        return ToolCard(input.name, firstLine(prompt), blocks = blocks)
    }

    private fun generic(input: ToolCallInput): ToolCard =
        ToolCard(input.name, argumentSummary(input.args), blocks = textBlocks(input.result))

    private val summaryKeys = listOf("file_path", "path", "command", "pattern", "query", "url", "name", "description", "prompt", "text", "id", "code")

    private fun argumentSummary(args: JsonObject?): String {
        args ?: return ""
        for (key in summaryKeys) {
            val v = args.string(key)
            if (!v.isNullOrEmpty()) return firstLine(v)
        }
        val keys = args.keys.sorted()
        if (keys.isEmpty()) return ""
        return if (keys.size == 1) keys[0] else "${keys.size} arguments"
    }

    private fun textBlocks(text: String): List<ToolBlock> {
        val trimmed = trimTrailingNewlines(text)
        return if (trimmed.isEmpty()) emptyList() else listOf(ToolBlock.Text(trimmed))
    }

    private fun diffHunks(meta: JsonObject?): List<DiffHunk> =
        meta?.array("diffs")?.mapNotNull { row ->
            (row as? JsonObject)?.let { DiffHunk(it.string("path") ?: return@mapNotNull null, it.string("oldText"), it.string("newText")) }
        }.orEmpty()

    private fun matchGroups(meta: JsonObject?): List<MatchGroup> =
        meta?.array("files")?.mapNotNull { row ->
            (row as? JsonObject)?.let { file ->
                val path = file.string("path") ?: return@mapNotNull null
                val matches = file.array("matches")?.mapNotNull { m ->
                    (m as? JsonObject)?.let { MatchLine(it.int("lineNumber"), it.string("line") ?: "") }
                }.orEmpty()
                MatchGroup(path, matches)
            }
        }.orEmpty()

    private fun answerText(answer: ParsedAnswer, multiSelect: Boolean): String {
        val custom = answer.custom?.takeIf { it.isNotEmpty() }
        return if (multiSelect) (answer.selected + listOfNotNull(custom)).joinToString(", ")
        else custom ?: answer.selected.joinToString(", ")
    }

    private fun markedLabels(answer: ParsedAnswer, multiSelect: Boolean): Set<String> {
        if (!multiSelect && !answer.custom.isNullOrEmpty()) return emptySet()
        return answer.selected.toSet()
    }

    private fun answersByID(result: String): Map<String, ParsedAnswer> {
        if (result.isEmpty()) return emptyMap()
        val payload = runCatching { WireJson.parseToJsonElement(result) as? JsonObject }.getOrNull() ?: return emptyMap()
        val answers = payload.array("answers") ?: return emptyMap()
        val byId = HashMap<String, ParsedAnswer>()
        for (row in answers) {
            val obj = row as? JsonObject ?: continue
            val id = obj.string("id") ?: continue
            byId[id] = ParsedAnswer(obj.array("selected")?.mapNotNull { it.stringOrNull } ?: emptyList(), obj.string("custom"))
        }
        return byId
    }

    private class Envelope(val path: String, val type: String, val content: String)

    private fun envelope(text: String): Envelope? {
        val contentOpenTag = "<content>"
        val contentCloseTag = "</content>"
        val openIdx = text.indexOf(contentOpenTag)
        if (openIdx < 0) return null
        var start = openIdx + contentOpenTag.length
        val closeIdx = text.indexOf(contentCloseTag, start)
        var end = if (closeIdx >= 0) closeIdx else text.length
        if (start < end && isBareLf(text, start)) start += 1
        while (end > start && text[end - 1] == '\n' && (end < 2 || text[end - 2] != '\r')) end -= 1
        fun field(openTag: String, closeTag: String): String {
            val o = text.indexOf(openTag)
            if (o < 0) return ""
            val c = text.indexOf(closeTag, o + openTag.length)
            return if (c < 0) "" else text.substring(o + openTag.length, c)
        }
        return Envelope(field("<path>", "</path>"), field("<type>", "</type>"), text.substring(start, end))
    }

    private fun isBareLf(text: String, index: Int): Boolean =
        index in text.indices && text[index] == '\n' && (index == 0 || text[index - 1] != '\r')

    private fun firstPath(inText: String): String? {
        val envPath = envelope(inText)?.path
        if (!envPath.isNullOrEmpty()) return envPath
        val tokens = inText.split(' ', '\n', '(', ')')
        return tokens.firstOrNull { it.startsWith("/") || it.startsWith("~") }
    }

    internal fun exitNote(result: String): List<String> {
        val idx = result.lastIndexOf("exit code: ")
        if (idx < 0) return emptyList()
        var end = idx + "exit code: ".length
        val start = end
        while (end < result.length && (result[end] == '-' || result[end] in '0'..'9')) end += 1
        val tail = result.substring(start, end)
        return if (tail.isEmpty()) emptyList() else listOf("exit $tail")
    }

    internal fun firstLine(text: String, limit: Int = 120): String {
        val count = text.length
        var start = 0
        var cursor = 0
        var found: String? = null
        while (cursor < count) {
            val at = text.indexOf('\n', cursor)
            if (at < 0) break
            if (isBareLf(text, at)) {
                if (at > start) { found = text.substring(start, at); break }
                start = at + 1
            }
            cursor = at + 1
        }
        val raw = found ?: (if (start < count) text.substring(start) else "")
        val trimmed = raw.trim()
        return if (trimmed.length <= limit) trimmed else trimmed.take(limit) + "…"
    }

    private fun shortPath(path: String): String = if (path.length <= 44) path else "…" + path.takeLast(43)

    private fun byteCount(bytes: Long): String = when {
        bytes >= 1_048_576L -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "${bytes} B"
    }

    private fun trimTrailingNewlines(text: String): String {
        var end = text.length
        while (end > 0 && text[end - 1] == '\n') end -= 1
        return text.substring(0, end)
    }

    internal fun language(of: String): String? {
        val name = of.substringAfterLast('/')
        val dot = name.lastIndexOf('.')
        val ext = if (dot >= 0 && dot + 1 < name.length) name.substring(dot + 1).lowercase() else ""
        return when (ext) {
            "swift" -> "swift"
            "ts", "tsx" -> "typescript"
            "js", "jsx", "mjs", "cjs" -> "javascript"
            "py" -> "python"
            "sh", "bash", "zsh" -> "bash"
            "json" -> "json"
            "yml", "yaml" -> "yaml"
            "toml" -> "toml"
            "md", "markdown" -> "markdown"
            "html", "htm" -> "html"
            "css" -> "css"
            "rs" -> "rust"
            "go" -> "go"
            "kt", "kts" -> "kotlin"
            "java" -> "java"
            else -> null
        }
    }

    private data class FoundCall(val name: String, val argStart: Int, val argEnd: Int, val end: Int)

    private object SourceScan {
        fun isIdentifierByte(b: Int): Boolean =
            b in 0x61..0x7A || b in 0x41..0x5A || b in 0x30..0x39 || b == 0x5F || b == 0x24 || b >= 0x80

        fun isDigitByte(b: Int): Boolean = b in 0x30..0x39
        private fun isWhitespaceByte(b: Int): Boolean = b == 0x20 || b == 0x09 || b == 0x0A || b == 0x0D

        fun skipLiteral(bytes: ByteArray, at: Int, end: Int): Int? {
            val b = bytes[at].toInt() and 0xff
            if (b == 0x22 || b == 0x27 || b == 0x60) {
                var i = at + 1
                while (i < end) {
                    val cur = bytes[i].toInt() and 0xff
                    if (cur == 0x5C) { i += 2; continue }
                    if (cur == b) return i + 1
                    i += 1
                }
                return end
            }
            if (b != 0x2F || at + 1 >= end) return null
            val next = bytes[at + 1].toInt() and 0xff
            if (next == 0x2F) {
                var i = at + 2
                while (i < end && (bytes[i].toInt() and 0xff) != 0x0A) i += 1
                return i
            }
            if (next == 0x2A) {
                var i = at + 2
                while (i + 1 < end) {
                    if ((bytes[i].toInt() and 0xff) == 0x2A && (bytes[i + 1].toInt() and 0xff) == 0x2F) return i + 2
                    i += 1
                }
                return end
            }
            return null
        }

        fun toolCall(bytes: ByteArray, at: Int, end: Int): FoundCall? {
            if (at + 6 >= end) return null
            val prefix = byteArrayOf(0x74, 0x6F, 0x6F, 0x6C, 0x73, 0x2E)
            for (k in prefix.indices) if (bytes[at + k] != prefix[k]) return null
            if (at > 0) {
                val prev = bytes[at - 1].toInt() and 0xff
                if (isIdentifierByte(prev) || prev == 0x2E) return null
            }
            var cursor = at + 6
            val nameStart = cursor
            while (cursor < end && isIdentifierByte(bytes[cursor].toInt() and 0xff)) cursor += 1
            if (cursor == nameStart || isDigitByte(bytes[nameStart].toInt() and 0xff)) return null
            val name = String(bytes, nameStart, cursor - nameStart, Charsets.UTF_8)
            while (cursor < end && isWhitespaceByte(bytes[cursor].toInt() and 0xff)) cursor += 1
            if (cursor >= end || (bytes[cursor].toInt() and 0xff) != 0x28) return null
            val open = cursor
            var depth = 0
            while (cursor < end) {
                val cur = bytes[cursor].toInt() and 0xff
                if (cur == 0x22 || cur == 0x27 || cur == 0x60 || cur == 0x2F) {
                    val skip = skipLiteral(bytes, cursor, end)
                    if (skip != null) { cursor = skip; continue }
                }
                if (cur == 0x28) depth += 1
                else if (cur == 0x29) {
                    depth -= 1
                    if (depth == 0) break
                }
                cursor += 1
            }
            val close = cursor
            return FoundCall(name, open + 1, close, if (close < end) close + 1 else end)
        }

        fun stringProperty(key: String, bytes: ByteArray, start: Int, end: Int): String? {
            val value = propertyValue(key, bytes, start, end) ?: return null
            return stringLiteral(bytes, value, end)
        }

        fun firstArrayString(key: String, bytes: ByteArray, start: Int, end: Int): String? {
            val value = propertyValue(key, bytes, start, end) ?: return null
            if ((bytes[value].toInt() and 0xff) != 0x5B) return null
            var i = value + 1
            while (i < end && isWhitespaceByte(bytes[i].toInt() and 0xff)) i += 1
            return stringLiteral(bytes, i, end)
        }

        fun arrayCount(key: String, bytes: ByteArray, start: Int, end: Int): Int? {
            val value = propertyValue(key, bytes, start, end) ?: return null
            if ((bytes[value].toInt() and 0xff) != 0x5B) return null
            var depth = 0
            var count = 0
            var pending = false
            var i = value
            while (i < end) {
                val b = bytes[i].toInt() and 0xff
                if (b == 0x22 || b == 0x27 || b == 0x60 || b == 0x2F) {
                    val skip = skipLiteral(bytes, i, end)
                    if (skip != null) {
                        if (depth == 1) pending = true
                        i = skip
                        continue
                    }
                }
                when (b) {
                    0x5B, 0x7B, 0x28 -> {
                        if (depth == 1) pending = true
                        depth += 1
                    }
                    0x5D, 0x7D, 0x29 -> {
                        depth -= 1
                        if (depth == 0) return count + if (pending) 1 else 0
                    }
                    0x2C -> if (depth == 1 && pending) { count += 1; pending = false }
                    else -> if (depth == 1 && !isWhitespaceByte(b)) pending = true
                }
                i += 1
            }
            return null
        }

        private fun matchesKey(key: String, bytes: ByteArray, start: Int, length: Int): Boolean {
            val target = key.toByteArray(Charsets.UTF_8)
            if (length != target.size || start < 0 || start + length > bytes.size) return false
            for (k in target.indices) if (bytes[start + k] != target[k]) return false
            return true
        }

        private fun propertyValue(key: String, bytes: ByteArray, start: Int, end: Int): Int? {
            var depth = 0
            var i = start
            while (i < end) {
                val b = bytes[i].toInt() and 0xff
                if (b == 0x22 || b == 0x27 || b == 0x60 || b == 0x2F) {
                    val skip = skipLiteral(bytes, i, end)
                    if (skip != null) {
                        if (depth == 1 && b != 0x2F && skip - i >= 2 &&
                            matchesKey(key, bytes, i + 1, skip - i - 2)
                        ) {
                            valueStart(skip, bytes, end)?.let { return it }
                        }
                        i = skip
                        continue
                    }
                }
                when (b) {
                    0x7B, 0x5B, 0x28 -> depth += 1
                    0x7D, 0x5D, 0x29 -> depth -= 1
                    else -> if (depth == 1 && isIdentifierByte(b) && (i == start || !isIdentifierByte(bytes[i - 1].toInt() and 0xff))) {
                        var j = i
                        while (j < end && isIdentifierByte(bytes[j].toInt() and 0xff)) j += 1
                        if (matchesKey(key, bytes, i, j - i)) {
                            valueStart(j, bytes, end)?.let { return it }
                        }
                        i = j
                        continue
                    }
                }
                i += 1
            }
            return null
        }

        private fun valueStart(after: Int, bytes: ByteArray, end: Int): Int? {
            var i = after
            while (i < end && isWhitespaceByte(bytes[i].toInt() and 0xff)) i += 1
            if (i >= end || (bytes[i].toInt() and 0xff) != 0x3A) return null
            i += 1
            while (i < end && isWhitespaceByte(bytes[i].toInt() and 0xff)) i += 1
            return if (i < end) i else null
        }

        private fun stringLiteral(bytes: ByteArray, at: Int, end: Int): String? {
            if (at >= end) return null
            val quote = bytes[at].toInt() and 0xff
            if (quote != 0x22 && quote != 0x27 && quote != 0x60) return null
            var i = at + 1
            val bodyStart = i
            var hasEscape = false
            while (i < end && (bytes[i].toInt() and 0xff) != quote) {
                if ((bytes[i].toInt() and 0xff) == 0x5C && i + 1 < end) { hasEscape = true; i += 2; continue }
                i += 1
            }
            if (!hasEscape) return String(bytes, bodyStart, i - bodyStart, Charsets.UTF_8)
            val out = ByteArrayOutputStream()
            var k = bodyStart
            while (k < i) {
                val b = bytes[k].toInt() and 0xff
                if (b == 0x5C && k + 1 < i) {
                    val next = bytes[k + 1].toInt() and 0xff
                    when (next) {
                        0x6E -> out.write(0x0A)
                        0x74 -> out.write(0x09)
                        else -> out.write(next)
                    }
                    k += 2
                    continue
                }
                out.write(b)
                k += 1
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }
}
