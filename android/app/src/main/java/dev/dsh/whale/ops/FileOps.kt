package dev.dsh.whale.ops

import dev.dsh.whale.core.int
import dev.dsh.whale.core.long
import dev.dsh.whale.core.string
import dev.dsh.whale.core.array
import dev.dsh.whale.core.bool
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object FileOpsLimits {
    const val READ_MAX_LINES = 20_000
    const val PREVIEW_PAGE_LINES = 500
    const val READ_BYTES_DEFAULT = 262_144
    const val READ_BYTES_MAX = 1_048_576
    const val PREVIEW_MAX_CHARS = 400_000
    const val PREVIEW_MAX_BINARY_BYTES = 1_048_576
    const val HEX_DISPLAY_BYTES = 4_096
    const val SEARCH_MAX_EXCLUSIONS = 64
}

object WorkspacePath {
    fun isAbsolute(path: String): Boolean {
        if (path.startsWith("/") || path.startsWith("\\")) return true
        return path.length >= 3 && path[0].isLetter() && path[1] == ':' && (path[2] == '/' || path[2] == '\\')
    }

    fun normalize(path: String): String {
        val replaced = path.replace('\\', '/')
        if (replaced.length > 1 && replaced.all { it == '/' }) return "/"
        return replaced
    }

    private fun trimTrailing(path: String): String {
        var p = normalize(path)
        while (p.length > 1 && p.endsWith("/")) {
            if (p.startsWith("//") && p.count { it == '/' } == 2) break
            p = p.dropLast(1)
        }
        if (p.endsWith(":") && p.length == 2) p += "/"
        return p
    }

    fun join(parent: String, child: String): String {
        val cleanChild = normalize(child).trim('/')
        val p = trimTrailing(parent)
        return when {
            cleanChild.isEmpty() -> p
            p == "/" -> "/$cleanChild"
            p.endsWith("/") -> p + cleanChild
            else -> "$p/$cleanChild"
        }
    }

    fun parent(of: String): String? {
        val p = trimTrailing(of)
        if (p == "/" || (p.length == 3 && p.endsWith(":/"))) return null
        val lastSlash = p.lastIndexOf('/')
        if (lastSlash < 0) return null
        val head = p.substring(0, lastSlash)
        if (head.isEmpty()) return "/"
        if (head.length == 2 && head.endsWith(":")) return "$head/"
        return head
    }

    fun lastComponent(of: String): String {
        val p = trimTrailing(of)
        val idx = p.lastIndexOf('/')
        return if (idx < 0) p else p.substring(idx + 1)
    }

    fun isDescendantOrSame(root: String, candidate: String): Boolean {
        val r = trimTrailing(root)
        val c = trimTrailing(candidate)
        if (r == c) return true
        val prefix = if (r.endsWith("/")) r else "$r/"
        return c.startsWith(prefix)
    }

    fun breadcrumbs(root: String, current: String): List<Pair<String, String>> {
        val base = trimTrailing(root)
        val cur = trimTrailing(current)
        if (!isDescendantOrSame(base, cur)) return listOf((lastComponent(cur).ifEmpty { "/" }) to cur)
        val result = mutableListOf<Pair<String, String>>()
        result.add((lastComponent(base).ifEmpty { "/" }) to base)
        if (base != cur) {
            val rel = if (base.endsWith("/")) cur.removePrefix(base) else cur.removePrefix("$base/")
            var cursor = if (base.endsWith("/")) base else "$base/"
            for (part in rel.split("/").filter { it.isNotEmpty() }) {
                cursor = join(cursor, part)
                result.add(part to cursor)
            }
        }
        return result
    }
}

