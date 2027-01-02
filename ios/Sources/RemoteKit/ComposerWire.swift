import Foundation

// MARK: - session.permissions (§10.3)
public struct PermissionPreset: Sendable, Equatable, Identifiable {
  public let id, name: String
  public let description: String?
  public init(id: String, name: String, description: String? = nil) { self.id = id; self.name = name; self.description = description }
}

public struct PermissionCurrent: Sendable, Equatable {
  public let id, name: String
  public let sandbox, approval: String?
  public init(id: String, name: String, sandbox: String? = nil, approval: String? = nil) {
    self.id = id; self.name = name; self.sandbox = sandbox; self.approval = approval
  }
  public var isCustom: Bool { id == SessionPermissions.customID }
  public var displayName: String {
    let trimmed = name.trimmingCharacters(in: .whitespaces)
    if !trimmed.isEmpty, !isCustom { return trimmed }
    let knobs = [sandbox, approval].compactMap { $0 }.filter { !$0.isEmpty }
    return knobs.isEmpty ? (trimmed.isEmpty ? "custom" : trimmed) : knobs.joined(separator: " / ")
  }
}

public struct SessionPermissions: Sendable, Equatable {
  public static let customID = "custom"
  public let current: PermissionCurrent
  public let options: [PermissionPreset]
  public let custom: Bool
  public init(current: PermissionCurrent, options: [PermissionPreset], custom: Bool) {
    self.current = current; self.options = options; self.custom = custom
  }
  public static func request(sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID)]) }
  public static func setRequest(sessionID: String, id: String) -> JSONValue { .object(["sessionId": .string(sessionID), "id": .string(id)]) }
  public static func parse(_ payload: JSONValue) -> SessionPermissions? {
    guard let current = parseCurrent(payload) else { return nil }
    let options = payload.array("options").compactMap { row -> PermissionPreset? in
      guard let id = row.nonEmpty("id") else { return nil }
      return PermissionPreset(id: id, name: row.string("name") ?? id, description: row.string("description"))
    }
    return SessionPermissions(current: current, options: options, custom: payload.bool("custom") ?? current.isCustom)
  }
  public static func parseCurrent(_ payload: JSONValue) -> PermissionCurrent? {
    guard let block = payload["current"], let id = block.nonEmpty("id") else { return nil }
    return PermissionCurrent(id: id, name: block.string("name") ?? id, sandbox: block.string("sandbox"), approval: block.string("approval"))
  }
}

// MARK: - session.models (§10.4)
public struct ReasoningEffort: Sendable, Equatable, Identifiable {
  public let id, name: String
  public let description: String?
  public init(id: String, name: String, description: String? = nil) { self.id = id; self.name = name; self.description = description }
}

public struct ModelReasoning: Sendable, Equatable {
  public let efforts: [ReasoningEffort]
  public let defaultEffort: String?
  public init(efforts: [ReasoningEffort], defaultEffort: String? = nil) { self.efforts = efforts; self.defaultEffort = defaultEffort }
  public func name(of id: String) -> String? { efforts.first { $0.id == id }?.name }
}

public struct ModelChoice: Sendable, Equatable, Identifiable {
  public let id, name: String
  public let description, preferredEffort: String?
  public let reasoning: ModelReasoning?
  public init(id: String, name: String, description: String? = nil, reasoning: ModelReasoning? = nil, preferredEffort: String? = nil) {
    self.id = id; self.name = name; self.description = description; self.reasoning = reasoning; self.preferredEffort = preferredEffort
  }
  public var shortName: String { id.split(separator: "/").last.map(String.init) ?? id }
}

