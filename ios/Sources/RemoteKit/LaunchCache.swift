import Foundation

public enum LaunchCacheScope: String, Codable, CaseIterable, Sendable {
  case roster
  case board
  public var fileName: String { rawValue + ".json" }
}

public struct LaunchCacheEnvelope: Codable, Sendable, Equatable {
  public let version: Int
  public let savedAt: Date
  public let payload: JSONValue
  public init(version: Int = LaunchCache.version, savedAt: Date, payload: JSONValue) {
    self.version = version
    self.savedAt = savedAt
    self.payload = payload
  }
}

public struct LaunchCacheMeta: Codable, Sendable, Equatable {
  public struct Entry: Codable, Sendable, Equatable, Identifiable {
    public let scope: LaunchCacheScope
    public let rows: Int
    public let bytes: Int
    public let savedAt: Date
    public let token: String
    public var id: String { scope.rawValue }
    public init(
      scope: LaunchCacheScope,
      rows: Int,
      bytes: Int,
      savedAt: Date,
      token: String = ""
    ) {
      self.scope = scope
      self.rows = rows
      self.bytes = bytes
      self.savedAt = savedAt
      self.token = token
    }
    private enum CodingKeys: String, CodingKey {
      case scope, rows, bytes, savedAt, token
    }
    public init(from decoder: any Decoder) throws {
      let container = try decoder.container(keyedBy: CodingKeys.self)
      scope = try container.decode(LaunchCacheScope.self, forKey: .scope)
      rows = try container.decode(Int.self, forKey: .rows)
      bytes = try container.decode(Int.self, forKey: .bytes)
      savedAt = try container.decode(Date.self, forKey: .savedAt)
      token = try container.decodeIfPresent(String.self, forKey: .token) ?? ""
    }
  }
  public var entries: [Entry]
  public init(entries: [Entry] = []) {
    self.entries = entries
  }
  public static let empty = LaunchCacheMeta()
  public func entry(_ scope: LaunchCacheScope) -> Entry? {
    entries.first { $0.scope == scope }
  }
  public var isEmpty: Bool { entries.isEmpty }
  public var totalBytes: Int { entries.reduce(0) { $0 + $1.bytes } }
}

public struct LaunchCache: Sendable {
  public static let version = 1
  public let directory: URL
  public init(directory: URL) {
    self.directory = directory
  }
  public static func makeDefault() -> LaunchCache? {
    guard
      let base = try? FileManager.default.url(
        for: .applicationSupportDirectory,
        in: .userDomainMask,
        appropriateFor: nil,
        create: true
      )
    else { return nil }
    return LaunchCache(directory: base.appendingPathComponent("Whale/cache", isDirectory: true))
  }

  // MARK: - One directory per host
  public func forHost(_ hostID: String?) -> LaunchCache {
    guard let hostID, !hostID.isEmpty else { return self }
    let hostDirectory = directory.appendingPathComponent(hostID, isDirectory: true)
    adoptLegacyFiles(into: hostDirectory)
    return LaunchCache(directory: hostDirectory)
  }
  static let adoptionMarkName = ".legacy-adopted"
  private func adoptLegacyFiles(into hostDirectory: URL) {
    let files = FileManager.default
    let mark = directory.appendingPathComponent(Self.adoptionMarkName, isDirectory: false)
    guard !files.fileExists(atPath: mark.path) else { return }
    guard !files.fileExists(atPath: hostDirectory.path) else { return }
    let legacy = LaunchCacheScope.allCases.map(fileURL) + [metaURL]
    guard legacy.contains(where: { files.fileExists(atPath: $0.path) }) else { return }
    guard (try? files.createDirectory(at: hostDirectory, withIntermediateDirectories: true)) != nil
    else { return }
    for file in legacy where files.fileExists(atPath: file.path) {
      try? files.moveItem(
        at: file,
        to: hostDirectory.appendingPathComponent(file.lastPathComponent, isDirectory: false))
    }
    _ = files.createFile(atPath: mark.path, contents: Data())
  }

  // MARK: - Which host a body belongs to
  public static func namesSameHost(_ origin: URL, _ next: URL) -> Bool {
    guard let a = identity(of: origin), let b = identity(of: next) else { return false }
    return a == b
  }
  private static func identity(of url: URL) -> String? {
    guard let scheme = url.scheme?.lowercased(),
          let name = url.host(percentEncoded: false)?.lowercased() else { return nil }
    let explicit = url.port ?? defaultPort(scheme)
    guard let port = explicit else { return nil }
    return "\(scheme)://\(name):\(port)"
  }
  private static func defaultPort(_ scheme: String) -> Int? {
    switch scheme {
    case "ws", "http": return 80
    case "wss", "https": return 443
    default: return nil
    }
  }
  public func fileURL(_ scope: LaunchCacheScope) -> URL {
    directory.appendingPathComponent(scope.fileName, isDirectory: false)
  }
  public var metaURL: URL {
    directory.appendingPathComponent("meta.json", isDirectory: false)
  }

