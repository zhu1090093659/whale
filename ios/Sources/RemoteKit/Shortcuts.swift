import Foundation

// MARK: - Failures
public enum ShortcutFailure: Error, Equatable, Sendable {
  case unpaired, locked
  case offline(reason: String)
  case unsupported(capability: String)
  case refused(report: String)
  case timedOut(action: String)
  case unknownSession(id: String)
  case questionGone(key: String)
  case invalid(sentence: String)
  case needsTheApp(sentence: String)
  public var sentence: String {
    switch self {
    case .unpaired: return "还没配对：先在 Whale 里扫一次 Mac 上的配对码。"
    case .locked: return "手机还没解锁过：解锁一次之后，快捷指令才读得到配对凭据。"
    case .offline(let reason): return "没连上宿主（\(reason)）：宿主可能没开着，手机也可能没有网。"
    case .unsupported(let capability): return "这台宿主没有声明 \(capability)，这个动作它接不了。"
    case .refused(let report): return "宿主拒绝了这次请求：\(report)"
    case .timedOut(let action): return "\(action)等不到宿主回应，超时了。"
    case .unknownSession(let id): return "名册里没有这个会话（\(id)），宿主可能已经归档它。"
    case .questionGone(let key): return "这个提问已经不在待答列表里了（\(key)）。"
    case .invalid(let sentence), .needsTheApp(let sentence): return sentence
    }
  }
}

extension ShortcutFailure {
  public static func obstacle(link: LinkState) -> ShortcutFailure? {
    switch link {
    case .live(let paired): return paired ? nil : .unpaired
    case .idle: return .offline(reason: "还没发起连接")
    case .connecting: return .offline(reason: "连接还没建立")
    case .retrying(let attempt, let delaySeconds, _):
      return .offline(reason: String(format: "正在重连，第 %d 次等 %.0f 秒", attempt, delaySeconds))
    case .failed(let reason): return .offline(reason: "连接失败：\(reason)")
    case .closed: return .offline(reason: "连接已关闭")
    }
  }
}

// MARK: - What is running
public struct ShortcutRunning: Equatable, Sendable {
  public struct Row: Equatable, Sendable, Identifiable {
    public let id: String
    public let name: String
    public let workspaceShort: String?
    public init(id: String, name: String, workspaceShort: String?) {
      self.id = id; self.name = name; self.workspaceShort = workspaceShort
    }
  }
  public let rows: [Row]
  public let waitingQuestions: Int
  public init(rows: [Row], waitingQuestions: Int = 0) { self.rows = rows; self.waitingQuestions = waitingQuestions }
  public var isEmpty: Bool { rows.isEmpty }
  public static let spokenNameLimit = 3
  public var sentence: String {
    var text: String
    switch rows.count {
    case 0: text = "现在没有会话在跑。"
    case 1: text = "现在有 1 个会话在跑：\(rows[0].name)。"
    default:
      let spoken = rows.prefix(Self.spokenNameLimit).map(\.name).joined(separator: "、")
      let more = rows.count > Self.spokenNameLimit ? " 等" : ""
      text = "现在有 \(rows.count) 个会话在跑：\(spoken)\(more)。"
    }
    if waitingQuestions > 0 { text += "另有 \(waitingQuestions) 个提问在等你回答。" }
    return text
  }
}

extension ShortcutRunning {
  public static func read(
    _ sessions: [RemoteSession],
    names: [String: String] = [:],
    waitingQuestions: Int = 0
  ) -> ShortcutRunning {
    let running = Roster.runningIDs(sessions)
    let rows = sessions
      .filter { running.contains($0.id) }
      .sorted { lhs, rhs in
        if lhs.updatedAt != rhs.updatedAt { return lhs.updatedAt > rhs.updatedAt }
        return lhs.id < rhs.id
      }
      .map { session in
        Row(
          id: session.id,
          name: Roster.label(for: session, names: names),
          workspaceShort: Roster.workspaceShortName(session.workspacePath))
      }
    return ShortcutRunning(rows: rows, waitingQuestions: max(0, waitingQuestions))
  }
}

