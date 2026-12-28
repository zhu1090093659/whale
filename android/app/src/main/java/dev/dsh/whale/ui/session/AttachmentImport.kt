package dev.dsh.whale.ui.session

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import dev.dsh.whale.R
import dev.dsh.whale.session.SessionStore
import dev.dsh.whale.session.model.AttachmentLimits
import dev.dsh.whale.session.model.DraftAttachment
import dev.dsh.whale.session.model.FileStageLimits
import dev.dsh.whale.session.model.SessionStrings
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val MAX_STREAM_BYTES = 16 * 1024 * 1024

private data class ImportedDraft(val draft: DraftAttachment?, val failure: String?)

private fun readBounded(context: Context, uri: Uri, maxBytes: Int = MAX_STREAM_BYTES): ByteArray? {
    val input = context.contentResolver.openInputStream(uri) ?: return null
    return input.use { stream ->
        val buffer = ByteArray(64 * 1024)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }
}

private fun displayName(context: Context, uri: Uri): String {
    val queried = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return (queried ?: uri.lastPathSegment?.substringAfterLast('/') ?: "image")
        .trim().take(120).ifEmpty { "image" }
}

private fun encodePng(bitmap: Bitmap): ByteArray {
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    return out.toByteArray()
}

/**
 * Reads picked URIs off the main thread, normalizes media types to PNG/JPEG/WebP/GIF (transcoding HEIC or other
 * decodable formats to PNG), then adds accepted drafts to SessionStore and reports every refusal visibly.
 */
suspend fun importPickedImages(context: Context, uris: List<Uri>, sessionStore: SessionStore, currentText: String = ""): Int {
    if (uris.isEmpty()) return 0
    val existing = sessionStore.state.value.pendingAttachments.size
    val remaining = (MAX_COMPOSER_ATTACHMENTS - existing).coerceAtLeast(0)
    if (remaining == 0) {
        sessionStore.reportComposerFailure(context.getString(R.string.session_attachment_max_limit, MAX_COMPOSER_ATTACHMENTS))
        return 0
    }
    val selected = uris.take(remaining)
    val imported: List<ImportedDraft> = withContext(Dispatchers.IO) {
        selected.map { uri ->
            val name = displayName(context, uri)
            runCatching {
                val raw = readBounded(context, uri)
                    ?: return@runCatching ImportedDraft(null, context.getString(R.string.session_attachment_read_failed, name))
                val sniffed = sniffImageMediaType(raw, context.contentResolver.getType(uri))
                val mediaType: String
                val data: ByteArray
                if (sniffed != null && AttachmentLimits.isSupported(sniffed)) {
                    mediaType = sniffed
                    data = raw
                } else {
                    val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size)
                    if (bitmap == null) {
                        return@runCatching ImportedDraft(null, SessionStrings.attachmentUnsupported(name))
                    }
                    mediaType = "image/png"
                    data = encodePng(bitmap)
                }
                val draft = DraftAttachment(mediaType = mediaType, data = data, name = name)
                val refusal = when {
                    data.isEmpty() -> SessionStrings.attachmentEmpty(name)
                    else -> AttachmentLimits.perAttachmentRefusal(draft)?.message
                }
                if (refusal != null) ImportedDraft(null, refusal) else ImportedDraft(draft, null)
            }.getOrElse { error ->
                ImportedDraft(null, context.getString(R.string.session_attachment_import_failed, name, error.message ?: context.getString(R.string.session_attachment_unreadable_fallback)))
            }
        }
    }

    var added = 0
    for (item in imported) {
        item.draft?.let { draft ->
            sessionStore.addAttachment(draft)
            added += 1
        }
    }
    val failures = imported.mapNotNull { it.failure }.toMutableList()
    if (uris.size > selected.size) {
        failures += context.getString(R.string.session_attachment_partial_added, remaining, uris.size, MAX_COMPOSER_ATTACHMENTS)
    }
    runCatching {
        AttachmentLimits.validate(sessionStore.state.value.pendingAttachments, currentText)
    }.onFailure { error ->
        failures += error.message ?: SessionStrings.ATTACHMENT_FRAME_TOO_LARGE
    }
    if (failures.isNotEmpty()) sessionStore.reportComposerFailure(failures.joinToString("\n"))
    return added
}

