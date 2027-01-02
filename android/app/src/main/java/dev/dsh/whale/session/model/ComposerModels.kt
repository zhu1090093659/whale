package dev.dsh.whale.session.model

import dev.dsh.whale.core.BridgeRequestFailure
import dev.dsh.whale.core.ProtocolV1
import dev.dsh.whale.core.WireJson
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import dev.dsh.whale.core.int
import dev.dsh.whale.core.longOrNull
import dev.dsh.whale.core.obj
import dev.dsh.whale.core.string
import dev.dsh.whale.core.stringOrNull
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed interface ComposerSupport {
    val isRefused: Boolean get() = this is Unsupported

    data object Unknown : ComposerSupport
    data object Retryable : ComposerSupport
    data object Supported : ComposerSupport
    data class Unsupported(val reason: String) : ComposerSupport
}

data class BinaryData(val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean = other is BinaryData && bytes.contentEquals(other.bytes)
    override fun hashCode(): Int = bytes.contentHashCode()
}

data class PermissionPreset(val id: String, val name: String, val description: String? = null)

data class PermissionCurrent(
    val id: String,
    val name: String,
    val sandbox: String? = null,
    val approval: String? = null,
) {
    val isCustom: Boolean get() = id == SessionPermissions.CUSTOM_ID
    val displayName: String
        get() {
            val trimmed = name.trim()
            if (trimmed.isNotEmpty() && !isCustom) return trimmed
            val knobs = listOfNotNull(sandbox, approval).filter { it.isNotEmpty() }
            return when {
                knobs.isNotEmpty() -> knobs.joinToString(" / ")
                trimmed.isNotEmpty() -> trimmed
                else -> "custom"
            }
        }
}