public struct ModelProviderGroup: Sendable, Equatable, Identifiable {
  public let id, name: String
  public let models: [ModelChoice]
  public init(id: String, name: String, models: [ModelChoice]) { self.id = id; self.name = name; self.models = models }
  static func parseList(_ rawGroups: [JSONValue], includeChoiceExtras: Bool) -> [ModelProviderGroup] {
    rawGroups.map { group in
      let models = group.array("models").compactMap { row -> ModelChoice? in
        guard let id = row.nonEmpty("id") else { return nil }
        let reasoning = row["reasoning"].map { block in
          let efforts = block.array("efforts").compactMap { effort -> ReasoningEffort? in
            guard let effortID = effort.nonEmpty("id") else { return nil }
            return ReasoningEffort(
              id: effortID, name: effort.string("name") ?? effortID,
              description: includeChoiceExtras ? effort.string("description") : nil)
          }
          return ModelReasoning(efforts: efforts, defaultEffort: block.string("defaultEffort"))
        }
        return ModelChoice(
          id: id, name: row.string("name") ?? id, description: row.string("description"),
          reasoning: reasoning, preferredEffort: includeChoiceExtras ? row.string("preferredEffort") : nil)
      }
      let groupID = group.string("id") ?? group.string("name") ?? ""
      return ModelProviderGroup(id: groupID, name: group.string("name") ?? groupID, models: models)
    }
  }
}

public struct ModelLoadFailure: Sendable, Equatable, Identifiable {
  public let id, name, message: String
  public init(id: String, name: String, message: String) { self.id = id; self.name = name; self.message = message }
}

public struct ModelRef: Sendable, Equatable {
  public let provider, model: String
  public init(provider: String, model: String) { self.provider = provider; self.model = model }
}

public struct ModelSelection: Sendable, Equatable {
  public let provider, model: String
  public let reasoningEffort: String?
  public init(provider: String, model: String, reasoningEffort: String? = nil) {
    self.provider = provider; self.model = model; self.reasoningEffort = reasoningEffort
  }
  public var shortName: String { model.split(separator: "/").last.map(String.init) ?? model }
  public static func parse(_ payload: JSONValue) -> ModelSelection? {
    guard let b = payload["current"], let provider = b.nonEmpty("provider"), let model = b.nonEmpty("model") else { return nil }
    return ModelSelection(provider: provider, model: model, reasoningEffort: b.string("reasoningEffort"))
  }
}

