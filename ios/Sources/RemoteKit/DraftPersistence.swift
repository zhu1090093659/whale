import Foundation

public struct StoredComposerDraft: Codable, Sendable, Equatable {
  public let text: String
  public let updatedAt: TimeInterval
  public init(text: String, updatedAt: TimeInterval) { self.text = text; self.updatedAt = updatedAt }
}

public final class DraftStore: @unchecked Sendable {
  public static let defaultsKey = "dev.dsh.whale.composerDrafts.v1"
  public static let maxEntries = 200
  public static let maxDraftCharacters = 65_536
  private let defaults: UserDefaults
  private let lock = NSLock()

  public init(defaults: UserDefaults = .standard) { self.defaults = defaults }

  public static func storageKey(hostID: String, sessionID: String) -> String { hostID + "\n" + sessionID }

  public func load(hostID: String, sessionID: String) -> String {
    guard !hostID.isEmpty, !sessionID.isEmpty else { return "" }
    lock.lock(); defer { lock.unlock() }
    return readMapLocked()[Self.storageKey(hostID: hostID, sessionID: sessionID)]?.text ?? ""
  }

  public func save(_ text: String, hostID: String, sessionID: String, at date: Date = Date()) {
    guard !hostID.isEmpty, !sessionID.isEmpty else { return }
    lock.lock(); defer { lock.unlock() }
    var map = readMapLocked()
    let key = Self.storageKey(hostID: hostID, sessionID: sessionID)
    if text.isEmpty {
      map.removeValue(forKey: key)
    } else {
      let stored = text.count > Self.maxDraftCharacters ? String(text.prefix(Self.maxDraftCharacters)) : text
      map[key] = StoredComposerDraft(text: stored, updatedAt: date.timeIntervalSince1970)
    }
    writeMapLocked(map)
  }

  public func clear(hostID: String, sessionID: String) {
    save("", hostID: hostID, sessionID: sessionID)
  }

  public func entryCount() -> Int {
    lock.lock(); defer { lock.unlock() }
    return readMapLocked().count
  }

  private func readMapLocked() -> [String: StoredComposerDraft] {
    guard let data = defaults.data(forKey: Self.defaultsKey) else { return [:] }
    return (try? JSONDecoder().decode([String: StoredComposerDraft].self, from: data)) ?? [:]
  }

  private func writeMapLocked(_ map: [String: StoredComposerDraft]) {
    var pruned = map
    if map.count > Self.maxEntries {
      let keep = Set(map.sorted { $0.value.updatedAt > $1.value.updatedAt }.prefix(Self.maxEntries).map(\.key))
      pruned = map.filter { keep.contains($0.key) }
    }
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys]
    guard let data = try? encoder.encode(pruned) else { return }
    defaults.set(data, forKey: Self.defaultsKey)
  }
}
