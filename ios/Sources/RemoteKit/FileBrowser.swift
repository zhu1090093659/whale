import Foundation
import Observation

public enum WorkspaceFileMethod {
  public static let capability = ProtocolV1.filesReadCapability
  public static let list = ProtocolV1.Method.filesList
  public static let read = ProtocolV1.Method.filesRead
  public static let stat = ProtocolV1.Method.filesStat
  public static let readBytes = ProtocolV1.Method.filesReadBytes
  public static let search = ProtocolV1.Method.filesSearch
  public static let unavailable = ProtocolV1.Code.filesUnavailable
  public static let notText = "workspace-file/not-text"
  public static let notFound = "workspace-file/not-found"
  public static let notDirectory = "workspace-file/not-directory"
  public static let outsideWorkspace = "workspace-file/outside-workspace"
}

public enum WorkspacePath {
  public static func isAbsolute(_ path: String) -> Bool {
    if path.hasPrefix("/") || path.hasPrefix("\\") { return true }
    let scalars = Array(path.unicodeScalars)
    return scalars.count >= 3 && CharacterSet.letters.contains(scalars[0])
      && scalars[1] == ":" && (scalars[2] == "/" || scalars[2] == "\\")
  }

  public static func normalized(_ path: String) -> String {
    let replaced = path.replacingOccurrences(of: "\\", with: "/")
    if replaced.count > 1, replaced.allSatisfy({ $0 == "/" }) { return "/" }
    return replaced
  }

  private static func trimmedTrailingSlashes(_ path: String) -> String {
    var p = normalized(path)
    if p.hasPrefix("//") {
      // Preserve UNC prefix //server/share while trimming trailing slashes only.
      while p.hasSuffix("/") && p.count > 1 { p.removeLast() }
      return p
    }
    while p.hasSuffix("/") && p.count > 1 { p.removeLast() }
    if p.hasSuffix(":"), p.count == 2 { p.append("/") }
    return p
  }

  public static func join(parent: String, child: String) -> String {
    let cleanChild = normalized(child).trimmingCharacters(in: CharacterSet(charactersIn: "/"))
    let p = trimmedTrailingSlashes(parent)
    if p == "/" { return "/" + cleanChild }
    if p.hasSuffix("/") { return p + cleanChild }
    return p + "/" + cleanChild
  }

  public static func parent(of path: String) -> String? {
    let p = trimmedTrailingSlashes(path)
    if p == "/" || p.count == 3 && p.hasSuffix(":/") { return nil }
    guard let lastSlash = p.lastIndex(of: "/") else { return nil }
    let head = String(p[..<lastSlash])
    if head.isEmpty { return "/" }
    if head.count == 2, head.hasSuffix(":") { return head + "/" }
    return head
  }

  public static func lastComponent(of path: String) -> String {
    let p = trimmedTrailingSlashes(path)
    guard let lastSlash = p.lastIndex(of: "/") else { return p }
    return String(p[p.index(after: lastSlash)...])
  }

  public static func isDescendantOrSame(root: String, candidate: String) -> Bool {
    let r = trimmedTrailingSlashes(root)
    let c = trimmedTrailingSlashes(candidate)
    if r == c { return true }
    let prefix = r.hasSuffix("/") ? r : r + "/"
    return c.hasPrefix(prefix)
  }

  public static func breadcrumbs(root: String?, current: String) -> [(label: String, path: String)] {
    guard let root, isDescendantOrSame(root: root, candidate: current) else {
      let parentPath = parent(of: current) ?? normalized(current)
      return [(label: lastComponent(of: current).isEmpty ? "/" : lastComponent(of: current), path: parentPath)]
    }
    let base = trimmedTrailingSlashes(root)
    var result: [(String, String)] = [(label: lastComponent(of: base).isEmpty ? "/" : lastComponent(of: base), path: base)]
    if base != normalized(current) {
      var cursor = base.hasSuffix("/") ? base : base + "/"
      let tailStart = normalized(current).index(normalized(current).startIndex, offsetBy: cursor.count)
      let relative = String(normalized(current)[tailStart...])
      for part in relative.split(separator: "/") {
        cursor = join(parent: cursor, child: String(part))
        result.append((label: String(part), path: cursor))
      }
    }
    return result.map { (label: $0.0, path: $0.1) }
  }