data class WorkspaceFileEntry(
    val name: String,
    val type: String,
    val size: Long? = null,
) {
    val isDirectory: Boolean get() = type == "directory"
    val isFile: Boolean get() = type == "file"
    fun absolutePath(inDirectory: String): String = WorkspacePath.join(inDirectory, name)

    companion object {
        fun parse(json: JsonObject): WorkspaceFileEntry? {
            val name = json.string("name")?.takeIf { it.isNotEmpty() } ?: return null
            return WorkspaceFileEntry(name, json.string("type") ?: "other", json.long("size"))
        }

        fun sortForDisplay(entries: List<WorkspaceFileEntry>): List<WorkspaceFileEntry> =
            entries.sortedWith(compareByDescending<WorkspaceFileEntry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }
}

data class WorkspaceDirectoryListing(
    val path: String,
    val entries: List<WorkspaceFileEntry>,
    val truncated: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): WorkspaceDirectoryListing? {
            val path = json.string("path") ?: return null
            val raw = json.array("entries") ?: return null
            return WorkspaceDirectoryListing(
                path = path,
                entries = raw.mapNotNull { (it as? JsonObject)?.let(WorkspaceFileEntry::parse) },
                truncated = json.bool("truncated") == true,
            )
        }
    }
}

data class WorkspaceFileStat(
    val absolutePath: String,
    val version: String,
    val bytes: Long?,
) {
    companion object {
        fun parse(json: JsonObject): WorkspaceFileStat? {
            val abs = json.string("absolutePath")?.takeIf { it.isNotEmpty() } ?: return null
            val version = json.string("version") ?: return null
            return WorkspaceFileStat(abs, version, json.long("bytes"))
        }
    }
}

data class WorkspaceTextPage(
    val absolutePath: String,
    val version: String,
    val bytes: Long?,
    val offset: Int,
    val text: String,
    val lines: Int,
    val eof: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): WorkspaceTextPage? {
            val abs = json.string("absolutePath")?.takeIf { it.isNotEmpty() } ?: return null
            val version = json.string("version") ?: return null
            val offset = json.int("offset") ?: return null
            val text = json.string("text") ?: return null
            val lines = json.int("lines") ?: return null
            if (lines < 0) return null
            return WorkspaceTextPage(abs, version, json.long("bytes"), offset, text, lines, json.bool("eof") == true)
        }
    }
}

data class WorkspaceBytePage(
    val offset: Long,
    val eof: Boolean,
    val byteCount: Long,
    val data: ByteArray?,
) {
    companion object {
        fun parse(json: JsonObject): WorkspaceBytePage? {
            val raw = json.string("data") ?: return null
            val data = runCatching { Base64.getDecoder().decode(raw) }.getOrNull() ?: return null
            return WorkspaceBytePage(
                offset = json.long("offset") ?: 0L, eof = json.bool("eof") == true,
                byteCount = json.long("bytes") ?: data.size.toLong(), data = data,
            )
        }
    }
}

data class WorkspaceSearchMatch(
    val path: String,
    val type: String,
) {
    val isDirectory: Boolean get() = type == "directory"

    companion object {
        fun parse(json: JsonObject): WorkspaceSearchMatch? {
            val path = json.string("path")?.takeIf { it.isNotEmpty() } ?: return null
            return WorkspaceSearchMatch(path, json.string("type") ?: "other")
        }
    }
}

data class WorkspaceSearchPage(
    val matches: List<WorkspaceSearchMatch>,
    val truncated: Boolean,
    val incomplete: Boolean,
) {
    companion object {
        fun parse(json: JsonObject): WorkspaceSearchPage? {
            val raw = json.array("matches") ?: return null
            return WorkspaceSearchPage(
                matches = raw.mapNotNull { (it as? JsonObject)?.let(WorkspaceSearchMatch::parse) },
                truncated = json.bool("truncated") == true, incomplete = json.bool("incomplete") == true,
            )
        }
    }
}

object WorkspaceFilesRequest {
    fun location(scope: String, path: String, hostId: String? = null): MutableMap<String, kotlinx.serialization.json.JsonElement> =
        mutableMapOf<String, kotlinx.serialization.json.JsonElement>(
            "workspaceFileScopeId" to JsonPrimitive(scope),
            "path" to JsonPrimitive(path),
        ).apply { if (!hostId.isNullOrEmpty()) put("hostId", JsonPrimitive(hostId)) }

    fun list(scope: String, path: String, hostId: String? = null): JsonObject = JsonObject(location(scope, path, hostId))
    fun stat(scope: String, path: String, hostId: String? = null): JsonObject = JsonObject(location(scope, path, hostId))

