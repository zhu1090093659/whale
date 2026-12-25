package dev.dsh.whale.cache

import android.content.Context
import dev.dsh.whale.core.BridgeClient
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.int
import dev.dsh.whale.core.string
import dev.dsh.whale.orchestration.BoardSnapshot
import dev.dsh.whale.orchestration.BoardSnapshotCache
import dev.dsh.whale.orchestration.CachedBoardSnapshot
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class FileBoardLaunchCache(
    context: Context,
    private val originProvider: () -> String,
) : BoardSnapshotCache {
    private val root = File(context.applicationContext.filesDir, "board-cache-v1")

    override fun load(): CachedBoardSnapshot? {
        val obj = runCatching { WireJson.parseToJsonElement(file().readText()) as? JsonObject }.getOrNull() ?: return null
        if (obj.int("version") != 1) return null
        val snapshot = BoardSnapshot.parse(obj["snapshot"]) ?: return null
        return CachedBoardSnapshot(snapshot, obj.string("token")?.takeIf { it.isNotEmpty() })
    }

    override fun save(value: CachedBoardSnapshot) {
        val target = file()
        target.parentFile?.let { if (!it.exists() && !it.mkdirs()) throw IllegalStateException("cache directory unavailable") }
        val body = buildJsonObject {
            put("version", 1)
            value.token?.let { put("token", it) }
            put("snapshot", value.snapshot.toJson())
        }
        val temporary = File(target.parentFile, target.name + ".tmp")
        temporary.writeText(body.toString())
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IllegalStateException("cache commit failed")
        }
    }

    private fun file(): File {
        val origin = runCatching { BridgeClient.normalizeOrigin(originProvider()) }.getOrElse { originProvider().trim() }
        val digest = MessageDigest.getInstance("SHA-256").digest(origin.toByteArray())
        val key = digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }.take(32)
        return File(root, "$key.json")
    }
}
