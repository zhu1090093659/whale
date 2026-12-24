import Foundation

public struct OutboxAttachment: Sendable, Equatable, Codable {
  public let mediaType: String
  public let data: Data
  public let name: String?
  public init(mediaType: String, data: Data, name: String? = nil) {
    self.mediaType = mediaType; self.data = data; self.name = name
  }
  public var draft: DraftAttachment { DraftAttachment(mediaType: mediaType, data: data, name: name) }
}

public struct OutboxEntry: Identifiable, Sendable, Equatable, Codable {
  public let id: String
  public let sessionID: String
  public let text: String
  public let attachments: [OutboxAttachment]
  public let requestID: String
  public let queuedAt: Double
  public var failure: String?
  public init(
    id: String = UUID().uuidString,
    sessionID: String,
    text: String,
    attachments: [OutboxAttachment] = [],
    requestID: String = UUID().uuidString,
    queuedAt: Double,
    failure: String? = nil
  ) {
    self.id = id; self.sessionID = sessionID; self.text = text; self.attachments = attachments
    self.requestID = requestID; self.queuedAt = queuedAt; self.failure = failure
  }
  public var payload: JSONValue {
    SessionPromptRequest.payload(
      sessionID: sessionID, text: text, requestID: requestID, attachments: attachments.map(\.draft)
    )
  }
  public var rowAttachments: [MessageAttachment]? {
    guard !attachments.isEmpty else { return nil }
    return attachments.map { MessageAttachment(attachmentID: "", mediaType: $0.mediaType, name: $0.name) }
  }
}