public struct ModelCatalog: Sendable, Equatable {
  public let current: ModelSelection
  public let fallback: ModelRef?
  public let groups: [ModelProviderGroup]
  public let failures: [ModelLoadFailure]
  public init(current: ModelSelection, fallback: ModelRef? = nil, groups: [ModelProviderGroup] = [], failures: [ModelLoadFailure] = []) {
    self.current = current; self.fallback = fallback; self.groups = groups; self.failures = failures
  }
  public static func request(sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID)]) }
  public static func setRequest(sessionID: String, provider: String, model: String, effort: String?) -> JSONValue {
    var payload: [String: JSONValue] = ["sessionId": .string(sessionID), "provider": .string(provider), "model": .string(model)]
    if let effort, !effort.isEmpty { payload["effort"] = .string(effort) }
    return .object(payload)
  }
  public static let setEffortMethod = "session.setEffort"
  public static func setEffortRequest(sessionID: String, provider: String, model: String, effort: String) -> JSONValue {
    .object(["sessionId": .string(sessionID), "provider": .string(provider), "model": .string(model), "effort": .string(effort)])
  }
  public static func parse(_ payload: JSONValue) -> ModelCatalog? {
    guard let current = ModelSelection.parse(payload) else { return nil }
    let fallback = payload["default"].flatMap { b -> ModelRef? in
      guard let p = b.string("provider"), let m = b.string("model") else { return nil }
      return ModelRef(provider: p, model: m)
    }
    let groups = ModelProviderGroup.parseList(payload.array("groups"), includeChoiceExtras: true)
    let failures = payload.array("failures").compactMap { row -> ModelLoadFailure? in
      guard let id = row.nonEmpty("id") else { return nil }
      return ModelLoadFailure(id: id, name: row.string("name") ?? id, message: row.string("message") ?? "")
    }
    return ModelCatalog(current: current, fallback: fallback, groups: groups, failures: failures)
  }
  public var currentChoice: ModelChoice? { choice(provider: current.provider, model: current.model) }
  public func choice(provider: String, model: String) -> ModelChoice? {
    groups.first(where: { $0.id == provider })?.models.first(where: { $0.id == model })
      ?? groups.flatMap(\.models).first { $0.id == model }
  }
  public func reasoning(provider: String, model: String) -> ModelReasoning? { choice(provider: provider, model: model)?.reasoning }
  public var currentEffortName: String? {
    guard let effort = current.reasoningEffort, !effort.isEmpty else { return nil }
    return reasoning(provider: current.provider, model: current.model)?.name(of: effort) ?? effort
  }
  public func preferredEffort(provider: String, model: String) -> String? { choice(provider: provider, model: model)?.preferredEffort }
  public func rememberedEffort(provider: String, model: String) -> String? {
    guard let remembered = preferredEffort(provider: provider, model: model),
          let ladder = reasoning(provider: provider, model: model),
          ladder.efforts.contains(where: { $0.id == remembered }) else { return nil }
    return remembered
  }
  public func isCurrent(provider: String, model: String) -> Bool { current.provider == provider && current.model == model }
  public func replacingPreferredEffort(provider: String, model: String, effort: String) -> ModelCatalog {
    let inNamedGroup = groups.contains { $0.id == provider }
    var wrote = false
    let moved = groups.map { group -> ModelProviderGroup in
      guard !wrote, !inNamedGroup || group.id == provider else { return group }
      let models = group.models.map { choice -> ModelChoice in
        guard !wrote, choice.id == model else { return choice }
        wrote = true
        return ModelChoice(id: choice.id, name: choice.name, description: choice.description, reasoning: choice.reasoning, preferredEffort: effort)
      }
      return ModelProviderGroup(id: group.id, name: group.name, models: models)
    }
    let rows = wrote ? moved : groups
    guard isCurrent(provider: provider, model: model) else {
      return wrote ? ModelCatalog(current: current, fallback: fallback, groups: rows, failures: failures) : self
    }
    return ModelCatalog(
      current: ModelSelection(provider: current.provider, model: current.model, reasoningEffort: effort),
      fallback: fallback, groups: rows, failures: failures)
  }
  public static func applyingEffortAnswer(_ payload: JSONValue, to catalog: ModelCatalog) -> ModelCatalog? {
    guard let echoed = ModelSelection.parse(payload), let saved = payload["saved"],
          let provider = saved.nonEmpty("provider"), let model = saved.nonEmpty("model"), let effort = saved.nonEmpty("effort")
    else { return nil }
    let written = catalog.replacingPreferredEffort(provider: provider, model: model, effort: effort)
    return ModelCatalog(current: echoed, fallback: written.fallback, groups: written.groups, failures: written.failures)
  }
}

// MARK: - usage (§10.1)
public struct TokenUsage: Sendable, Equatable, Codable {
  public let inputTokens, outputTokens, totalTokens, cacheReadTokens, cacheWriteTokens, reasoningTokens: Int?
  public init(
    inputTokens: Int? = nil, outputTokens: Int? = nil, totalTokens: Int? = nil,
    cacheReadTokens: Int? = nil, cacheWriteTokens: Int? = nil, reasoningTokens: Int? = nil
  ) {
    self.inputTokens = inputTokens; self.outputTokens = outputTokens; self.totalTokens = totalTokens
    self.cacheReadTokens = cacheReadTokens; self.cacheWriteTokens = cacheWriteTokens; self.reasoningTokens = reasoningTokens
  }
  public var isEmpty: Bool {
    [inputTokens, outputTokens, totalTokens, cacheReadTokens, cacheWriteTokens, reasoningTokens].allSatisfy { $0 == nil }
  }
  public var countedTotal: Int? {
    if let totalTokens { return totalTokens }
    guard let inputTokens, let outputTokens else { return nil }
    return inputTokens + outputTokens
  }
  public var promptSide: Int? {
    let parts = [inputTokens, cacheReadTokens, cacheWriteTokens].compactMap { $0 }
    return parts.isEmpty ? nil : parts.reduce(0, +)
  }
  public static func parse(_ p: JSONValue) -> TokenUsage {
    TokenUsage(
      inputTokens: p.int("inputTokens"), outputTokens: p.int("outputTokens"), totalTokens: p.int("totalTokens"),
      cacheReadTokens: p.int("cacheReadTokens"), cacheWriteTokens: p.int("cacheWriteTokens"), reasoningTokens: p.int("reasoningTokens"))
  }
}