  /// Host bridge requires a non-empty absolute path; root directories use the session workspace path itself.
  public static func bridgePath(_ path: String) -> String? {
    let n = trimmedTrailingSlashes(path)
    return isAbsolute(n) && !n.isEmpty ? n : nil
  }
}

public struct WorkspaceFileEntry: Sendable, Equatable, Identifiable {
  public let name: String
  public let type: String
  public let size: Int?
  public var id: String { name }
  public var isDirectory: Bool { type == "directory" }
  public var isFile: Bool { type == "file" }
  public init(name: String, type: String, size: Int? = nil) { self.name = name; self.type = type; self.size = size }
  public func absolutePath(in directory: String) -> String { WorkspacePath.join(parent: directory, child: name) }
  public static func parse(_ json: JSONValue) -> WorkspaceFileEntry? {
    guard let name = json.nonEmpty("name") else { return nil }
    return WorkspaceFileEntry(name: name, type: json.string("type") ?? "other", size: json.intFromNumber("size"))
  }
}

public struct WorkspaceDirectoryListing: Sendable, Equatable {
  public let path: String
  public let entries: [WorkspaceFileEntry]
  public let truncated: Bool
  public static func parse(_ json: JSONValue) -> WorkspaceDirectoryListing? {
    guard let path = json.string("path"), json["entries"]?.arrayValue != nil else { return nil }
    return WorkspaceDirectoryListing(
      path: path, entries: json.array("entries").compactMap(WorkspaceFileEntry.parse),
      truncated: json.bool("truncated") == true)
  }
}

public struct WorkspaceTextPage: Sendable, Equatable {
  public let absolutePath: String
  public let version: String
  public let bytes: Int?
  public let offset: Int
  public let text: String
  public let lines: Int
  public let eof: Bool
  public static func parse(_ json: JSONValue) -> WorkspaceTextPage? {
    guard let absolutePath = json.nonEmpty("absolutePath"), let version = json.string("version"),
          let offset = json.intFromNumber("offset"), let text = json.string("text"),
          let lines = json.intFromNumber("lines"), lines >= 0 else { return nil }
    return WorkspaceTextPage(
      absolutePath: absolutePath, version: version, bytes: json.intFromNumber("bytes"),
      offset: offset, text: text, lines: lines, eof: json.bool("eof") == true)
  }
}

public struct WorkspaceBytePage: Sendable, Equatable {
  public let offset: Int
  public let eof: Bool
  public let byteCount: Int
  public let data: Data?
  public static func parse(_ json: JSONValue) -> WorkspaceBytePage? {
    guard let raw = json.string("data") else { return nil }
    let data = Data(base64Encoded: raw)
    return WorkspaceBytePage(
      offset: json.intFromNumber("offset") ?? 0, eof: json.bool("eof") == true,
      byteCount: json.intFromNumber("bytes") ?? data?.count ?? 0, data: data)
  }
}

public struct WorkspaceSearchMatch: Sendable, Equatable, Identifiable {
  public let path: String
  public let type: String
  public var id: String { path }
  public var isDirectory: Bool { type == "directory" }
  public static func parse(_ json: JSONValue) -> WorkspaceSearchMatch? {
    guard let path = json.nonEmpty("path") else { return nil }
    return WorkspaceSearchMatch(path: path, type: json.string("type") ?? "other")
  }
}

public struct WorkspaceSearchPage: Sendable, Equatable {
  public let matches: [WorkspaceSearchMatch]
  public let truncated: Bool
  public let incomplete: Bool
  public static func parse(_ json: JSONValue) -> WorkspaceSearchPage? {
    guard json["matches"]?.arrayValue != nil else { return nil }
    return WorkspaceSearchPage(
      matches: json.array("matches").compactMap(WorkspaceSearchMatch.parse),
      truncated: json.bool("truncated") == true, incomplete: json.bool("incomplete") == true)
  }
}