    fun read(scope: String, path: String, offset: Int, limit: Int = FileOpsLimits.PREVIEW_PAGE_LINES, hostId: String? = null): JsonObject =
        JsonObject(location(scope, path, hostId).apply {
            put("offset", JsonPrimitive(offset.coerceAtLeast(1)))
            put("limit", JsonPrimitive(limit.coerceIn(1, FileOpsLimits.READ_MAX_LINES)))
        })

    fun readBytes(scope: String, path: String, offset: Long = 0L, length: Int = FileOpsLimits.READ_BYTES_DEFAULT, hostId: String? = null): JsonObject =
        JsonObject(location(scope, path, hostId).apply {
            put("offset", JsonPrimitive(offset.coerceAtLeast(0L)))
            put("length", JsonPrimitive(length.coerceIn(1, FileOpsLimits.READ_BYTES_MAX)))
        })

    fun search(
        scope: String, directory: String, query: String,
        excludedPaths: List<String> = emptyList(), includeHidden: Boolean = false, respectGitignore: Boolean = true, hostId: String? = null,
    ): JsonObject = JsonObject(location(scope, directory, hostId).apply {
        put("query", JsonPrimitive(query.trim()))
        put("excludedPaths", JsonArrayBuild(excludedPaths.take(FileOpsLimits.SEARCH_MAX_EXCLUSIONS)))
        put("includeHidden", JsonPrimitive(includeHidden))
        put("respectGitignore", JsonPrimitive(respectGitignore))
    })

    private fun JsonArrayBuild(list: List<String>) = kotlinx.serialization.json.JsonArray(list.map { JsonPrimitive(it) })
}

/** Joins 1-based line windows; refuses stitching across file version changes or missing line ranges. */
class WorkspaceTextBuffer(private val maxCharacters: Int = FileOpsLimits.PREVIEW_MAX_CHARS) {
    var text: String = ""
        private set
    var version: String? = null
        private set
    var nextOffset: Int = 1
        private set
    var linesLoaded: Int = 0
        private set
    var eof: Boolean = false
        private set
    var versionChanged: Boolean = false
        private set
    var stalled: Boolean = false
        private set
    var stoppedByPhoneLimit: Boolean = false
        private set

    val effectiveMaxCharacters: Int = maxCharacters.coerceAtLeast(1024)

    fun apply(page: WorkspaceTextPage): Boolean {
        val knownVersion = version
        if (knownVersion != null && knownVersion != page.version) {
            versionChanged = true
            return false
        }
        if (page.offset < nextOffset) return true
        if (page.offset != nextOffset) {
            stalled = true
            return false
        }
        version = page.version
        if (linesLoaded > 0 && page.lines > 0) text += "\n"
        text += page.text
        linesLoaded += page.lines
        nextOffset += page.lines
        if (page.eof) eof = true
        if (page.lines == 0 && !page.eof) stalled = true
        if (text.length > effectiveMaxCharacters) {
            var end = effectiveMaxCharacters
            if (end > 0 && Character.isHighSurrogate(text[end - 1])) end--
            text = text.substring(0, end)
            stoppedByPhoneLimit = true
            eof = true
        }
        return true
    }
}

fun hexPreview(data: ByteArray, maxBytes: Int = 128): String {
    val slice = data.take(maxBytes.coerceAtLeast(0))
    val rows = mutableListOf<String>()
    var rowStart = 0
    while (rowStart < slice.size) {
        val end = minOf(rowStart + 16, slice.size)
        val rowBytes = slice.subList(rowStart, end)
        val hex = rowBytes.joinToString(" ") { byte -> (byte.toInt() and 0xFF).toString(16).padStart(2, '0') }
        val pad = "   ".repeat(16 - rowBytes.size)
        val ascii = buildString {
            for (b in rowBytes) {
                val v = b.toInt() and 0xFF
                append(if (v in 32..126) v.toChar() else '.')
            }
        }
        rows.add(rowStart.toString(16).padStart(4, '0') + "  $hex$pad |$ascii|")
        rowStart += 16
    }
    return rows.joinToString("\n")
}