public struct UsageUpdate: Sendable, Equatable {
  public let usage: TokenUsage
  public let turn, step: Int?
  public let timing: StepTiming?
  public init(usage: TokenUsage, turn: Int? = nil, step: Int? = nil, timing: StepTiming? = nil) {
    self.usage = usage; self.turn = turn; self.step = step; self.timing = timing
  }
  public static func parse(_ payload: JSONValue) -> UsageUpdate? {
    guard let block = payload["usage"] else { return nil }
    let usage = TokenUsage.parse(block)
    return usage.isEmpty ? nil : UsageUpdate(usage: usage, turn: payload.int("turn"), step: payload.int("step"))
  }
}

public struct UsageTotals: Sendable, Equatable {
  public private(set) var turn, step, cumulativeTokens, cacheReadTokens, promptTokens, outputTokens, contextTokens, lastTotal: Int?
  public private(set) var turnCount = 0, stepCount = 0, decodeTokens = 0
  public private(set) var decodeMilliseconds: Double = 0
  private var seenTurns: Set<Int> = []
  public init() {}
  public var isEmpty: Bool { cumulativeTokens == nil && contextTokens == nil && turn == nil && step == nil }
  public mutating func fold(_ update: UsageUpdate) {
    if let v = update.turn { turn = v; if seenTurns.insert(v).inserted { turnCount = seenTurns.count } }
    if let v = update.step { step = v; stepCount += 1 }
    if let timing = update.timing, let written = update.usage.outputTokens {
      decodeMilliseconds += timing.decodeMilliseconds; decodeTokens += written
    }
    if let total = update.usage.countedTotal { cumulativeTokens = (cumulativeTokens ?? 0) + total; lastTotal = total }
    if let cache = update.usage.cacheReadTokens { cacheReadTokens = (cacheReadTokens ?? 0) + cache }
    if let prompt = update.usage.promptSide { contextTokens = prompt; promptTokens = (promptTokens ?? 0) + prompt }
    if let written = update.usage.outputTokens { outputTokens = (outputTokens ?? 0) + written }
  }
  public var tokensPerSecond: Double? {
    guard decodeMilliseconds > 0, decodeTokens > 0 else { return nil }
    return Double(decodeTokens) / (decodeMilliseconds / 1_000)
  }
  public static func folded(from rows: [TranscriptItem]) -> UsageTotals {
    var totals = UsageTotals()
    for row in rows {
      if let usage = row.usage { totals.fold(UsageUpdate(usage: usage, turn: row.turn, step: row.step, timing: row.timing)) }
    }
    return totals
  }
  public var cacheShare: Double? {
    guard let cacheReadTokens, let promptTokens, promptTokens > 0 else { return nil }
    return min(1, Double(cacheReadTokens) / Double(promptTokens))
  }
  public mutating func reset() { self = UsageTotals() }
}

// MARK: - user-message (§10.1)
public struct MessageAttachment: Sendable, Equatable, Codable, Identifiable {
  public let attachmentID, mediaType: String
  public let name: String?
  public init(attachmentID: String, mediaType: String, name: String? = nil) {
    self.attachmentID = attachmentID; self.mediaType = mediaType; self.name = name
  }
  public var id: String { attachmentID }
  public var isFetchable: Bool { !attachmentID.isEmpty }
}

public struct MessageFileAttachment: Sendable, Equatable, Codable {
  public let attachmentID: String
  public let name: String?
  public let bytes: Int?
  public init(attachmentID: String, name: String? = nil, bytes: Int? = nil) {
    self.attachmentID = attachmentID; self.name = name; self.bytes = bytes
  }
}

