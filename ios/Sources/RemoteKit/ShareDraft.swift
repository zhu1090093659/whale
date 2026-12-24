import Foundation
import UniformTypeIdentifiers

public struct ShareDraft: Codable, Equatable, Sendable {
  public static let schemaVersion = 1
  public static let directoryName = "share-drafts"
  public static let fileNameSuffix = ".json"
  public let version: Int
  public let id: String
  public let createdAt: Double
  public let sessionID: String
  public let url: String?
  public let text: String?
  public let images: [Image]
  public struct Image: Codable, Equatable, Sendable {
    public let fileName: String
    public let uti: String
    public let byteSize: Int
    public init(fileName: String, uti: String, byteSize: Int) {
      self.fileName = fileName; self.uti = uti; self.byteSize = byteSize
    }
  }
  public init(id: String, createdAt: Double, sessionID: String, url: String?, text: String?, images: [Image]) {
    self.version = Self.schemaVersion; self.id = id; self.createdAt = createdAt
    self.sessionID = sessionID; self.url = url; self.text = text; self.images = images
  }
}

public struct ShareDraftStore: Sendable {
  public enum Failure: Error, Equatable, Sendable {
    case containerUnavailable(String)
    case stageFailed(String)
    case writeFailed(String)
    case readFailed(String)
    case decodeFailed(String)
    case unsupportedVersion(found: Int, expected: Int)
    init(_ error: AppGroupJSONError) {
      switch error {
      case .containerUnavailable(let id): self = .containerUnavailable(id)
      case .writeFailed(let msg): self = .writeFailed(msg)
      case .readFailed(let msg): self = .readFailed(msg)
      case .decodeFailed(let msg): self = .decodeFailed(msg)
      case .unsupportedVersion(let f, let e): self = .unsupportedVersion(found: f, expected: e)
      }
    }
  }
  public static let maximumImages = 4
  public static let maximumAge: TimeInterval = 24 * 60 * 60
  public static let maximumDeliveryAge: TimeInterval = 60 * 60
  private let backing: AppGroupJSONStore<ShareDraft>
  public var groupID: String { backing.groupID }
  public var directoryURL: URL? { backing.directoryURL }
  public init(groupID: String = SharedSnapshot.appGroupID) {
    backing = AppGroupJSONStore(groupID: groupID, subdirectory: ShareDraft.directoryName)
  }
  public init(directory: URL) {
    backing = AppGroupJSONStore(directory: directory, subdirectory: ShareDraft.directoryName)
  }
  public init(groupID: String, container: @escaping @Sendable () -> URL?) {
    backing = AppGroupJSONStore(groupID: groupID, subdirectory: ShareDraft.directoryName, container: container)
  }
  public func fileURL(draftID: String) -> URL? { backing.fileURL(named: draftID + ShareDraft.fileNameSuffix) }
  public func stageImage(at source: URL, uti: String) throws -> ShareDraft.Image {
    guard let directory = directoryURL else { throw Failure.containerUnavailable(groupID) }
    do { try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true) }
    catch { throw Failure.stageFailed(String(describing: error)) }
    let name = UUID().uuidString.lowercased() + "." + (UTType(uti)?.preferredFilenameExtension ?? "image")
    let destination = directory.appendingPathComponent(name)
    do { try FileManager.default.copyItem(at: source, to: destination) }
    catch {
      try? FileManager.default.removeItem(at: destination)
      throw Failure.stageFailed(String(describing: error))
    }
    let size = ((try? FileManager.default.attributesOfItem(atPath: destination.path))?[.size] as? NSNumber)?.intValue ?? 0
    return ShareDraft.Image(fileName: name, uti: uti, byteSize: size)
  }
  public static func encoded(_ draft: ShareDraft) throws -> Data {
    do { return try AppGroupJSONStore<ShareDraft>.encode(draft) }
    catch let error as AppGroupJSONError { throw Failure(error) }
  }
  @discardableResult
  public func write(sessionID: String, url: String?, text: String?, images: [ShareDraft.Image]) throws -> String {
    let id = UUID().uuidString.lowercased()
    let draft = ShareDraft(id: id, createdAt: Date().timeIntervalSince1970 * 1000, sessionID: sessionID, url: url, text: text, images: images)
    do {
      try backing.write(draft, fileName: id + ShareDraft.fileNameSuffix, stagingName: ".\(id).tmp")
      return id
    } catch let error as AppGroupJSONError { throw Failure(error) }
  }
  public func read(draftID: String) throws -> ShareDraft? {
    do {
      return try backing.read(fileName: draftID + ShareDraft.fileNameSuffix, expectedVersion: ShareDraft.schemaVersion, version: \.version)
    } catch let error as AppGroupJSONError { throw Failure(error) }
  }
  public static func isExpired(_ draft: ShareDraft, now: Date = Date()) -> Bool {
    now.timeIntervalSince1970 - draft.createdAt / 1000 > maximumDeliveryAge
  }
  public func prune(now: Date = Date()) {
    guard let directory = directoryURL,
          let entries = try? FileManager.default.contentsOfDirectory(at: directory, includingPropertiesForKeys: [.contentModificationDateKey])
    else { return }
    for entry in entries {
      guard let modified = (try? entry.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate,
            now.timeIntervalSince(modified) > Self.maximumAge
      else { continue }
      try? FileManager.default.removeItem(at: entry)
    }
  }
}