public enum WorkspaceFilesRequest {
  public static func location(scope: String, path: String, hostId: String? = nil) -> [String: JSONValue] {
    var body: [String: JSONValue] = ["workspaceFileScopeId": .string(scope), "path": .string(path)]
    if let hostId, !hostId.isEmpty { body["hostId"] = .string(hostId) }
    return body
  }
  public static func read(scope: String, path: String, offset: Int, limit: Int) -> JSONValue {
    var body = location(scope: scope, path: path)
    body["offset"] = .int(max(1, offset))
    body["limit"] = .int(max(1, min(20_000, limit)))
    return .object(body)
  }
  public static func readBytes(scope: String, path: String, offset: Int = 0, length: Int = 262_144) -> JSONValue {
    var body = location(scope: scope, path: path)
    body["offset"] = .int(max(0, offset))
    body["length"] = .int(max(1, min(1_048_576, length)))
    return .object(body)
  }
  public static func search(scope: String, directory: String, query: String, excludedPaths: [String] = [], includeHidden: Bool = false, respectGitignore: Bool = true) -> JSONValue {
    var body = location(scope: scope, path: directory)
    body["query"] = .string(query)
    body["excludedPaths"] = .array(Array(excludedPaths.prefix(64)).map { .string($0) })
    body["includeHidden"] = .bool(includeHidden)
    body["respectGitignore"] = .bool(respectGitignore)
    return .object(body)
  }
}

/// Joins consecutive 1-based line windows. Refuses to stitch different file versions or skip missing line ranges.
public struct WorkspaceTextBuffer: Sendable, Equatable {
  public let maxCharacters: Int
  public private(set) var text = ""
  public private(set) var version: String?
  public private(set) var nextOffset = 1
  public private(set) var linesLoaded = 0
  public private(set) var eof = false
  public private(set) var versionChanged = false
  public private(set) var stalled = false
  public private(set) var stoppedByPhoneLimit = false

  public init(maxCharacters: Int = 400_000) { self.maxCharacters = max(1024, maxCharacters) }

  @discardableResult
  public mutating func apply(_ page: WorkspaceTextPage) -> Bool {
    if let version, version != page.version { versionChanged = true; return false }
    if page.offset < nextOffset { return true }
    guard page.offset == nextOffset else { stalled = true; return false }
    version = page.version
    if linesLoaded > 0, page.lines > 0 { text.append("\n") }
    text.append(page.text)
    linesLoaded += page.lines
    nextOffset += page.lines
    if page.eof { eof = true }
    if page.lines == 0, !page.eof { stalled = true }
    if text.count > maxCharacters {
      text = String(text.prefix(maxCharacters))
      stoppedByPhoneLimit = true; eof = true
    }
    return true
  }
}

public func hexPreview(data: Data, maxBytes: Int = 128) -> String {
  let slice = data.prefix(max(0, maxBytes))
  var rows: [String] = []
  for rowStart in stride(from: 0, to: slice.count, by: 16) {
    let end = min(rowStart + 16, slice.count)
    let rowBytes = Array(slice[rowStart..<end])
    let hex = rowBytes.map { String(format: "%02x", $0) }.joined(separator: " ")
    let pad = String(repeating: "   ", count: 16 - rowBytes.count)
    let ascii = String(rowBytes.map { ch in ch >= 32 && ch < 127 ? Character(UnicodeScalar(ch)) : Character(".") })
    rows.append(String(format: "%04x  %@%@ |%@|", rowStart, hex, pad, ascii))
  }
  return rows.joined(separator: "\n")
}

