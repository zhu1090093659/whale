import Foundation

public struct SessionQueueItem: Sendable, Equatable, Identifiable {
  public let itemID: String
  public let placement: String
  public let text: String
  public let content: [JSONValue]
  public let rpcId: String?
  public init(itemID: String, placement: String, text: String, content: [JSONValue] = [], rpcId: String? = nil) {
    self.itemID = itemID; self.placement = placement; self.text = text; self.content = content
    self.rpcId = rpcId
  }
  public var id: String { itemID }
}

public struct SessionQueueSnapshot: Sendable, Equatable {
  public let sessionID: String
  public let running: Bool
  public let cursor: Int
  public let items: [SessionQueueItem]
  public init(sessionID: String, running: Bool, cursor: Int, items: [SessionQueueItem]) {
    self.sessionID = sessionID; self.running = running; self.cursor = cursor; self.items = items
  }
  public static func request(sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID)]) }
  public static func parse(_ payload: JSONValue) -> SessionQueueSnapshot? {
    guard let sessionID = payload.nonEmpty("sessionId") else { return nil }
    var items: [SessionQueueItem] = []
    for row in payload.array("items") {
      // The host also queues next-step context such as background-job completion notices.
      guard row.string("placement") != "context", items.count < 500, let itemID = row.nonEmpty("itemId") else { continue }
      let blocks = row.array("content")
      let fallbackText = blocks.compactMap { $0.string("text") }.joined(separator: "\n")
      items.append(SessionQueueItem(
        itemID: itemID, placement: row.string("placement") ?? "queued",
        text: row.string("text") ?? fallbackText, content: blocks, rpcId: row.nonEmpty("rpcId")))
    }
    return SessionQueueSnapshot(
      sessionID: sessionID, running: payload.bool("running") ?? false,
      cursor: payload.int("cursor") ?? 0, items: items)
  }
}

public enum QueueUpdateAction: Sendable, Equatable {
  case edit(text: String), remove, steer
  public var wireAction: String {
    switch self { case .edit: return "edit"; case .remove: return "remove"; case .steer: return "steer" }
  }
  public func payload(sessionID: String, itemID: String) -> JSONValue? {
    guard !sessionID.isEmpty, !itemID.isEmpty else { return nil }
    var obj: [String: JSONValue] = [
      "sessionId": .string(sessionID), "itemId": .string(itemID), "action": .string(wireAction),
    ]
    if case .edit(let text) = self {
      guard !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
            text.utf8.count <= 65_536 else { return nil }
      obj["text"] = .string(text)
    }
    return .object(obj)
  }
}