// MARK: - Links
public enum ShortcutLink {
  public static func session(_ id: String) -> URL? {
    var components = URLComponents()
    components.scheme = DeepLink.scheme; components.host = "session"; components.path = "/" + id
    guard let url = components.url else { return nil }
    guard let parsed = try? DeepLink.parse(url), parsed == .session(id: id) else { return nil }
    return url
  }
  public static func running(focus: String?) -> URL? {
    let named = focus?.trimmingCharacters(in: .whitespacesAndNewlines)
    let subject = (named?.isEmpty == false) ? named : nil
    var components = URLComponents()
    components.scheme = DeepLink.scheme; components.host = "running"
    if let subject { components.queryItems = [URLQueryItem(name: "focus", value: subject)] }
    guard let url = components.url else { return nil }
    guard let parsed = try? DeepLink.parse(url), parsed == .running(focus: subject) else { return nil }
    return url
  }
  public static func liveActivity(sessionID: String, runningCount: Int) -> URL? {
    SessionActivity.tapOpensTheRunningList(runningCount)
      ? running(focus: sessionID)
      : session(sessionID)
  }
  public static func answer(session: String, key: String) -> URL? {
    var components = URLComponents()
    components.scheme = DeepLink.scheme; components.host = "answer"
    components.queryItems = [URLQueryItem(name: "session", value: session), URLQueryItem(name: "key", value: key)]
    guard let url = components.url else { return nil }
    guard let parsed = try? DeepLink.parse(url), parsed == .answer(sessionID: session, key: key)
    else { return nil }
    return url
  }
}

// MARK: - Sending one sentence
public struct ShortcutDraft: Equatable, Sendable {
  public let sessionID: String
  public let text: String
  public let requestID: String
  public init(sessionID: String, text: String, requestID: String) {
    self.sessionID = sessionID; self.text = text; self.requestID = requestID
  }
  public var frame: JSONValue { SessionPromptRequest.payload(sessionID: sessionID, text: text, requestID: requestID) }
}

extension ShortcutDraft {
  public static func plan(
    sessionID: String,
    text: String,
    requestID: String
  ) -> Result<ShortcutDraft, ShortcutFailure> {
    let session = sessionID.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !session.isEmpty else { return .failure(.invalid(sentence: "没有指定会话，什么都没发。")) }
    let draft = text.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !draft.isEmpty else { return .failure(.invalid(sentence: "要发的那句话是空的，什么都没发。")) }
    return .success(ShortcutDraft(sessionID: session, text: draft, requestID: requestID))
  }
}

// MARK: - Answering a waiting question
public struct ShortcutQuestion: Equatable, Sendable, Identifiable {
  public let sessionID: String
  public let callID: String
  public let questionID: String
  public let title: String
  public let sessionName: String?
  public init(
    sessionID: String,
    callID: String,
    questionID: String,
    title: String,
    sessionName: String?
  ) {
    self.sessionID = sessionID; self.callID = callID; self.questionID = questionID; self.title = title
    self.sessionName = sessionName
  }
  public var key: String { "\(sessionID)/\(callID)" }
  public var id: String { "\(sessionID)/\(callID)/\(questionID)" }
  public static let titleLimit = 40
}