public struct UserMessageDelta: Sendable, Equatable {
  public let messageID: String?
  public let text: String
  public let attachments: [MessageAttachment]
  public let actor: MessageActor?
  public let optimisticID: String?
  public let files: [MessageFileAttachment]
  public init(
    messageID: String? = nil, text: String, attachments: [MessageAttachment] = [], actor: MessageActor? = nil,
    optimisticID: String? = nil, files: [MessageFileAttachment] = []
  ) {
    self.messageID = messageID; self.text = text; self.attachments = attachments; self.actor = actor
    self.optimisticID = optimisticID; self.files = files
  }
  public var isEmpty: Bool { text.isEmpty && attachments.isEmpty && files.isEmpty }
  public var allAttachments: [MessageAttachment] {
    guard !files.isEmpty else { return attachments }
    var merged = attachments
    var seen = Set(attachments.map(\.attachmentID))
    for file in files {
      guard !file.attachmentID.isEmpty, seen.insert(file.attachmentID).inserted else { continue }
      merged.append(MessageAttachment(
        attachmentID: file.attachmentID, mediaType: "application/octet-stream", name: file.name))
    }
    return merged
  }
  public static func parse(_ p: JSONValue) -> UserMessageDelta {
    let attachments = p.array("attachments").compactMap { row -> MessageAttachment? in
      guard let id = row.nonEmpty("attachmentId") else { return nil }
      return MessageAttachment(attachmentID: id, mediaType: row.string("mediaType") ?? "", name: row.string("name"))
    }
    let files = p.array("files").compactMap { row -> MessageFileAttachment? in
      guard let id = row.nonEmpty("attachmentId") else { return nil }
      return MessageFileAttachment(attachmentID: id, name: row.string("name"), bytes: row.int("bytes"))
    }
    return UserMessageDelta(
      messageID: p.nonEmpty("messageId"), text: p.string("text") ?? "",
      attachments: attachments, actor: MessageActor.from(entry: p, data: p),
      optimisticID: p.nonEmpty("optimisticId"), files: files)
  }
}

public struct UserMessageLedger: Sendable {
  public enum Verdict: Sendable, Equatable { case append, echo, duplicate }
  private var seen: Set<String> = []
  private var pendingEchoes: [String] = []
  private var pendingRequestTexts: [String: String] = [:]
  public init() {}
  public mutating func expectEcho(of text: String) { pendingEchoes.append(text) }
  public mutating func expectEcho(of text: String, requestID: String?) {
    if let requestID, !requestID.isEmpty { pendingRequestTexts[requestID] = text }
    pendingEchoes.append(text)
  }
  public mutating func decide(messageID: String?, text: String, optimisticId: String? = nil) -> Verdict {
    if let messageID, !messageID.isEmpty, !seen.insert(messageID).inserted { return .duplicate }
    if let optimisticId, !optimisticId.isEmpty, let queuedText = pendingRequestTexts.removeValue(forKey: optimisticId) {
      if let index = pendingEchoes.firstIndex(of: queuedText) { pendingEchoes.remove(at: index) }
      return .echo
    }
    if let index = pendingEchoes.firstIndex(of: text) { pendingEchoes.remove(at: index); return .echo }
    return .append
  }
  public func hasSeen(messageID: String) -> Bool { seen.contains(messageID) }
  public mutating func cancelEcho(of text: String) {
    if let index = pendingEchoes.firstIndex(of: text) { pendingEchoes.remove(at: index) }
    pendingRequestTexts = pendingRequestTexts.filter { $0.value != text }
  }
  public mutating func cancelEcho(requestID: String) {
    guard let queuedText = pendingRequestTexts.removeValue(forKey: requestID) else { return }
    if let index = pendingEchoes.firstIndex(of: queuedText) { pendingEchoes.remove(at: index) }
  }
  public mutating func reset() { seen.removeAll(); pendingEchoes.removeAll(); pendingRequestTexts.removeAll() }
}

