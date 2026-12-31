package dev.dsh.whale.session.model

import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.string
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A directory this phone has seen as a workspace or a session cwd. Survives archiving every session in it. */
data class KnownWorkspace(
    val path: String,
    val id: String? = null,
    val title: String? = null,
)

fun normalizeWorkspacePath(path: String): String {
    val trimmed = path.trim()
    val key = if (WINDOWS_PATH.matches(trimmed)) trimmed.replace('\\', '/').lowercase() else trimmed
    return key.trimEnd('/').ifEmpty { key.take(1) }
}

/**
 * Merges without losing non-null ids/titles or existing order. New items update matching paths in place;
 * previously known paths never disappear merely because their sessions were archived.
 */
fun mergeKnownWorkspaces(
    existing: List<KnownWorkspace>,
    incoming: List<KnownWorkspace>,
    limit: Int = 120,
): List<KnownWorkspace> {
    val byPath = LinkedHashMap<String, KnownWorkspace>()
    for (item in existing) {
        val key = normalizeWorkspacePath(item.path)
        if (key.isEmpty() || key in byPath) continue
        byPath[key] = item.copy(path = item.path.trim(), id = item.id?.trim()?.takeIf { it.isNotEmpty() }, title = item.title?.trim()?.takeIf { it.isNotEmpty() })
    }
    for (item in incoming) {
        val key = normalizeWorkspacePath(item.path)
        if (key.isEmpty()) continue
        val prev = byPath[key]
        byPath[key] = KnownWorkspace(
            path = item.path.trim(),
            id = item.id?.trim()?.takeIf { it.isNotEmpty() } ?: prev?.id,
            title = item.title?.trim()?.takeIf { it.isNotEmpty() } ?: prev?.title,
        )
    }
    return byPath.values.take(limit)
}

fun encodeKnownWorkspaces(items: List<KnownWorkspace>): String = buildJsonArray {
    for (item in items) {
        add(buildJsonObject {
            put("path", item.path)
            item.id?.let { put("id", it) }
            item.title?.let { put("title", it) }
        })
    }
}.toString()

fun decodeKnownWorkspaces(raw: String?): List<KnownWorkspace> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { WireJson.parseToJsonElement(raw) as? JsonArray }.getOrNull() ?: return emptyList()
    val parsed = array.mapNotNull { el ->
        val obj = el as? JsonObject ?: return@mapNotNull null
        val path = obj.string("path")?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        KnownWorkspace(
            path = path,
            id = obj.string("id")?.trim()?.takeIf { it.isNotEmpty() },
            title = obj.string("title")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
    return mergeKnownWorkspaces(parsed, emptyList())
}