extension ShortcutQuestion {
  public static func choices(
    in requests: [QuestionRequest],
    names: [String: String] = [:],
    sessions: [RemoteSession] = []
  ) -> [ShortcutQuestion] {
    var rows: [String: RemoteSession] = [:]
    for session in sessions { rows[session.id] = session }
    return requests.flatMap { request in
      let sessionName = rows[request.sessionID].map { Roster.label(for: $0, names: names) }
      return request.questions.map { question in
        ShortcutQuestion(
          sessionID: request.sessionID,
          callID: request.callID,
          questionID: question.id,
          title: title(for: question),
          sessionName: sessionName)
      }
    }
  }
  public static func unpickable(_ request: QuestionRequest) -> ShortcutFailure? {
    if request.questions.count > 1 {
      return .needsTheApp(
        sentence: "这个提问一次问了 \(request.questions.count) 个问题，请在 App 里逐个回答。")
    }
    guard let question = request.questions.first else { return .needsTheApp(sentence: "这个提问没有问题可答，请在 App 里看一眼。") }
    guard !question.options.isEmpty else { return .needsTheApp(sentence: "这个提问要输入文字，请在 App 里回答。") }
    return nil
  }
  public static let multiSelectNeedsTheApp =
    "这是多选提问，一次只选一个会替你少选，请在 App 里回答。"
  public static func answers(
    request: QuestionRequest,
    picked: String
  ) -> Result<[QuestionAnswer], ShortcutFailure> {
    if let refusal = unpickable(request) { return .failure(refusal) }
    guard let question = request.questions.first else {
      return .failure(.needsTheApp(sentence: "这个提问没有问题可答，请在 App 里看一眼。"))
    }
    guard !question.multiSelect else { return .failure(.needsTheApp(sentence: multiSelectNeedsTheApp)) }
    let labels = question.options.map(\.label)
    guard labels.contains(picked) else { return .failure(.invalid(sentence: "选项 \(picked) 不在这个提问里，什么都没答。")) }
    return .success([QuestionAnswer(id: question.id, selected: [picked])])
  }
  public static func answers(
    request: QuestionRequest,
    picked: [String]
  ) -> Result<[QuestionAnswer], ShortcutFailure> {
    if let refusal = unpickable(request) { return .failure(refusal) }
    guard let question = request.questions.first else {
      return .failure(.needsTheApp(sentence: "这个提问没有问题可答，请在 App 里看一眼。"))
    }
    var chosen: [String] = []
    for pick in picked where !chosen.contains(pick) { chosen.append(pick) }
    guard !chosen.isEmpty else { return .failure(.invalid(sentence: "一个选项都没选，什么都没答。")) }
    let labels = question.options.map(\.label)
    for pick in chosen where !labels.contains(pick) { return .failure(.invalid(sentence: "选项 \(pick) 不在这个提问里，什么都没答。")) }
    guard question.multiSelect || chosen.count == 1 else {
      return .failure(.invalid(sentence:
        "这是单选提问，只能选一个；你选了 \(chosen.count) 个，什么都没答。"))
    }
    return .success([QuestionAnswer(id: question.id, selected: chosen)])
  }
  public static func options(question: RemoteQuestion) -> [String] { question.options.map(\.label) }
  private static func title(for question: RemoteQuestion) -> String {
    let header = question.header?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
    if !header.isEmpty { return header }
    let firstLine = question.question
      .split(separator: "\n", omittingEmptySubsequences: true)
      .first
      .map { $0.trimmingCharacters(in: .whitespaces) } ?? ""
    guard !firstLine.isEmpty else { return "一个提问" }
    guard firstLine.count > titleLimit else { return firstLine }
    return String(firstLine.prefix(titleLimit)) + "…"
  }
}

// MARK: - Deciding an approval
public enum ShortcutApproval: String, CaseIterable, Equatable, Sendable {
  case approve, reject
  public var wireValue: String {
    switch self {
    case .approve: return ProtocolV1.ApprovalDecision.allowedOnce
    case .reject: return ProtocolV1.ApprovalDecision.rejected
    }
  }
  public var sentence: String {
    switch self {
    case .approve: return "批准"
    case .reject: return "拒绝"
    }
  }
  public func resolved(session name: String?) -> String {
    let subject = (name?.isEmpty == false) ? name! : "这个会话"
    return "已为\(subject)发出「\(sentence)」。"
  }
  public static func from(wire value: String) -> ShortcutApproval? {
    allCases.first { $0.wireValue == value }
  }
  public static let nothingWaiting = "这个会话现在没有等着你批的请求，什么都没做。"
}

// MARK: - Reading the shared snapshot
public enum ShortcutSnapshot {
  public static func newestRunning(_ snapshot: SharedSnapshot) -> SharedSnapshot.Session? {
    snapshot.sessions
      .filter(\.agentRunning)
      .max { lhs, rhs in lhs.updatedAt < rhs.updatedAt }
  }
  public static func firstQuestion(_ snapshot: SharedSnapshot) -> SharedSnapshot.PendingQuestion? {
    snapshot.questions.first
  }
}
