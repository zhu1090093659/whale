package dev.dsh.whale.ui.session

import dev.dsh.whale.core.string
import dev.dsh.whale.ops.WorkspacePath
import dev.dsh.whale.session.model.DiffHunk
import dev.dsh.whale.session.model.MessageAttachment
import dev.dsh.whale.session.model.ToolBlock
import dev.dsh.whale.session.model.ToolCallInput
import dev.dsh.whale.session.model.ToolCard
import dev.dsh.whale.session.model.ToolKind
import dev.dsh.whale.session.model.TranscriptItem
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal data class PlanStep(val title: String, val status: String)
internal data class SessionFile(
    val id: String,
    val path: String,
    val attachment: MessageAttachment? = null,
    val image: Boolean = false,
) {
    val name: String get() = if (attachment == null) path.substringAfterLast('/') else path
    val type: String get() = name.substringAfterLast('.', "").uppercase().ifBlank { attachment?.mediaType.orEmpty() }
    fun matches(query: String) = path.contains(query.trim(), ignoreCase = true) || type.contains(query.trim(), ignoreCase = true)
}

internal data class SessionWork(
    val steps: List<PlanStep>,
    val files: List<SessionFile>,
    val changes: Map<String, List<DiffHunk>>,
)

// todo_write replaces the entire plan. A rejected or still streaming call must not supersede the last good one.
internal fun currentPlan(rows: List<TranscriptItem>): List<PlanStep> {
    var turn: Int? = null
    for (row in rows.asReversed()) {
        if (row.delivery != null) continue
        if (turn == null) turn = row.turn
        if (row.turn != null && turn != row.turn) break
        if (row.kind == TranscriptItem.Kind.USER && row.author == TranscriptItem.Author.PERSON) break
        val card = row.card ?: continue
        if (card.kind != ToolKind.TODOS || card.status != ToolCard.Status.OK || row.isError) continue
        val todos = ToolCallInput(card.name, row.text).args?.get("todos") as? JsonArray ?: continue
        return todos.mapNotNull {
            val todo = it as? JsonObject ?: return@mapNotNull null
            val title = todo.string("content")?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
            PlanStep(title, todo.string("status") ?: "pending")
        }
    }
    return emptyList()
}

// Only materialized results belong here, never paths inferred from a command or a program.
internal fun sessionWork(rows: List<TranscriptItem>, root: String?): SessionWork {
    val files = linkedMapOf<String, SessionFile>()
    val changes = linkedMapOf<String, MutableList<DiffHunk>>()
    fun filePath(raw: String, image: Boolean = false): String {
        val full = if (!WorkspacePath.isAbsolute(raw) && root != null && WorkspacePath.isAbsolute(root)) {
            root.trimEnd('/', '\\') + "/" + raw.removePrefix("./")
        } else raw
        val windows = full.getOrNull(1) == ':' || full.startsWith("\\\\")
        val path = if (windows) WorkspacePath.normalize(full) else full
        val id = "path/$path"
        files[id] = SessionFile(id, path, image = image || files[id]?.image == true)
        return path
    }
    for (row in rows) {
        for (attachment in row.attachmentList + row.fileAttachments) {
            val name = attachment.name.orEmpty()
            val id = "attachment/" + attachment.id.ifBlank { "${row.id}/$name" }
            files[id] = SessionFile(id, name, attachment, attachment.mediaType.startsWith("image/"))
        }
        val card = row.card ?: continue
        if (row.isError || card.status != ToolCard.Status.OK) continue
        card.filePath?.takeIf(String::isNotBlank)?.let { filePath(it) }
        for (block in card.blocks) when (block) {
            is ToolBlock.Diff -> for (hunk in block.hunks) {
                if (hunk.path.isBlank() || hunk.oldText == hunk.newText) continue
                changes.getOrPut(filePath(hunk.path)) { mutableListOf() }.add(hunk)
            }
            is ToolBlock.Image -> if (block.image.path.isNotBlank()) filePath(block.image.path, image = true)
            else -> Unit
        }
    }
    return SessionWork(currentPlan(rows), files.values.toList(), changes)
}