public struct FilePreviewModel: Sendable, Equatable {
  public enum Mode: Sendable, Equatable { case text, binary }
  public let absolutePath: String
  public let name: String
  public var mode: Mode = .text
  public var textBuffer = WorkspaceTextBuffer()
  public var binarySummary: String?
  public var binaryHex: String?
  public var loading = true
  public var loadingMore = false
  public var versionConflict = false
  public var error: String?
  public init(absolutePath: String, name: String) { self.absolutePath = absolutePath; self.name = name }
  public var isMarkdown: Bool {
    mode == .text && ["md", "markdown", "mdown", "mkd", "mkdn"].contains((name as NSString).pathExtension.lowercased())
  }
  public var canLoadMore: Bool { mode == .text && !textBuffer.eof && !textBuffer.stalled && !versionConflict }
}

@MainActor
@Observable
public final class FileBrowserStore {
  public let sessionID: String
  public let pageSize: Int
  public private(set) var availability: OpsAvailability = .unknown
  public private(set) var rootPath: String?
  public private(set) var currentPath = ""
  public private(set) var relativePath = ""
  public private(set) var entries: [WorkspaceFileEntry] = []
  public private(set) var listingTruncated = false
  public private(set) var visibleCount = 50
  public private(set) var loading = false
  public private(set) var errorMessage: String?
  public private(set) var searchResults: [WorkspaceSearchMatch]?
  public private(set) var searchTruncated = false
  public private(set) var searchIncomplete = false
  public private(set) var searching = false
  public private(set) var searchError: String?
  public var searchQuery = ""
  public var includeHidden = false
  public var respectGitignore = true
  public var preview: FilePreviewModel?
  public var rootDraft = ""

  private let transport: any OpsTransport
  private var directoryGeneration = 0
  private var searchGeneration = 0
  private var previewGeneration = 0
  private let previewLineLimit = 400

  public init(transport: any OpsTransport, sessionID: String, rootPath: String? = nil, pageSize: Int = 50) {
    self.transport = transport; self.sessionID = sessionID
    self.pageSize = max(10, min(200, pageSize)); self.visibleCount = max(10, min(200, pageSize))
    if let rootPath, let abs = WorkspacePath.bridgePath(rootPath) {
      self.rootPath = abs; self.currentPath = abs; self.rootDraft = abs
    }
  }

  public var visibleEntries: [WorkspaceFileEntry] { Array(entries.prefix(visibleCount)) }
  public var canShowMore: Bool { visibleCount < entries.count }
  public var breadcrumbs: [(label: String, path: String)] { WorkspacePath.breadcrumbs(root: rootPath, current: currentPath) }

  public func openInitial() async {
    await preflight()
    guard !availability.isUnavailable else { return }
    if rootPath == nil, let abs = WorkspacePath.bridgePath(rootDraft) {
      rootPath = abs; currentPath = abs
    }
    if let rootPath { await loadDirectory(absPath: rootPath) }
  }

  public func openRootFromDraft() async {
    guard let abs = WorkspacePath.bridgePath(rootDraft) else {
      errorMessage = String(localized: "Enter an absolute workspace directory path, e.g. /Users/me/project.")
      return
    }
    rootPath = abs; errorMessage = nil
    await loadDirectory(absPath: abs)
  }

  public func openDirectory(name: String, path: String) async {
    guard let abs = WorkspacePath.bridgePath(path) else { return }
    clearSearch()
    await loadDirectory(absPath: abs)
  }

  public func openBreadcrumb(path: String) async {
    await openDirectory(name: "", path: path)
  }

  public func showMore() { visibleCount += pageSize }

  public func refresh() async {
    if let rootPath, currentPath.isEmpty { await loadDirectory(absPath: rootPath) }
    else if !currentPath.isEmpty { await loadDirectory(absPath: currentPath, silent: true) }
  }