// MARK: - session.delta dispatch
public enum SessionDelta: Sendable, Equatable {
  case text(String)
  case reasoning(String)
  case toolCall(callID: String, name: String, argumentsDelta: String)
  case toolResult(callID: String, output: String, isError: Bool, meta: JSONValue?)
  case userMessage(UserMessageDelta)
  case usage(UsageUpdate)
  case turnEnd(reason: String)
  case subagent(SubagentSpawn)
  case unhandled(kind: String)
  public static func parse(kind: String, payload: JSONValue) -> SessionDelta {
    switch kind {
    case ProtocolV1.DeltaKind.text: return .text(payload.string("text") ?? "")
    case ProtocolV1.DeltaKind.reasoning: return .reasoning(payload.string("text") ?? "")
    case ProtocolV1.DeltaKind.toolCall:
      return .toolCall(callID: payload.string("callId") ?? "", name: payload.string("name") ?? "", argumentsDelta: payload.string("argumentsDelta") ?? "")
    case ProtocolV1.DeltaKind.toolResult:
      return .toolResult(callID: payload.string("callId") ?? "", output: payload.string("output") ?? "", isError: payload.bool("isError") ?? false, meta: payload["meta"])
    case ProtocolV1.DeltaKind.userMessage: return .userMessage(UserMessageDelta.parse(payload))
    case ProtocolV1.DeltaKind.usage: return UsageUpdate.parse(payload).map(Self.usage) ?? .unhandled(kind: kind)
    case ProtocolV1.DeltaKind.turnEnd: return .turnEnd(reason: payload.string("reason") ?? "unknown")
    case ProtocolV1.DeltaKind.subagent: return SubagentSpawn.parse(payload).map(Self.subagent) ?? .unhandled(kind: kind)
    default: return .unhandled(kind: kind)
    }
  }
}

// MARK: - session.attachment (§10.2)
public struct SessionAttachment: Sendable, Equatable {
  public let attachmentID, mediaType: String
  public let data: Data?
  public let byteSize, width, height: Int?
  public let name: String?
  public init(attachmentID: String, mediaType: String, data: Data?, byteSize: Int? = nil, width: Int? = nil, height: Int? = nil, name: String? = nil) {
    self.attachmentID = attachmentID; self.mediaType = mediaType; self.data = data
    self.byteSize = byteSize; self.width = width; self.height = height; self.name = name
  }
  public static func request(sessionID: String, attachmentID: String) -> JSONValue {
    .object(["sessionId": .string(sessionID), "attachmentId": .string(attachmentID)])
  }
  public static func parse(_ payload: JSONValue) -> SessionAttachment? {
    guard let b = payload["attachment"], let id = b.nonEmpty("attachmentId") else { return nil }
    return SessionAttachment(
      attachmentID: id, mediaType: b.string("mediaType") ?? "",
      data: payload.string("data").flatMap { Data(base64Encoded: $0) },
      byteSize: b.int("bytes") ?? b.int("byteSize"), width: b.int("width"), height: b.int("height"), name: b.string("name"))
  }
}

// MARK: - Attachments on the way out (§10.2)
public struct DraftAttachment: Sendable, Equatable, Identifiable {
  public let id: UUID
  public let mediaType: String
  public let data: Data
  public let name: String?
  public let thumbnail: Data?
  public let base64Bytes: Int
  public init(id: UUID = UUID(), mediaType: String, data: Data, name: String? = nil, thumbnail: Data? = nil) {
    self.id = id; self.mediaType = mediaType; self.data = data; self.name = name
    self.thumbnail = thumbnail; self.base64Bytes = ((data.count + 2) / 3) * 4
  }
  public var byteSize: Int { data.count }
  public var base64Text: String { data.base64EncodedString() }
  public var wireValue: JSONValue {
    var obj: [String: JSONValue] = ["mediaType": .string(mediaType), "data": .string(base64Text)]
    if let name, !name.isEmpty { obj["name"] = .string(name) }
    return .object(obj)
  }
}