enum class FilePreviewMode { TEXT, BINARY }

data class FilePreviewState(
    val path: String,
    val name: String,
    val mode: FilePreviewMode = FilePreviewMode.TEXT,
    val text: String = "",
    val linesLoaded: Int = 0,
    val nextLineOffset: Int = 1,
    val eof: Boolean = false,
    val version: String? = null,
    val versionChanged: Boolean = false,
    val stalled: Boolean = false,
    val phoneLimitReached: Boolean = false,
    val binaryBytes: ByteArray = ByteArray(0),
    val binaryEof: Boolean = false,
    val hexText: String = "",
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    val errorMessage: String? = null,
) {
    val isMarkdown: Boolean get() = mode == FilePreviewMode.TEXT &&
        name.substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "mdown", "mkd", "mkdn")
    val canLoadMore: Boolean get() = mode == FilePreviewMode.TEXT && !loading && !loadingMore && !eof &&
        !versionChanged && !stalled && !phoneLimitReached && version != null
}

data class FileOpsState(
    val availability: OpsAvailability = OpsAvailability.Unknown,
    val scopeId: String? = null,
    val rootPath: String? = null,
    val currentPath: String? = null,
    val relativePath: String = "",
    val entries: List<WorkspaceFileEntry> = emptyList(),
    val directoryTruncated: Boolean = false,
    val directoryLoading: Boolean = false,
    val errorMessage: String? = null,
    val searchQuery: String = "",
    val searchActive: Boolean = false,
    val searchedPath: String? = null,
    val searchMatches: List<WorkspaceSearchMatch> = emptyList(),
    val searchTruncated: Boolean = false,
    val searchIncomplete: Boolean = false,
    val searchLoading: Boolean = false,
    val includeHidden: Boolean = false,
    val respectGitignore: Boolean = true,
    val preview: FilePreviewState? = null,
) {
    val breadcrumbs: List<Pair<String, String>>
        get() {
            val root = rootPath ?: return emptyList()
            val cur = currentPath ?: root
            return WorkspacePath.breadcrumbs(root, cur)
        }
}

/** Read-only workspace file browser + preview store. Always passes workspaceFileScopeId = sessionId. */
class FileOpsStore(internal val transport: OpsTransport, previewSessionId: String? = null) {
    private val lock = Any()
    private var dirGen = 0L
    private var searchGen = 0L
    private var previewGen = 0L
    private var textBuffer = WorkspaceTextBuffer()

    private val _state = MutableStateFlow(FileOpsState(scopeId = previewSessionId))
    val state: StateFlow<FileOpsState> = _state.asStateFlow()

    fun preflight(): Boolean {
        val caps = transport.capabilities.value
        if (caps.isNotEmpty() && OpsCapability.FILES_READ !in caps) {
            _state.update { it.copy(availability = OpsAvailability.Unavailable(OpsCapability.FILES_READ), directoryLoading = false) }
            return false
        }
        if (_state.value.availability !is OpsAvailability.Unavailable) {
            _state.update { it.copy(availability = OpsAvailability.Available) }
        }
        return !_state.value.availability.isUnavailable
    }

    /** Opens scope with an absolute root directory (session cwd). Uses files.stat to canonicalize when possible. */
    suspend fun openScope(sessionId: String, initialAbsolutePath: String, hostId: String? = null) {
        if (sessionId.isBlank() || !WorkspacePath.isAbsolute(initialAbsolutePath)) {
            _state.update { it.copy(errorMessage = "An absolute directory path and a session scope are required.") }
            return
        }
        if (!preflight()) return
        val cleanScope = sessionId.trim()
        val generation = synchronized(lock) { searchGen++; previewGen++; ++dirGen }
        val requested = WorkspacePath.join(initialAbsolutePath, "")
        _state.update {
            it.copy(
                scopeId = cleanScope, rootPath = requested, currentPath = requested, relativePath = "",
                entries = emptyList(), directoryLoading = true, directoryTruncated = false, errorMessage = null,
                searchedPath = null, searchTruncated = false, searchIncomplete = false,
                searchQuery = "", searchActive = false, searchMatches = emptyList(), searchLoading = false, preview = null,
            )
        }
        val canonical = resolveCanonicalPath(cleanScope, requested, hostId) ?: requested
        synchronized(lock) {
            if (generation != dirGen) return
            _state.update { it.copy(rootPath = canonical, currentPath = canonical) }
        }
        listDirectory(canonical, hostId = hostId)
    }