  public func runSearch() async {
    let query = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !query.isEmpty, !currentPath.isEmpty, !availability.isUnavailable else {
      clearSearch(); return
    }
    guard let bridgePath = WorkspacePath.bridgePath(currentPath) else { return }
    searchGeneration &+= 1
    let gen = searchGeneration
    searching = true
    defer { if gen == searchGeneration { searching = false } }
    do {
      let body = try await transport.opsRequest(WorkspaceFileMethod.search, payload: WorkspaceFilesRequest.search(
        scope: sessionID, directory: bridgePath, query: query,
        includeHidden: includeHidden, respectGitignore: respectGitignore))
      guard gen == searchGeneration, let page = WorkspaceSearchPage.parse(body) else { return }
      searchResults = page.matches
      searchTruncated = page.truncated
      searchIncomplete = page.incomplete
      searchError = nil
    } catch {
      guard gen == searchGeneration else { return }
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([WorkspaceFileMethod.unavailable]) {
        availability = .unavailable(info.code ?? WorkspaceFileMethod.unavailable)
      } else {
        searchError = info.message
      }
    }
  }

  public func clearSearch() {
    searchGeneration &+= 1
    searchResults = nil; searchTruncated = false; searchIncomplete = false
    searching = false; searchError = nil
  }

  public func openSearchMatch(_ match: WorkspaceSearchMatch) async {
    let abs = WorkspacePath.join(parent: currentPath, child: match.path)
    if match.isDirectory {
      await openDirectory(name: match.path, path: abs)
    } else {
      await openFile(absolutePath: abs, name: WorkspacePath.lastComponent(of: match.path))
    }
  }

  public func openFile(entry: WorkspaceFileEntry) async {
    await openFile(absolutePath: entry.absolutePath(in: currentPath), name: entry.name)
  }

  public func openFile(absolutePath: String, name: String) async {
    guard let abs = WorkspacePath.bridgePath(absolutePath) else { return }
    previewGeneration &+= 1
    let gen = previewGeneration
    var model = FilePreviewModel(absolutePath: abs, name: name)
    preview = model
    do {
      let body = try await transport.opsRequest(WorkspaceFileMethod.read, payload: WorkspaceFilesRequest.read(
        scope: sessionID, path: abs, offset: 1, limit: previewLineLimit))
      guard gen == previewGeneration, var current = preview else { return }
      guard let page = WorkspaceTextPage.parse(body) else {
        current.loading = false; current.error = "files.read returned an unreadable reply"; preview = current; return
      }
      current.textBuffer.apply(page)
      current.loading = false; current.error = nil
      preview = current
    } catch {
      guard gen == previewGeneration else { return }
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([WorkspaceFileMethod.unavailable]) {
        availability = .unavailable(info.code ?? WorkspaceFileMethod.unavailable)
        preview = nil
      } else if info.code == WorkspaceFileMethod.notText {
        await loadBytePreview(gen: gen)
      } else {
        model.loading = false
        model.error = friendlyMessage(for: info)
        preview = model
      }
    }
  }

  public func loadMorePreview() async {
    guard var current = preview, current.canLoadMore, !current.loadingMore, !current.loading else { return }
    let gen = previewGeneration
    let path = current.absolutePath
    current.loadingMore = true
    preview = current
    defer {
      if gen == previewGeneration, var updated = preview, updated.absolutePath == path {
        updated.loadingMore = false; preview = updated
      }
    }
    do {
      let body = try await transport.opsRequest(WorkspaceFileMethod.read, payload: WorkspaceFilesRequest.read(
        scope: sessionID, path: path, offset: current.textBuffer.nextOffset, limit: previewLineLimit))
      guard gen == previewGeneration, var latest = preview, latest.absolutePath == path else { return }
      guard let page = WorkspaceTextPage.parse(body) else {
        latest.loadingMore = false; latest.error = "files.read returned an unreadable reply"; preview = latest; return
      }
      var merged = latest.textBuffer
      let ok = merged.apply(page)
      latest.textBuffer = merged
      if !ok && merged.versionChanged { latest.versionConflict = true }
      else if !ok { latest.error = String(localized: "Stopped paging because the file page sequence moved.") }
      else { latest.error = nil }
      preview = latest
    } catch {
      guard gen == previewGeneration else { return }
      if var latest = preview {
        let info = OpsErrorInfo.from(error)
        latest.error = friendlyMessage(for: info)
        preview = latest
      }
    }
  }