public enum AttachmentLimits {
  public static let maxBase64Bytes = 6 * 1024 * 1024
  public static let maxFrameBytes = ProtocolV1.maxFrameBytes
  public static let mediaTypes = ["image/png", "image/jpeg", "image/webp", "image/gif"]
  public static func isSupported(mediaType: String) -> Bool { mediaTypes.contains(mediaType.lowercased()) }
  public static func perAttachmentRefusal(_ attachment: DraftAttachment) -> AttachmentRejection? {
    attachment.base64Bytes > maxBase64Bytes ? AttachmentRejection(attachment: attachment, reason: .overPerAttachmentLimit) : nil
  }
  public static func validate(_ attachments: [DraftAttachment], text: String) throws {
    for attachment in attachments {
      guard isSupported(mediaType: attachment.mediaType) else { throw AttachmentRejection(attachment: attachment, reason: .unsupportedMediaType) }
      guard !attachment.data.isEmpty else { throw AttachmentRejection(attachment: attachment, reason: .emptyFile) }
      if let refusal = perAttachmentRefusal(attachment) { throw refusal }
    }
    // Count base64 without encoding the images twice or escaping slashes the wire leaves intact.
    let metadata = attachments.map { DraftAttachment(id: $0.id, mediaType: $0.mediaType, data: Data(), name: $0.name) }
    let frame = SessionPromptRequest.payload(sessionID: "", text: text, requestID: "", attachments: metadata)
    let encoded = try Envelope.encode(frame).utf8.count + attachments.reduce(0) { $0 + $1.base64Bytes }
    guard encoded <= maxFrameBytes else {
      throw AttachmentRejection(attachment: attachments.max { $0.base64Bytes < $1.base64Bytes }, reason: .overFrameLimit, frameBytes: encoded)
    }
  }
}

public struct AttachmentRejection: Error, Sendable, Equatable, LocalizedError {
  public enum Reason: Sendable, Equatable { case unsupportedMediaType, emptyFile, overPerAttachmentLimit, overFrameLimit }
  public let reason: Reason
  public let name, mediaType: String
  public let byteSize, base64Bytes: Int
  public let frameBytes: Int?
  public init(attachment: DraftAttachment?, reason: Reason, frameBytes: Int? = nil) {
    self.reason = reason; self.name = attachment?.name ?? "attachment"; self.mediaType = attachment?.mediaType ?? ""
    self.byteSize = attachment?.byteSize ?? 0; self.base64Bytes = attachment?.base64Bytes ?? 0; self.frameBytes = frameBytes
  }
  public var errorDescription: String? {
    switch reason {
    case .unsupportedMediaType: return "“\(name)” isn't a supported image. Attach a PNG, JPEG, WebP or GIF image."
    case .emptyFile: return "“\(name)” is empty. Pick another image."
    case .overPerAttachmentLimit: return "“\(name)” is too large to send. Remove it or pick a smaller image."
    case .overFrameLimit: return String(localized: "These images are too large to send together. Send fewer or smaller images.")
    }
  }
}

public enum SessionPromptRequest {
  public static func payload(
    sessionID: String, text: String, requestID: String,
    attachments: [DraftAttachment] = [], files: [String] = []
  ) -> JSONValue {
    var obj: [String: JSONValue] = ["sessionId": .string(sessionID), "text": .string(text), "requestId": .string(requestID)]
    if !attachments.isEmpty { obj["attachments"] = .array(attachments.map(\.wireValue)) }
    if !files.isEmpty { obj["files"] = .array(files.map { .string($0) }) }
    return .object(obj)
  }
}

public enum WireSize {
  public static func text(_ bytes: Int) -> String {
    if bytes < 1000 { return "\(bytes) B" }
    let value = Double(bytes)
    return value < 1_000_000 ? String(format: "%.0f KB", value / 1000) : String(format: "%.1f MB", value / 1_000_000)
  }
  public static func tokens(_ count: Int) -> String {
    if count < 1000 { return "\(count)" }
    return count < 1_000_000 ? String(format: "%.1fk", Double(count) / 1000) : String(format: "%.1fM", Double(count) / 1_000_000)
  }
}