  // MARK: - Reading
  public func read(_ scope: LaunchCacheScope) -> LaunchCacheEnvelope? {
    let url = fileURL(scope)
    guard let data = try? Data(contentsOf: url) else { return nil }
    guard let parsed = JSONValue.parse(data),
          let object = parsed.objectValue,
          let version = object["version"]?.intValue,
          let savedAtSeconds = object["savedAt"]?.doubleValue,
          let payload = object["payload"]
    else {
      drop(url)
      return nil
    }
    guard version == Self.version else {
      drop(url)
      return nil
    }
    return LaunchCacheEnvelope(
      version: version,
      savedAt: Date(timeIntervalSinceReferenceDate: savedAtSeconds),
      payload: payload
    )
  }
  public func payload(_ scope: LaunchCacheScope) -> JSONValue? {
    read(scope)?.payload
  }
  public func token(_ scope: LaunchCacheScope) -> String? {
    guard let token = meta().entry(scope)?.token, !token.isEmpty else { return nil }
    return token
  }
  public func meta() -> LaunchCacheMeta {
    guard let data = try? Data(contentsOf: metaURL),
          let stored = try? JSONDecoder().decode(LaunchCacheMeta.self, from: data)
    else { return .empty }
    let present = stored.entries.compactMap { entry -> LaunchCacheMeta.Entry? in
      guard let attributes = try? FileManager.default.attributesOfItem(atPath: fileURL(entry.scope).path),
            let size = attributes[.size] as? Int
      else { return nil }
      return LaunchCacheMeta.Entry(
        scope: entry.scope,
        rows: entry.rows,
        bytes: size,
        savedAt: entry.savedAt,
        token: entry.token
      )
    }
    return LaunchCacheMeta(entries: present)
  }

  // MARK: - Writing
  @discardableResult
  public func writeReturningBytes(
    _ scope: LaunchCacheScope,
    payload: JSONValue,
    rows: Int,
    token: String = "",
    savedAt: Date = Date()
  ) -> Int? {
    let envelopeJSON: JSONValue = .object([
      "version": .int(Self.version),
      "savedAt": .double(savedAt.timeIntervalSinceReferenceDate),
      "payload": payload,
    ])
    guard let encoded = try? envelopeJSON.encodeUTF8(sortedKeys: false) else { return nil }
    // CE-14 (RK-11): serialize read-modify-write of body + meta.json per directory.
    return LaunchCacheDirectoryLocks.withLock(for: directory) {
      do {
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try writeAtomically(encoded, to: fileURL(scope))
        var meta = meta()
        meta.entries.removeAll { $0.scope == scope }
        meta.entries.append(
          LaunchCacheMeta.Entry(
            scope: scope,
            rows: rows,
            bytes: encoded.count,
            savedAt: savedAt,
            token: token
          )
        )
        meta.entries.sort { $0.scope.rawValue < $1.scope.rawValue }
        try writeAtomically(try JSONEncoder().encode(meta), to: metaURL)
        return encoded.count
      } catch {
        return nil
      }
    }
  }
  @discardableResult
  public func write(
    _ scope: LaunchCacheScope,
    payload: JSONValue,
    rows: Int,
    token: String = "",
    savedAt: Date = Date()
  ) -> Bool {
    writeReturningBytes(scope, payload: payload, rows: rows, token: token, savedAt: savedAt) != nil
  }
  @discardableResult
  public func clear() -> LaunchCacheMeta {
    LaunchCacheDirectoryLocks.withLock(for: directory) {
      for scope in LaunchCacheScope.allCases { drop(fileURL(scope)) }
      drop(metaURL)
      return .empty
    }
  }

  // MARK: - Internals
  private func writeAtomically(_ data: Data, to url: URL) throws {
    let temp = url.deletingLastPathComponent()
      .appendingPathComponent(url.lastPathComponent + ".\(UUID().uuidString).tmp", isDirectory: false)
    do {
      try data.write(to: temp, options: [])
      if FileManager.default.fileExists(atPath: url.path) {
        _ = try FileManager.default.replaceItemAt(url, withItemAt: temp)
      } else {
        try FileManager.default.moveItem(at: temp, to: url)
      }
    } catch {
      try? FileManager.default.removeItem(at: temp)
      throw error
    }
  }
  private func drop(_ url: URL) {
    try? FileManager.default.removeItem(at: url)
  }
}

private final class LaunchCacheDirectoryLocks: @unchecked Sendable {
  static let shared = LaunchCacheDirectoryLocks()
  private let tableLock = NSLock()
  private var locks: [String: NSLock] = [:]
  static func withLock<T>(for directory: URL, _ body: () -> T) -> T {
    shared.runLocked(for: directory, body)
  }
  private func runLocked<T>(for directory: URL, _ body: () -> T) -> T {
    let key = directory.standardizedFileURL.path
    let dirLock: NSLock = {
      tableLock.lock()
      defer { tableLock.unlock() }
      if let existing = locks[key] { return existing }
      let created = NSLock()
      locks[key] = created
      return created
    }()
    dirLock.lock()
    defer { dirLock.unlock() }
    return body()
  }
}