/**
 * SAF picker for non-image files (also accepts supported images without dropping them).
 * Non-image bytes are bounded below the bridge's 6 MiB base64 ceiling, uploaded once via
 * session.fileStage, and added to pendingFiles as session-scoped receipts for the next prompt.
 */
suspend fun importPickedFiles(context: Context, uris: List<Uri>, sessionStore: SessionStore): Int {
    if (uris.isEmpty()) return 0
    val existingCount = sessionStore.state.value.pendingAttachments.size + sessionStore.state.value.pendingFiles.size
    val remaining = (MAX_COMPOSER_ATTACHMENTS - existingCount).coerceAtLeast(0)
    if (remaining == 0) {
        sessionStore.reportComposerFailure(context.getString(R.string.session_attachment_max_limit, MAX_COMPOSER_ATTACHMENTS))
        return 0
    }
    val selected = uris.take(remaining)
    var added = 0
    val failures = mutableListOf<String>()
    for (uri in selected) {
        val name = displayName(context, uri).let(FileStageLimits::sanitizeDisplayName)
        val raw = withContext(Dispatchers.IO) {
            runCatching { readBounded(context, uri, FileStageLimits.MAX_RAW_BYTES) }.getOrNull()
        }
        if (raw == null) {
            failures += context.getString(R.string.session_attachment_read_failed, name)
            continue
        }
        val sniffed = sniffImageMediaType(raw, context.contentResolver.getType(uri))
        if (sniffed != null && AttachmentLimits.isSupported(sniffed)) {
            val draft = DraftAttachment(mediaType = sniffed, data = raw, name = name)
            val refusal = AttachmentLimits.perAttachmentRefusal(draft)?.message
            if (refusal == null) {
                sessionStore.addAttachment(draft)
                added += 1
            } else failures += refusal
            continue
        }
        val staged = sessionStore.stageFileAttachment(name = name, data = raw)
        if (staged != null) added += 1 else failures += sessionStore.state.value.composerError ?: context.getString(R.string.session_attachment_stage_failed, name)
    }
    if (uris.size > selected.size) {
        failures += context.getString(R.string.session_attachment_partial_added, remaining, uris.size, MAX_COMPOSER_ATTACHMENTS)
    }
    val uniqueFailures = failures.distinct().filter { it.isNotBlank() }
    if (uniqueFailures.isNotEmpty()) sessionStore.reportComposerFailure(uniqueFailures.joinToString("\n"))
    return added
}

/** Reads one ShareDraftStore file on IO and transcodes non-PNG/JPEG/WebP/GIF images to PNG. */
fun prepareShareFileInput(file: dev.dsh.whale.platform.SharedDraftAttachment): ShareFileInput {
    val raw = runCatching {
        if (!file.file.isFile || file.file.length() > MAX_STREAM_BYTES) null else file.file.readBytes()
    }.getOrNull()
    if (raw == null) return ShareFileInput(name = file.name, mediaType = file.mediaType, bytes = null)
    val sniffed = sniffImageMediaType(raw, file.mediaType)
    if (sniffed != null) return ShareFileInput(name = file.name, mediaType = sniffed, bytes = raw)
    val bitmap = runCatching { BitmapFactory.decodeByteArray(raw, 0, raw.size) }.getOrNull()
        ?: return ShareFileInput(name = file.name, mediaType = file.mediaType, bytes = raw)
    return ShareFileInput(name = file.name, mediaType = "image/png", bytes = encodePng(bitmap))
}