  public func reloadPreviewFromStart() async {
    guard let current = preview else { return }
    await openFile(absolutePath: current.absolutePath, name: current.name)
  }

  public func showBytePreview() async {
    previewGeneration &+= 1
    let gen = previewGeneration
    await loadBytePreview(gen: gen)
  }

  public func closePreview() { previewGeneration &+= 1; preview = nil }

  private func loadBytePreview(gen: Int) async {
    guard let current = preview, let abs = WorkspacePath.bridgePath(current.absolutePath) else { return }
    var loadingModel = current
    loadingModel.loading = true
    preview = loadingModel
    do {
      let body = try await transport.opsRequest(WorkspaceFileMethod.readBytes, payload: WorkspaceFilesRequest.readBytes(
        scope: sessionID, path: abs, offset: 0, length: 262_144))
      guard gen == previewGeneration, var latest = preview else { return }
      guard let page = WorkspaceBytePage.parse(body), let data = page.data else {
        latest.loading = false; latest.error = "files.readBytes returned no decodable bytes"; preview = latest; return
      }
      latest.loading = false; latest.mode = .binary; latest.error = nil
      latest.binarySummary = String(format: NSLocalizedString("%lld bytes read (first window, eof=%@)", comment: ""), page.byteCount, page.eof ? "yes" : "no")
      latest.binaryHex = hexPreview(data: data, maxBytes: 256)
      preview = latest
    } catch {
      guard gen == previewGeneration, var latest = preview else { return }
      latest.loading = false; latest.error = friendlyMessage(for: OpsErrorInfo.from(error))
      preview = latest
    }
  }

  private func loadDirectory(absPath: String, silent: Bool = false) async {
    guard let bridgePath = WorkspacePath.bridgePath(absPath), !sessionID.isEmpty else {
      errorMessage = String(localized: "An absolute directory path and session are required.")
      return
    }
    await preflight()
    guard !availability.isUnavailable else { return }
    directoryGeneration &+= 1
    let gen = directoryGeneration
    if !silent { loading = true }
    defer { if gen == directoryGeneration && !silent { loading = false } }
    do {
      var body = WorkspaceFilesRequest.location(scope: sessionID, path: bridgePath)
      body["path"] = .string(bridgePath)
      let reply = try await transport.opsRequest(WorkspaceFileMethod.list, payload: .object(body))
      guard gen == directoryGeneration, let listing = WorkspaceDirectoryListing.parse(reply) else { return }
      currentPath = bridgePath
      relativePath = listing.path
      entries = listing.entries
      listingTruncated = listing.truncated
      visibleCount = pageSize
      availability = .available
      errorMessage = nil
    } catch {
      guard gen == directoryGeneration else { return }
      let info = OpsErrorInfo.from(error)
      if info.isCapabilityGap([WorkspaceFileMethod.unavailable]) {
        availability = .unavailable(info.code ?? WorkspaceFileMethod.unavailable)
        errorMessage = nil
      } else {
        errorMessage = friendlyMessage(for: info)
      }
    }
  }

  private func preflight() async {
    if let caps = await transport.opsCapabilities(), !caps.isEmpty, !caps.contains(WorkspaceFileMethod.capability) {
      availability = .unavailable(WorkspaceFileMethod.capability)
    }
  }

  private func friendlyMessage(for info: OpsErrorInfo) -> String {
    switch info.code {
    case WorkspaceFileMethod.notFound: return String(localized: "This entry is no longer there.")
    case WorkspaceFileMethod.notDirectory: return String(localized: "This path is not a directory.")
    case WorkspaceFileMethod.outsideWorkspace: return String(localized: "This path is outside the session workspace roots.")
    case "workspace-file/not-regular-file": return String(localized: "Only regular files can be previewed (symlinks are not followed).")
    default: return "\(info.code.map { "\($0): " } ?? "")\(info.message)"
    }
  }
}
