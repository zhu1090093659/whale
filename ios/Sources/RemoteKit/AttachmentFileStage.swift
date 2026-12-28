import Foundation

public struct PendingFileAttachment: Sendable, Equatable, Identifiable {
  public let id: UUID
  public let name: String
  public let mediaType: String
  public let data: Data
  public init(id: UUID = UUID(), name: String, mediaType: String, data: Data) {
    self.id = id; self.name = name; self.mediaType = mediaType; self.data = data
  }
  public var byteSize: Int { data.count }
  public var base64Bytes: Int { ((data.count + 2) / 3) * 4 }
  public var base64Text: String { data.base64EncodedString() }
}

public struct FileStageReceipt: Sendable, Equatable {
  public let receiptID: String
  public let attachmentID: String?
  public let name: String?
  public let bytes: Int?
  public init(receiptID: String, attachmentID: String? = nil, name: String? = nil, bytes: Int? = nil) {
    self.receiptID = receiptID; self.attachmentID = attachmentID; self.name = name; self.bytes = bytes
  }
  public static func parse(_ payload: JSONValue) -> FileStageReceipt? {
    guard let id = payload.nonEmpty("receiptId") else { return nil }
    let file = payload["file"]
    return FileStageReceipt(
      receiptID: id, attachmentID: file?.nonEmpty("attachmentId"),
      name: file?.string("name"), bytes: file?.int("bytes"))
  }
}

public enum FileAttachmentError: Error, Sendable, Equatable, LocalizedError {
  case emptyFile
  case invalidName
  case overSizeLimit
  case tooManyFiles
  case capabilityMissing
  case unsupportedOnSubagent
  case offlineNeedsConnection

  public var errorDescription: String? {
    switch self {
    case .emptyFile: return String(localized: "That file is empty. Pick a non-empty file.")
    case .invalidName: return String(localized: "That file name cannot be sent to the host.")
    case .overSizeLimit: return String(localized: "That file is too large. Files must fit within 6 MB of base64 each.")
    case .tooManyFiles: return String(localized: "Up to 16 files can be sent in one message.")
    case .capabilityMissing: return String(localized: "This host does not support file attachments yet.")
    case .unsupportedOnSubagent: return String(localized: "Subagent sessions accept text and image parts only, not file receipts.")
    case .offlineNeedsConnection: return String(localized: "File attachments need a connection so the host can stage them before sending.")
    }
  }
}

public enum FileAttachmentLimits {
  public static let maxBase64Bytes = 6 * 1024 * 1024
  public static let maxRawBytes = (maxBase64Bytes / 4) * 3
  public static let maxCount = 16
  public static let maxNameCharacters = 255

  public static func cleanName(_ raw: String) -> String {
    let normalized = raw.replacingOccurrences(of: "\\", with: "/")
    let base = normalized.split(separator: "/").last.map(String.init) ?? normalized
    let trimmed = base.trimmingCharacters(in: .whitespacesAndNewlines)
    return trimmed.isEmpty ? "file" : String(trimmed.prefix(maxNameCharacters))
  }

  public static func validate(name: String, data: Data) -> FileAttachmentError? {
    if data.isEmpty { return .emptyFile }
    let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
    if trimmed.isEmpty || name.count > maxNameCharacters ||
       name.unicodeScalars.contains(where: { CharacterSet.controlCharacters.contains($0) }) {
      return .invalidName
    }
    if ((data.count + 2) / 3) * 4 > maxBase64Bytes { return .overSizeLimit }
    return nil
  }
}
