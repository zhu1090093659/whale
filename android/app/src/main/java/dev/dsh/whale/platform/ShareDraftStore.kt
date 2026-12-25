package dev.dsh.whale.platform

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class SharedDraftAttachment(val name: String, val mediaType: String, val file: File, val bytes: Long)
data class ShareDraft(val id: String, val createdAt: Long, val text: String, val attachments: List<SharedDraftAttachment>)

class ShareDraftStore(private val context: Context) {
    private val root = File(context.filesDir, "share-drafts")

    suspend fun receive(intent: Intent): ShareDraft? = withContext(Dispatchers.IO) {
        if (intent.action !in setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) return@withContext null
        val uris = when {
            intent.action == Intent.ACTION_SEND_MULTIPLE && android.os.Build.VERSION.SDK_INT >= 33 ->
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            intent.action == Intent.ACTION_SEND_MULTIPLE ->
                @Suppress("DEPRECATION") intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            android.os.Build.VERSION.SDK_INT >= 33 -> listOfNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
            else -> @Suppress("DEPRECATION") listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        if (text.isBlank() && uris.isEmpty()) return@withContext null
        val id = UUID.randomUUID().toString()
        val directory = File(root, id)
        check(directory.mkdirs()) { "could not create a private share-draft directory" }
        try {
            var total = 0L
            val attachments = uris.take(MAX_ATTACHMENTS).map { uri ->
                val name = displayName(uri)?.take(120) ?: "attachment-${UUID.randomUUID()}"
                val safeName = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "attachment" }
                val target = File(directory, "${UUID.randomUUID()}-$safeName")
                val bytes = copyBounded(uri, target)
                total += bytes
                if (total > MAX_TOTAL_BYTES) throw IllegalArgumentException("shared attachments exceed 20 MiB")
                SharedDraftAttachment(name, context.contentResolver.getType(uri) ?: "application/octet-stream", target, bytes)
            }
            val draft = ShareDraft(id, System.currentTimeMillis(), text, attachments)
            val metadata = buildJsonObject {
                put("version", 1)
                put("id", draft.id)
                put("createdAt", draft.createdAt)
                put("text", draft.text)
                put("attachments", JsonArray(attachments.map { attachment -> buildJsonObject {
                    put("name", attachment.name)
                    put("mediaType", attachment.mediaType)
                    put("file", attachment.file.name)
                    put("bytes", attachment.bytes)
                } }))
            }
            val temporary = File(directory, "metadata.tmp")
            temporary.writeText(metadata.toString())
            if (!temporary.renameTo(File(directory, "metadata.json"))) throw IllegalStateException("could not commit share draft")
            prune()
            draft
        } catch (error: Throwable) {
            directory.deleteRecursively()
            throw error
        }
    }

    suspend fun read(id: String): ShareDraft? = withContext(Dispatchers.IO) {
        if (!VALID_ID.matches(id)) return@withContext null
        val directory = File(root, id)
        val metadata = runCatching { WireJson.parseToJsonElement(File(directory, "metadata.json").readText()) as? JsonObject }.getOrNull() ?: return@withContext null
        if (metadata.string("id") != id) return@withContext null
        val attachments = metadata.array("attachments")?.mapNotNull { value ->
            val item = value as? JsonObject ?: return@mapNotNull null
            val fileName = item.string("file") ?: return@mapNotNull null
            if (fileName.contains('/') || fileName.contains("\\")) return@mapNotNull null
            val file = File(directory, fileName)
            if (!file.isFile || file.canonicalFile.parentFile != directory.canonicalFile) return@mapNotNull null
            SharedDraftAttachment(item.string("name") ?: fileName, item.string("mediaType") ?: "application/octet-stream", file, item.long("bytes") ?: file.length())
        }.orEmpty()
        ShareDraft(id, metadata.long("createdAt") ?: 0, metadata.string("text").orEmpty(), attachments)
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        if (VALID_ID.matches(id)) File(root, id).deleteRecursively()
        Unit
    }

    private fun copyBounded(uri: Uri, target: File): Long {
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_ATTACHMENT_BYTES) throw IllegalArgumentException("one shared attachment exceeds 8 MiB")
                    output.write(buffer, 0, count)
                }
                return total
            }
        }
        throw IllegalArgumentException("the shared attachment cannot be read")
    }

    private fun displayName(uri: Uri): String? = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }

    private fun prune() {
        root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }?.drop(20)?.forEach { it.deleteRecursively() }
    }

    companion object {
        private val VALID_ID = Regex("[0-9a-f-]{36}")
        private const val MAX_ATTACHMENTS = 12
        private const val MAX_ATTACHMENT_BYTES = 8 * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 20 * 1024 * 1024
    }
}