    private suspend fun resolveCanonicalPath(scope: String, path: String, hostId: String?): String? {
        return try {
            val stat = transport.request(OpsMethod.FILES_STAT, WorkspaceFilesRequest.stat(scope, path, hostId))
            WorkspaceFileStat.parse(stat)?.absolutePath
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun listDirectory(path: String? = null, hostId: String? = null) {
        val s = _state.value
        val scope = s.scopeId ?: return
        val target = path ?: s.currentPath ?: s.rootPath ?: return
        if (!preflight()) return
        if (s.searchActive) clearSearch()
        val gen = synchronized(lock) { ++dirGen }
        _state.update { it.copy(directoryLoading = true, errorMessage = null) }
        try {
            val body = transport.request(OpsMethod.FILES_LIST, WorkspaceFilesRequest.list(scope, target, hostId))
            val listing = WorkspaceDirectoryListing.parse(body)
            synchronized(lock) {
                if (gen != dirGen) return
                if (listing == null) {
                    _state.update { it.copy(directoryLoading = false, errorMessage = "files.list: unreadable reply") }
                    return
                }
                _state.update { cur ->
                    cur.copy(
                        currentPath = target, relativePath = listing.path,
                        entries = WorkspaceFileEntry.sortForDisplay(listing.entries),
                        directoryTruncated = listing.truncated, directoryLoading = false,
                        availability = OpsAvailability.Available, errorMessage = null,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (gen != dirGen) return
                val info = OpsErrorInfo.from(e)
                if (info.isCapabilityGap(OpsCode.FILES_UNAVAILABLE)) {
                    _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.FILES_UNAVAILABLE), directoryLoading = false, errorMessage = null) }
                } else {
                    _state.update { it.copy(directoryLoading = false, errorMessage = formatFileError(info)) }
                }
            }
        }
    }

    suspend fun openEntry(entry: WorkspaceFileEntry) {
        val cur = _state.value.currentPath ?: return
        val target = entry.absolutePath(cur)
        if (entry.isDirectory) {
            clearSearch()
            _state.update { it.copy(preview = null) }
            listDirectory(target)
        } else if (entry.isFile) {
            openPreview(target, entry.name)
        } else {
            _state.update { it.copy(errorMessage = "Only regular files and directories can be opened.") }
        }
    }

    suspend fun goUp(hostId: String? = null) {
        val s = _state.value
        val current = s.currentPath ?: return
        val root = s.rootPath ?: current
        val parent = WorkspacePath.parent(current)
        if (parent != null && WorkspacePath.isDescendantOrSame(root, parent)) {
            listDirectory(parent, hostId = hostId)
        }
    }

    suspend fun openBreadcrumb(path: String) {
        listDirectory(path)
    }

    suspend fun setSearchOptions(includeHidden: Boolean = _state.value.includeHidden, respectGitignore: Boolean = _state.value.respectGitignore) {
        _state.update { it.copy(includeHidden = includeHidden, respectGitignore = respectGitignore) }
        if (_state.value.searchActive && _state.value.searchQuery.isNotBlank()) search(_state.value.searchQuery)
    }

    suspend fun search(query: String) {
        val s = _state.value
        val scope = s.scopeId ?: return
        val dir = s.currentPath ?: s.rootPath ?: return
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            clearSearch()
            return
        }
        if (!preflight()) return
        val gen = synchronized(lock) { ++searchGen }
        _state.update { it.copy(searchLoading = true, searchActive = true, searchQuery = trimmed, errorMessage = null) }
        try {
            val body = transport.request(
                OpsMethod.FILES_SEARCH,
                WorkspaceFilesRequest.search(
                    scope = scope, directory = dir, query = trimmed,
                    includeHidden = s.includeHidden, respectGitignore = s.respectGitignore,
                ),
            )
            val page = WorkspaceSearchPage.parse(body)
            synchronized(lock) {
                if (gen != searchGen) return
                if (page == null) {
                    _state.update { it.copy(searchLoading = false, errorMessage = "files.search: unreadable reply") }
                    return
                }
                _state.update {
                    it.copy(
                        searchLoading = false, searchActive = true, searchQuery = trimmed, searchedPath = dir,
                        searchMatches = page.matches, searchTruncated = page.truncated, searchIncomplete = page.incomplete,
                        availability = OpsAvailability.Available, errorMessage = null,
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (gen != searchGen) return
                val info = OpsErrorInfo.from(e)
                if (info.isCapabilityGap(OpsCode.FILES_UNAVAILABLE)) {
                    _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.FILES_UNAVAILABLE), searchLoading = false, searchActive = false) }
                } else {
                    _state.update { it.copy(searchLoading = false, searchActive = false, errorMessage = formatFileError(info)) }
                }
            }
        }
    }

    fun clearSearch() {
        synchronized(lock) { searchGen++ }
        _state.update { it.copy(searchQuery = "", searchActive = false, searchedPath = null, searchMatches = emptyList(), searchLoading = false, searchTruncated = false, searchIncomplete = false) }
    }

    suspend fun openSearchMatch(match: WorkspaceSearchMatch) {
        val base = _state.value.searchedPath ?: _state.value.currentPath ?: return
        val abs = WorkspacePath.join(base, match.path)
        if (match.isDirectory) {
            clearSearch()
            _state.update { it.copy(preview = null) }
            listDirectory(abs)
        } else {
            openPreview(abs, WorkspacePath.lastComponent(match.path))
        }
    }

    suspend fun openPreview(path: String, name: String = WorkspacePath.lastComponent(path)) {
        val scope = _state.value.scopeId ?: return
        if (!preflight()) return
        val gen = synchronized(lock) {
            previewGen++
            textBuffer = WorkspaceTextBuffer()
            previewGen
        }
        _state.update {
            it.copy(preview = FilePreviewState(path = path, name = name, loading = true))
        }
        try {
            val body = transport.request(OpsMethod.FILES_READ, WorkspaceFilesRequest.read(scope, path, offset = 1, limit = FileOpsLimits.PREVIEW_PAGE_LINES))
            val page = WorkspaceTextPage.parse(body)
            synchronized(lock) { if (gen != previewGen) return }
            if (page == null) {
                _state.update { cur -> cur.copy(preview = cur.preview?.copy(loading = false, errorMessage = "files.read: unreadable reply")) }
                return
            }
            synchronized(lock) {
                if (gen != previewGen) return
                textBuffer.apply(page)
                _state.update { cur -> cur.copy(preview = cur.preview?.fromBuffer(textBuffer, loading = false)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val info = OpsErrorInfo.from(e)
            synchronized(lock) { if (gen != previewGen) return }
            if (info.code == OpsCode.FILE_NOT_TEXT || info.code == OpsCode.FILE_NOT_REGULAR) {
                openBinaryPreview(scope, path, gen)
            } else if (info.isCapabilityGap(OpsCode.FILES_UNAVAILABLE)) {
                _state.update { it.copy(availability = OpsAvailability.Unavailable(info.code ?: OpsCode.FILES_UNAVAILABLE), preview = null) }
            } else {
                synchronized(lock) {
                    if (gen != previewGen) return
                    _state.update { cur -> cur.copy(preview = cur.preview?.copy(loading = false, errorMessage = formatFileError(info))) }
                }
            }
        }
    }

    private suspend fun openBinaryPreview(scope: String, path: String, gen: Long) {
        val collected = ByteArrayOutputStream()
        try {
            var offset = 0L
            var eof = false
            while (!eof && collected.size() < FileOpsLimits.PREVIEW_MAX_BINARY_BYTES) {
                val body = transport.request(
                    OpsMethod.FILES_READ_BYTES,
                    WorkspaceFilesRequest.readBytes(scope, path, offset = offset, length = FileOpsLimits.READ_BYTES_DEFAULT),
                )
                val page = WorkspaceBytePage.parse(body) ?: break
                val bytes = page.data ?: ByteArray(0)
                val room = FileOpsLimits.PREVIEW_MAX_BINARY_BYTES - collected.size()
                val toWrite = minOf(bytes.size, room)
                if (toWrite > 0) collected.write(bytes, 0, toWrite)
                offset += toWrite
                eof = page.eof || bytes.isEmpty() || toWrite < bytes.size
            }
            val all = collected.toByteArray()
            synchronized(lock) {
                if (gen != previewGen) return
                val capped = all.size >= FileOpsLimits.PREVIEW_MAX_BINARY_BYTES && !eof
                _state.update { cur ->
                    cur.copy(
                        preview = cur.preview?.copy(
                            mode = FilePreviewMode.BINARY, loading = false,
                            binaryBytes = all, binaryEof = eof || !capped, phoneLimitReached = capped,
                            hexText = hexPreview(all, FileOpsLimits.HEX_DISPLAY_BYTES),
                            errorMessage = null,
                        )
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (gen != previewGen) return
                _state.update { cur -> cur.copy(preview = cur.preview?.copy(mode = FilePreviewMode.BINARY, loading = false, errorMessage = formatFileError(OpsErrorInfo.from(e)))) }
            }
        }
    }

    suspend fun loadMorePreview() {
        val preview = _state.value.preview ?: return
        if (!preview.canLoadMore) return
        val scope = _state.value.scopeId ?: return
        val gen = synchronized(lock) { previewGen }
        _state.update { cur -> cur.copy(preview = cur.preview?.copy(loadingMore = true)) }
        try {
            val body = transport.request(
                OpsMethod.FILES_READ,
                WorkspaceFilesRequest.read(scope, preview.path, offset = preview.nextLineOffset, limit = FileOpsLimits.PREVIEW_PAGE_LINES),
            )
            val page = WorkspaceTextPage.parse(body)
            synchronized(lock) {
                if (gen != previewGen) return
                if (page == null) {
                    _state.update { it.copy(preview = it.preview?.copy(loadingMore = false, errorMessage = "files.read: unreadable reply")) }
                    return
                }
                textBuffer.apply(page)
                _state.update { cur -> cur.copy(preview = cur.preview?.fromBuffer(textBuffer, loadingMore = false)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            synchronized(lock) {
                if (gen != previewGen) return
                _state.update { cur -> cur.copy(preview = cur.preview?.copy(loadingMore = false, errorMessage = formatFileError(OpsErrorInfo.from(e)))) }
            }
        }
    }

    fun closePreview() {
        synchronized(lock) { previewGen++ }
        _state.update { it.copy(preview = null) }
    }

    fun clearError() { _state.update { it.copy(errorMessage = null) } }

    private fun FilePreviewState.fromBuffer(buffer: WorkspaceTextBuffer, loading: Boolean = this.loading, loadingMore: Boolean = this.loadingMore): FilePreviewState =
        copy(
            mode = FilePreviewMode.TEXT, text = buffer.text, linesLoaded = buffer.linesLoaded, nextLineOffset = buffer.nextOffset,
            eof = buffer.eof, version = buffer.version, versionChanged = buffer.versionChanged, stalled = buffer.stalled,
            phoneLimitReached = buffer.stoppedByPhoneLimit, loading = loading, loadingMore = loadingMore, errorMessage = null,
        )

    private fun formatFileError(info: OpsErrorInfo): String = when (info.code) {
        OpsCode.FILE_NOT_FOUND -> "This entry is no longer on the host."
        OpsCode.FILE_NOT_DIRECTORY -> "This path is not a directory."
        OpsCode.FILE_OUTSIDE_WORKSPACE -> "This path is outside the session workspace roots."
        OpsCode.FILE_NOT_TEXT -> "This file is binary; showing hex preview."
        OpsCode.SNAPSHOT_TOO_LARGE -> "This entry is too large to preview in one frame."
        else -> "${info.code?.let { "$it: " } ?: ""}${info.message}"
    }
}
