import Foundation

enum AppGroupJSONError: Error {
  case containerUnavailable(String)
  case writeFailed(String)
  case readFailed(String)
  case decodeFailed(String)
  case unsupportedVersion(found: Int, expected: Int)
}

struct AppGroupJSONStore<T: Codable & Sendable>: Sendable {
  let groupID: String
  let subdirectory: String?
  private let resolveContainer: @Sendable () -> URL?
  init(groupID: String = SharedSnapshot.appGroupID, subdirectory: String? = nil) {
    self.groupID = groupID; self.subdirectory = subdirectory
    self.resolveContainer = { FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: groupID) }
  }
  init(directory: URL, subdirectory: String? = nil) {
    self.groupID = SharedSnapshot.appGroupID; self.subdirectory = subdirectory
    self.resolveContainer = { directory }
  }
  init(groupID: String, subdirectory: String? = nil, container: @escaping @Sendable () -> URL?) {
    self.groupID = groupID; self.subdirectory = subdirectory; self.resolveContainer = container
  }
  var directoryURL: URL? {
    guard let base = resolveContainer() else { return nil }
    return subdirectory.map { base.appendingPathComponent($0) } ?? base
  }
  func fileURL(named fileName: String) -> URL? { directoryURL?.appendingPathComponent(fileName) }
  static func encode(_ value: T) throws -> Data {
    let encoder = JSONEncoder()
    encoder.outputFormatting = [.sortedKeys, .withoutEscapingSlashes]
    do { return try encoder.encode(value) }
    catch { throw AppGroupJSONError.writeFailed(String(describing: error)) }
  }
  func write(_ value: T, fileName: String, stagingName: String) throws {
    guard let directory = directoryURL else { throw AppGroupJSONError.containerUnavailable(groupID) }
    let data = try Self.encode(value)
    let destination = directory.appendingPathComponent(fileName)
    let staging = directory.appendingPathComponent(stagingName)
    do {
      try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
      try data.write(to: staging, options: [])
    } catch { throw AppGroupJSONError.writeFailed(String(describing: error)) }
    guard rename(staging.path, destination.path) == 0 else {
      let reason = String(cString: strerror(errno))
      try? FileManager.default.removeItem(at: staging)
      throw AppGroupJSONError.writeFailed("rename onto \(fileName) failed: \(reason)")
    }
  }
  func read(fileName: String, expectedVersion: Int, version: (T) -> Int) throws -> T? {
    guard let directory = directoryURL else { throw AppGroupJSONError.containerUnavailable(groupID) }
    let file = directory.appendingPathComponent(fileName)
    guard FileManager.default.fileExists(atPath: file.path) else { return nil }
    let data: Data
    do { data = try Data(contentsOf: file) }
    catch { throw AppGroupJSONError.readFailed(String(describing: error)) }
    let value: T
    do { value = try JSONDecoder().decode(T.self, from: data) }
    catch { throw AppGroupJSONError.decodeFailed(String(describing: error)) }
    let found = version(value)
    guard found == expectedVersion else {
      throw AppGroupJSONError.unsupportedVersion(found: found, expected: expectedVersion)
    }
    return value
  }
}