data class SessionPermissions(
    val current: PermissionCurrent,
    val options: List<PermissionPreset>,
    val custom: Boolean,
) {
    companion object {
        const val CUSTOM_ID = "custom"

        fun request(sessionId: String): JsonObject = buildJsonObject { put("sessionId", sessionId) }
        fun setRequest(sessionId: String, id: String): JsonObject = buildJsonObject {
            put("sessionId", sessionId)
            put("id", id)
        }

        fun parse(payload: JsonObject): SessionPermissions? {
            val current = parseCurrent(payload) ?: return null
            val options = payload.array("options")?.mapNotNull { row ->
                (row as? JsonObject)?.let { obj ->
                    val id = obj.string("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    PermissionPreset(id, obj.string("name") ?: id, obj.string("description"))
                }
            }.orEmpty()
            return SessionPermissions(current, options, payload.bool("custom") ?: current.isCustom)
        }

        fun parseCurrent(payload: JsonObject): PermissionCurrent? {
            val block = payload.obj("current") ?: return null
            val id = block.string("id")?.takeIf { it.isNotEmpty() } ?: return null
            return PermissionCurrent(id, block.string("name") ?: id, block.string("sandbox"), block.string("approval"))
        }
    }
}

data class ReasoningEffort(val id: String, val name: String, val description: String? = null)

data class ModelReasoning(val efforts: List<ReasoningEffort>, val defaultEffort: String? = null) {
    fun nameOf(id: String): String? = efforts.firstOrNull { it.id == id }?.name
}

data class ModelChoice(
    val id: String,
    val name: String,
    val description: String? = null,
    val reasoning: ModelReasoning? = null,
    val preferredEffort: String? = null,
) {
    val shortName: String get() = id.split('/').filter { it.isNotEmpty() }.lastOrNull() ?: id
}

data class ModelProviderGroup(val id: String, val name: String, val models: List<ModelChoice>)

data class ModelLoadFailure(val id: String, val name: String, val message: String)

data class ModelRef(val provider: String, val model: String)

data class ModelSelection(val provider: String, val model: String, val reasoningEffort: String? = null) {
    val shortName: String get() = model.split('/').filter { it.isNotEmpty() }.lastOrNull() ?: model

    companion object {
        fun parse(payload: JsonObject): ModelSelection? {
            val b = payload.obj("current") ?: return null
            val provider = b.string("provider")?.takeIf { it.isNotEmpty() } ?: return null
            val model = b.string("model")?.takeIf { it.isNotEmpty() } ?: return null
            return ModelSelection(provider, model, b.string("reasoningEffort"))
        }
    }
}

data class ModelCatalog(
    val current: ModelSelection,
    val fallback: ModelRef? = null,
    val groups: List<ModelProviderGroup> = emptyList(),
    val failures: List<ModelLoadFailure> = emptyList(),
) {
    val currentChoice: ModelChoice? get() = choice(current.provider, current.model)
    val currentEffortName: String?
        get() {
            val effort = current.reasoningEffort?.takeIf { it.isNotEmpty() } ?: return null
            return reasoning(current.provider, current.model)?.nameOf(effort) ?: effort
        }

    fun choice(provider: String, model: String): ModelChoice? {
        groups.firstOrNull { it.id == provider }?.models?.firstOrNull { it.id == model }?.let { return it }
        return groups.flatMap { it.models }.firstOrNull { it.id == model }
    }

    fun reasoning(provider: String, model: String): ModelReasoning? = choice(provider, model)?.reasoning

    fun preferredEffort(provider: String, model: String): String? = choice(provider, model)?.preferredEffort

    fun rememberedEffort(provider: String, model: String): String? {
        val remembered = preferredEffort(provider, model) ?: return null
        val ladder = reasoning(provider, model) ?: return null
        return if (ladder.efforts.any { it.id == remembered }) remembered else null
    }

    fun isCurrent(provider: String, model: String): Boolean = current.provider == provider && current.model == model

    fun replacingPreferredEffort(provider: String, model: String, effort: String): ModelCatalog {
        val inNamedGroup = groups.any { it.id == provider }
        var wrote = false
        val moved = groups.map { group ->
            if (wrote || (inNamedGroup && group.id != provider)) group
            else {
                val models = group.models.map { choice ->
                    if (!wrote && choice.id == model) {
                        wrote = true
                        choice.copy(preferredEffort = effort)
                    } else choice
                }
                group.copy(models = models)
            }
        }
        val rows = if (wrote) moved else groups
        if (!isCurrent(provider, model)) return if (wrote) copy(groups = rows) else this
        return ModelCatalog(
            current = current.copy(reasoningEffort = effort),
            fallback = fallback, groups = rows, failures = failures,
        )
    }

    companion object {
        const val SET_EFFORT_METHOD = "session.setEffort"

        fun request(sessionId: String): JsonObject = buildJsonObject { put("sessionId", sessionId) }

        fun setRequest(sessionId: String, provider: String, model: String, effort: String?): JsonObject = buildJsonObject {
            put("sessionId", sessionId)
            put("provider", provider)
            put("model", model)
            if (!effort.isNullOrEmpty()) put("effort", effort)
        }

        fun setEffortRequest(sessionId: String, provider: String, model: String, effort: String): JsonObject = buildJsonObject {
            put("sessionId", sessionId)
            put("provider", provider)
            put("model", model)
            put("effort", effort)
        }

        fun parse(payload: JsonObject): ModelCatalog? {
            val current = ModelSelection.parse(payload) ?: return null
            val fallback = payload.obj("default")?.let { b ->
                val p = b.string("provider") ?: return@let null
                val m = b.string("model") ?: return@let null
                ModelRef(p, m)
            }
            val groups = payload.array("groups")?.map { row ->
                val group = row as? JsonObject
                val models = group?.array("models")?.mapNotNull { mRow ->
                    val m = mRow as? JsonObject ?: return@mapNotNull null
                    val id = m.string("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    val reasoning = m.obj("reasoning")?.let { block ->
                        val efforts = block.array("efforts")?.mapNotNull { eRow ->
                            val e = eRow as? JsonObject ?: return@mapNotNull null
                            val eid = e.string("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                            ReasoningEffort(eid, e.string("name") ?: eid, e.string("description"))
                        }.orEmpty()
                        ModelReasoning(efforts, block.string("defaultEffort"))
                    }
                    ModelChoice(id, m.string("name") ?: id, m.string("description"), reasoning, m.string("preferredEffort"))
                }.orEmpty()
                val groupId = group?.string("id") ?: group?.string("name") ?: ""
                ModelProviderGroup(groupId, group?.string("name") ?: groupId, models)
            }.orEmpty()
            val failures = payload.array("failures")?.mapNotNull { row ->
                (row as? JsonObject)?.let { f ->
                    val id = f.string("id")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    ModelLoadFailure(id, f.string("name") ?: id, f.string("message") ?: "")
                }
            }.orEmpty()
            return ModelCatalog(current, fallback, groups, failures)
        }

        fun applyingEffortAnswer(payload: JsonObject, to: ModelCatalog): ModelCatalog? {
            val echoed = ModelSelection.parse(payload) ?: return null
            val saved = payload.obj("saved") ?: return null
            val provider = saved.string("provider")?.takeIf { it.isNotEmpty() } ?: return null
            val model = saved.string("model")?.takeIf { it.isNotEmpty() } ?: return null
            val effort = saved.string("effort")?.takeIf { it.isNotEmpty() } ?: return null
            val written = to.replacingPreferredEffort(provider, model, effort)
            return ModelCatalog(echoed, written.fallback, written.groups, written.failures)
        }
    }
}

data class UserMessageDelta(
    val messageId: String? = null,
    val text: String,
    val attachments: List<MessageAttachment> = emptyList(),
    val actor: MessageActor? = null,
    val optimisticId: String? = null,
    val files: List<MessageAttachment> = emptyList(),
) {
    val isEmpty: Boolean get() = text.isEmpty() && attachments.isEmpty() && files.isEmpty()

    companion object {
        fun parse(p: JsonObject): UserMessageDelta {
            val attachments = p.array("attachments")?.mapNotNull { row ->
                (row as? JsonObject)?.let { obj ->
                    val id = obj.string("attachmentId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    MessageAttachment(id, obj.string("mediaType") ?: "", obj.string("name"))
                }
            }.orEmpty()
            val files = p.array("files")?.mapNotNull { row ->
                (row as? JsonObject)?.let { obj ->
                    val id = obj.string("attachmentId")?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                    MessageAttachment(id, obj.string("mediaType") ?: "application/octet-stream", obj.string("name"), obj["bytes"].longOrNull)
                }
            }.orEmpty()
            return UserMessageDelta(
                messageId = p.string("messageId")?.takeIf { it.isNotEmpty() },
                text = p.string("text") ?: "",
                attachments = attachments,
                actor = MessageActor.from(entry = p, data = p),
                optimisticId = p.string("optimisticId")?.takeIf { it.isNotEmpty() },
                files = files,
            )
        }
    }
}

class UserMessageLedger {
    enum class Verdict { APPEND, ECHO, DUPLICATE }

    private val seen = HashSet<String>()
    private val pendingEchoes = ArrayList<String>()

    fun expectEcho(text: String) { pendingEchoes.add(text) }

    fun decide(messageId: String?, text: String): Verdict {
        if (!messageId.isNullOrEmpty() && !seen.add(messageId)) return Verdict.DUPLICATE
        val index = pendingEchoes.indexOf(text)
        if (index >= 0) {
            pendingEchoes.removeAt(index)
            return Verdict.ECHO
        }
        return Verdict.APPEND
    }

    fun cancelEcho(text: String) {
        val index = pendingEchoes.indexOf(text)
        if (index >= 0) pendingEchoes.removeAt(index)
    }

    fun recordMessageId(messageId: String?): Boolean =
        messageId.isNullOrEmpty() || seen.add(messageId)

    fun reset() {
        seen.clear()
        pendingEchoes.clear()
    }
}

data class DraftAttachment(
    val id: String = UUID.randomUUID().toString(),
    val mediaType: String,
    val data: ByteArray,
    val name: String? = null,
    val thumbnail: ByteArray? = null,
) {
    val byteSize: Int get() = data.size
    val base64Bytes: Int get() = ((data.size + 2) / 3) * 4
    val base64Text: String get() = Base64.getEncoder().encodeToString(data)

    val wireValue: JsonObject
        get() = buildJsonObject {
            put("mediaType", mediaType)
            put("data", base64Text)
            if (!name.isNullOrEmpty()) put("name", name)
        }

    override fun equals(other: Any?): Boolean = other is DraftAttachment &&
        id == other.id && mediaType == other.mediaType && name == other.name &&
        data.contentEquals(other.data) &&
        (if (thumbnail == null || other.thumbnail == null) thumbnail === other.thumbnail else thumbnail.contentEquals(other.thumbnail))

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + mediaType.hashCode()
        result = 31 * result + data.contentHashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + (thumbnail?.contentHashCode() ?: 0)
        return result
    }
}

enum class AttachmentRejectionReason { UNSUPPORTED_MEDIA_TYPE, EMPTY_FILE, OVER_PER_ATTACHMENT_LIMIT, OVER_FRAME_LIMIT }

class AttachmentRejection(
    val reason: AttachmentRejectionReason,
    attachment: DraftAttachment?,
    val frameBytes: Int? = null,
) : Exception(
    when (reason) {
        AttachmentRejectionReason.UNSUPPORTED_MEDIA_TYPE -> SessionStrings.attachmentUnsupported(attachment?.name ?: "attachment")
        AttachmentRejectionReason.EMPTY_FILE -> SessionStrings.attachmentEmpty(attachment?.name ?: "attachment")
        AttachmentRejectionReason.OVER_PER_ATTACHMENT_LIMIT -> SessionStrings.attachmentTooLarge(attachment?.name ?: "attachment")
        AttachmentRejectionReason.OVER_FRAME_LIMIT -> SessionStrings.ATTACHMENT_FRAME_TOO_LARGE
    },
) {
    val name: String = attachment?.name ?: "attachment"
    val mediaType: String = attachment?.mediaType ?: ""
    val byteSize: Int = attachment?.byteSize ?: 0
    val base64Bytes: Int = attachment?.base64Bytes ?: 0
}

object AttachmentLimits {
    const val MAX_BASE64_BYTES = 6 * 1024 * 1024
    val MAX_FRAME_BYTES: Int get() = ProtocolV1.MAX_FRAME_BYTES
    val MEDIA_TYPES = listOf("image/png", "image/jpeg", "image/webp", "image/gif")

    fun isSupported(mediaType: String): Boolean = mediaType.lowercase() in MEDIA_TYPES

    fun perAttachmentRefusal(attachment: DraftAttachment): AttachmentRejection? =
        if (attachment.base64Bytes > MAX_BASE64_BYTES) {
            AttachmentRejection(AttachmentRejectionReason.OVER_PER_ATTACHMENT_LIMIT, attachment)
        } else null

    fun validate(attachments: List<DraftAttachment>, text: String) {
        for (attachment in attachments) {
            if (!isSupported(attachment.mediaType)) {
                throw AttachmentRejection(AttachmentRejectionReason.UNSUPPORTED_MEDIA_TYPE, attachment)
            }
            if (attachment.data.isEmpty()) {
                throw AttachmentRejection(AttachmentRejectionReason.EMPTY_FILE, attachment)
            }
            perAttachmentRefusal(attachment)?.let { throw it }
        }
        // Measure metadata only: base64 contributes one ASCII byte per character.
        val metadata = attachments.map { it.copy(data = byteArrayOf()) }
        val frame = SessionPromptRequest.payload("", text, "", metadata)
        val encoded = frame.toString().toByteArray(Charsets.UTF_8).size + attachments.sumOf { it.base64Bytes.toLong() }
        if (encoded > MAX_FRAME_BYTES) {
            throw AttachmentRejection(
                AttachmentRejectionReason.OVER_FRAME_LIMIT,
                attachments.maxByOrNull { it.base64Bytes },
                frameBytes = encoded.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
        }
    }
}

/** Non-image upload staged through session.fileStage; its receipt belongs to one session scope. */
data class StagedFileAttachment(
    val receiptId: String,
    val name: String,
    val bytes: Long? = null,
    val attachmentId: String? = null,
) {
    companion object {
        fun fromReply(reply: JsonObject, fallbackName: String, fallbackBytes: Long? = null): StagedFileAttachment? {
            val receipt = reply.string("receiptId")?.takeIf { it.isNotBlank() } ?: return null
            val file = reply.obj("file")
            return StagedFileAttachment(
                receiptId = receipt,
                name = file?.string("name")?.takeIf { it.isNotBlank() } ?: fallbackName,
                bytes = file?.let { it["bytes"].longOrNull } ?: fallbackBytes,
                attachmentId = file?.string("attachmentId")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

object FileStageLimits {
    const val MAX_BASE64_BYTES = 6 * 1024 * 1024
    const val MAX_RAW_BYTES = MAX_BASE64_BYTES / 4 * 3
    const val MAX_RECEIPTS = 16

    fun sanitizeDisplayName(raw: String): String {
        val cleaned = buildString {
            for (ch in raw) {
                if (ch.code >= 32 && ch.code != 127 && !ch.isISOControl()) append(ch)
            }
        }.trim().take(255)
        return cleaned.ifEmpty { "file" }
    }
}

object SessionPromptRequest {
    fun payload(
        sessionId: String,
        text: String,
        requestId: String,
        attachments: List<DraftAttachment> = emptyList(),
        fileReceipts: List<String> = emptyList(),
    ): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("text", text)
        put("requestId", requestId)
        if (attachments.isNotEmpty()) put("attachments", JsonArray(attachments.map { it.wireValue }))
        if (fileReceipts.isNotEmpty()) {
            put("files", JsonArray(fileReceipts.filter { it.isNotBlank() }.map { JsonPrimitive(it) }))
        }
    }
}

data class SessionAttachment(
    val attachmentId: String,
    val mediaType: String,
    val data: ByteArray?,
    val byteSize: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val name: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is SessionAttachment &&
        attachmentId == other.attachmentId && mediaType == other.mediaType &&
        (if (data == null || other.data == null) data === other.data else data.contentEquals(other.data)) &&
        byteSize == other.byteSize && width == other.width && height == other.height && name == other.name

    override fun hashCode(): Int {
        var r = attachmentId.hashCode()
        r = 31 * r + mediaType.hashCode()
        r = 31 * r + (data?.contentHashCode() ?: 0)
        r = 31 * r + (byteSize?.hashCode() ?: 0)
        r = 31 * r + (width ?: 0) + (height ?: 0)
        r = 31 * r + (name?.hashCode() ?: 0)
        return r
    }

    companion object {
        fun request(sessionId: String, attachmentId: String): JsonObject = buildJsonObject {
            put("sessionId", sessionId)
            put("attachmentId", attachmentId)
        }

        fun parse(payload: JsonObject): SessionAttachment? {
            val b = payload.obj("attachment") ?: return null
            val id = b.string("attachmentId")?.takeIf { it.isNotEmpty() } ?: return null
            val dataStr = payload.string("data")
            val data = dataStr?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
            return SessionAttachment(
                attachmentId = id,
                mediaType = b.string("mediaType") ?: "",
                data = data,
                byteSize = b["bytes"].longOrNull ?: b["byteSize"].longOrNull,
                width = b.int("width"),
                height = b.int("height"),
                name = b.string("name"),
            )
        }
    }
}

data class ToolImageReply(
    val path: String,
    val mediaType: String? = null,
    val bytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val name: String? = null,
    val data: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean = other is ToolImageReply &&
        path == other.path && mediaType == other.mediaType && bytes == other.bytes &&
        width == other.width && height == other.height && name == other.name &&
        (if (data == null || other.data == null) data === other.data else data.contentEquals(other.data))

    override fun hashCode(): Int = 31 * path.hashCode() + (data?.contentHashCode() ?: 0)

    companion object {
        fun request(sessionId: String, path: String): JsonObject = buildJsonObject {
            put("sessionId", sessionId)
            put("path", path)
        }

        fun parse(payload: JsonObject): ToolImageReply? {
            val block = payload.obj("image") ?: return null
            val path = block.string("path")?.takeIf { it.isNotEmpty() } ?: return null
            return ToolImageReply(
                path = path,
                mediaType = block.string("mediaType"),
                bytes = block["bytes"].longOrNull,
                width = block.int("width"),
                height = block.int("height"),
                name = block.string("name"),
                data = payload.string("data")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() },
            )
        }
    }
}

object ToolImageFailureCode {
    const val EMPTY_ANSWER = "empty-answer"
    const val TIMEOUT = "timeout"
    const val DISCONNECTED = "disconnected"
    const val NOT_CONNECTED = "not-connected"
}

sealed interface ToolImageOutcome {
    val message: String? get() = null

    data class Image(val data: BinaryData) : ToolImageOutcome {
        val bytes: ByteArray get() = data.bytes
    }
    data class Failed(val code: String) : ToolImageOutcome {
        override val message: String get() = code
    }
    data object TooLarge : ToolImageOutcome
    data object Unsupported : ToolImageOutcome

    companion object {
        fun classify(error: Throwable): ToolImageOutcome = when (error) {
            is BridgeRequestFailure.Refused -> when (error.failure.code) {
                ProtocolV1.Code.UNKNOWN_METHOD -> Unsupported
                ProtocolV1.Code.FRAME_TOO_LARGE -> TooLarge
                else -> Failed(error.failure.code)
            }
            is BridgeRequestFailure.Timeout -> Failed(ToolImageFailureCode.TIMEOUT)
            is BridgeRequestFailure.Disconnected -> Failed(ToolImageFailureCode.DISCONNECTED)
            is BridgeRequestFailure.NotConnected -> Failed(ToolImageFailureCode.NOT_CONNECTED)
            is BridgeRequestFailure.NotSent -> Failed(ToolImageFailureCode.NOT_CONNECTED)
            else -> Failed(ToolImageFailureCode.DISCONNECTED)
        }
    }
}

sealed interface ToolImagePresentation {
    val sentence: String?

    data object Chip : ToolImagePresentation {
        override val sentence: String? get() = null
    }
    data object Waiting : ToolImagePresentation {
        override val sentence: String? get() = null
    }
    data object Loading : ToolImagePresentation {
        override val sentence: String? get() = null
    }
    data class Failed(val code: String) : ToolImagePresentation {
        override val sentence: String get() = SessionStrings.toolImageFailure(code)
    }
    data object TooLarge : ToolImagePresentation {
        override val sentence: String get() = SessionStrings.toolImageTooLarge(ProtocolV1.MAX_FRAME_BYTES.toLong())
    }
    data class Image(val data: BinaryData) : ToolImagePresentation {
        override val sentence: String? get() = null
        val bytes: ByteArray get() = data.bytes
    }
}

data class ToolImagePending(val status: Status, val failureCode: String? = null) {
    enum class Status { QUEUED, FETCHING, FAILED, TOO_LARGE }
}

data class ToolImageState(
    val pending: Map<String, ToolImagePending> = emptyMap(),
    val cacheOrder: List<String> = emptyList(),
    val cache: Map<String, BinaryData> = emptyMap(),
    val totalBytes: Long = 0,
    val queue: List<String> = emptyList(),
    val active: Int = 0,
    val generation: Long = 0,
    val hostRefusedMethod: Boolean = false,
)

data class ToolImageMove(val state: ToolImageState, val toStart: List<String>)

object ToolImageBook {
    const val MAX_CONCURRENT = 2
    const val DEFAULT_BYTE_LIMIT = 24 * 1024 * 1024
    const val DEFAULT_COUNT_LIMIT = 32

    fun isRequestable(path: String): Boolean {
        if (path.startsWith("/")) return true
        // The host runs on Windows too. read_image reports drive and UNC paths in the host's spelling.
        if (path.startsWith("\\\\") && path.length > 2) return true
        return path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '\\' || path[2] == '/')
    }

    fun enqueue(state: ToolImageState, path: String): ToolImageMove {
        if (!isRequestable(path) || state.hostRefusedMethod) return ToolImageMove(state, emptyList())
        if (state.cache.containsKey(path)) {
            val touched = (state.cacheOrder.filterNot { it == path } + path)
            return ToolImageMove(state.copy(cacheOrder = touched), emptyList())
        }
        if (state.pending.containsKey(path)) return ToolImageMove(state, emptyList())
        val next = state.copy(
            pending = state.pending + (path to ToolImagePending(ToolImagePending.Status.QUEUED)),
            queue = state.queue + path,
        )
        return drain(next)
    }

    fun retry(state: ToolImageState, path: String): ToolImageMove {
        val p = state.pending[path]
        if (p == null || p.status != ToolImagePending.Status.FAILED) return ToolImageMove(state, emptyList())
        return enqueue(state.copy(pending = state.pending - path), path)
    }

    fun finish(
        state: ToolImageState,
        path: String,
        outcome: ToolImageOutcome,
        byteLimit: Int = DEFAULT_BYTE_LIMIT,
        countLimit: Int = DEFAULT_COUNT_LIMIT,
    ): ToolImageMove {
        val active = maxOf(0, state.active - 1)
        return when (outcome) {
            is ToolImageOutcome.Image -> {
                val newCache = LinkedHashMap(state.cache)
                val old = newCache.put(path, outcome.data)
                val order = ArrayList(state.cacheOrder)
                order.removeAll { it == path }
                order.add(path)
                var total = state.totalBytes - (old?.bytes?.size?.toLong() ?: 0L) + outcome.data.bytes.size
                while ((total > byteLimit || newCache.size > countLimit) && order.size > 1) {
                    val oldest = order.removeAt(0)
                    val removed = newCache.remove(oldest)
                    total -= (removed?.bytes?.size?.toLong() ?: 0L)
                }
                drain(
                    state.copy(
                        pending = state.pending - path,
                        cache = newCache,
                        cacheOrder = order,
                        totalBytes = total,
                        active = active,
                    ),
                )
            }
            is ToolImageOutcome.Failed -> drain(
                state.copy(
                    pending = state.pending + (path to ToolImagePending(ToolImagePending.Status.FAILED, outcome.code)),
                    active = active,
                ),
            )
            ToolImageOutcome.TooLarge -> drain(
                state.copy(
                    pending = state.pending + (path to ToolImagePending(ToolImagePending.Status.TOO_LARGE)),
                    active = active,
                ),
            )
            ToolImageOutcome.Unsupported -> {
                val kept = state.pending.filterValues { it.status == ToolImagePending.Status.FETCHING } - path
                drain(state.copy(pending = kept, queue = emptyList(), active = active, hostRefusedMethod = true))
            }
        }
    }

    private fun drain(state: ToolImageState): ToolImageMove {
        var active = state.active
        var pending = state.pending
        val remainingQueue = ArrayList(state.queue)
        val started = ArrayList<String>()
        while (active < MAX_CONCURRENT && remainingQueue.isNotEmpty()) {
            val path = remainingQueue.removeAt(0)
            pending = pending + (path to ToolImagePending(ToolImagePending.Status.FETCHING))
            active += 1
            started.add(path)
        }
        return ToolImageMove(state.copy(pending = pending, queue = remainingQueue, active = active), started)
    }

    fun reset(state: ToolImageState): ToolImageState =
        ToolImageState(generation = state.generation + 1, hostRefusedMethod = state.hostRefusedMethod)

    // Keep decoded images across a reconnect, but never drain the old socket's work on the next one.
    fun onLinkDown(state: ToolImageState): ToolImageState = state.copy(
        generation = state.generation + 1, active = 0, queue = emptyList(), hostRefusedMethod = false,
        pending = state.pending.filterValues { it.status == ToolImagePending.Status.TOO_LARGE },
    )

    fun presentation(state: ToolImageState, path: String, served: Boolean): ToolImagePresentation {
        if (!served || state.hostRefusedMethod || !isRequestable(path)) return ToolImagePresentation.Chip
        state.cache[path]?.let { return ToolImagePresentation.Image(it) }
        val p = state.pending[path] ?: return ToolImagePresentation.Waiting
        return when (p.status) {
            ToolImagePending.Status.QUEUED -> ToolImagePresentation.Waiting
            ToolImagePending.Status.FETCHING -> ToolImagePresentation.Loading
            ToolImagePending.Status.FAILED -> ToolImagePresentation.Failed(p.failureCode ?: ToolImageFailureCode.DISCONNECTED)
            ToolImagePending.Status.TOO_LARGE -> ToolImagePresentation.TooLarge
        }
    }
}

data class SlashCommandItem(
    val name: String,
    val description: String,
    val kind: Kind,
    val line: String,
) {
    sealed interface Kind {
        val heading: String

        data object Command : Kind {
            override val heading: String get() = "Commands"
        }
        data object Skill : Kind {
            override val heading: String get() = "Skills"
        }
        data class Other(val raw: String) : Kind {
            override val heading: String get() = raw
        }

        companion object {
            fun fromRaw(raw: String): Kind = when (raw) {
                "command" -> Command
                "skill" -> Skill
                else -> Other(raw)
            }
        }
    }

    val id: String get() = "${kind.heading}|$name"
}

data class SlashCommandCatalog(val sessionId: String, val items: List<SlashCommandItem>) {
    val commands: List<SlashCommandItem> get() = items.filter { it.kind is SlashCommandItem.Kind.Command }
    val skills: List<SlashCommandItem> get() = items.filter { it.kind is SlashCommandItem.Kind.Skill }
    val others: List<SlashCommandItem> get() = items.filter { it.kind is SlashCommandItem.Kind.Other }

    companion object {
        fun parse(payload: JsonObject, expecting: String): SlashCommandCatalog? {
            val rows = payload.array("items") ?: return null
            val answered = payload.string("sessionId")
            if (answered != null && answered != expecting) return null
            val items = ArrayList<SlashCommandItem>()
            for (row in rows) {
                val fields = row as? JsonObject ?: continue
                val name = fields.string("name")?.takeIf { it.isNotEmpty() } ?: continue
                val line = fields.string("line")?.takeIf { it.isNotEmpty() } ?: continue
                items.add(
                    SlashCommandItem(
                        name = name,
                        description = fields.string("description") ?: "",
                        kind = SlashCommandItem.Kind.fromRaw(fields.string("kind") ?: ""),
                        line = line,
                    ),
                )
            }
            return SlashCommandCatalog(expecting, items)
        }
    }
}

object SlashCommandLine {
    const val PREFIX = "/"
    fun isCandidate(draft: String): Boolean = draft.trim().startsWith(PREFIX)
    fun wireLine(draft: String): String = draft.trim()
}

object SessionCommandsRequest {
    fun listPayload(sessionId: String): JsonObject = buildJsonObject { put("sessionId", sessionId) }
    fun commandPayload(sessionId: String, line: String): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("line", line)
    }
}

data class OutboxAttachment(
    val mediaType: String,
    val data: ByteArray,
    val name: String? = null,
) {
    val draft: DraftAttachment get() = DraftAttachment(mediaType = mediaType, data = data, name = name)

    override fun equals(other: Any?): Boolean = other is OutboxAttachment &&
        mediaType == other.mediaType && name == other.name && data.contentEquals(other.data)
    override fun hashCode(): Int = (mediaType.hashCode() * 31 + data.contentHashCode()) * 31 + (name?.hashCode() ?: 0)

    fun toJson(): JsonObject = buildJsonObject {
        put("mediaType", mediaType)
        put("data", Base64.getEncoder().encodeToString(data))
        if (name != null) put("name", name)
    }

    companion object {
        fun fromJson(obj: JsonObject): OutboxAttachment? {
            val media = obj.string("mediaType") ?: return null
            val dataStr = obj.string("data") ?: return null
            val bytes = runCatching { Base64.getDecoder().decode(dataStr) }.getOrNull() ?: return null
            return OutboxAttachment(media, bytes, obj.string("name"))
        }
    }
}

data class OutboxEntry(
    val id: String = UUID.randomUUID().toString(),
    val sessionId: String,
    val text: String,
    val attachments: List<OutboxAttachment> = emptyList(),
    val requestId: String = UUID.randomUUID().toString(),
    val queuedAt: Double, // epoch milliseconds on this phone
    val failure: String? = null,
    val fileReceipts: List<String> = emptyList(),
    val fileNames: List<String> = emptyList(),
) {
    val payload: JsonObject
        get() = SessionPromptRequest.payload(sessionId, text, requestId, attachments.map { it.draft }, fileReceipts)

    val rowAttachments: List<MessageAttachment>?
        get() = if (attachments.isEmpty()) null else attachments.map { MessageAttachment("", it.mediaType, it.name) }

    val rowFileAttachments: List<MessageAttachment>
        get() = fileReceipts.mapIndexed { index, _ ->
            MessageAttachment("", "application/octet-stream", fileNames.getOrNull(index) ?: "file")
        }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("sessionId", sessionId)
        put("text", text)
        put("attachments", JsonArray(attachments.map { it.toJson() }))
        put("requestId", requestId)
        put("queuedAt", queuedAt)
        failure?.let { put("failure", it) }
        if (fileReceipts.isNotEmpty()) put("fileReceipts", JsonArray(fileReceipts.map { JsonPrimitive(it) }))
        if (fileNames.isNotEmpty()) put("fileNames", JsonArray(fileNames.map { JsonPrimitive(it) }))
    }

    companion object {
        fun fromJson(obj: JsonObject): OutboxEntry? {
            val session = obj.string("sessionId")?.takeIf { it.isNotEmpty() } ?: return null
            val queuedAt = obj["queuedAt"].let { (it as? JsonPrimitive)?.content?.toDoubleOrNull() } ?: return null
            val attachments = obj.array("attachments")?.mapNotNull { (it as? JsonObject)?.let(OutboxAttachment::fromJson) }.orEmpty()
            return OutboxEntry(
                id = obj.string("id") ?: UUID.randomUUID().toString(),
                sessionId = session,
                text = obj.string("text") ?: "",
                attachments = attachments,
                requestId = obj.string("requestId") ?: UUID.randomUUID().toString(),
                queuedAt = queuedAt,
                failure = obj.string("failure"),
                fileReceipts = obj.array("fileReceipts")?.mapNotNull { it.stringOrNull }.orEmpty(),
                fileNames = obj.array("fileNames")?.mapNotNull { it.stringOrNull }.orEmpty(),
            )
        }
    }
}

object WireSize {
    fun text(bytes: Long): String = when {
        bytes < 1_000L -> "${bytes} B"
        bytes < 1_000_000L -> String.format(Locale.US, "%.0f KB", bytes / 1_000.0)
        else -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    }

    fun tokens(count: Long): String = SessionStrings.tokens(count)
}
