import Foundation

public enum TeamHubProtocol {
  public static let version = "1.0.0"
  public static let versionHeader = "X-Team-Hub-Protocol-Version"
  public static let authCallbackURL = "whale://auth/callback"
}

// MARK: - Members (§2, §3)
public struct TeamMember: Codable, Equatable, Sendable, Identifiable {
  public let id, teamID, githubUsername, displayName, role, status: String
  public let githubUserID: Int
  public let mentionHandle, avatarURL, accountUserID: String?
  public let createdAt, updatedAt: Date
  public init(
    id: String, teamID: String, githubUserID: Int, githubUsername: String, mentionHandle: String? = nil,
    displayName: String, avatarURL: String? = nil, accountUserID: String? = nil,
    role: String = "member", status: String = "active", createdAt: Date, updatedAt: Date
  ) {
    self.id = id; self.teamID = teamID; self.githubUserID = githubUserID; self.githubUsername = githubUsername
    self.mentionHandle = mentionHandle; self.displayName = displayName; self.avatarURL = avatarURL
    self.accountUserID = accountUserID; self.role = role; self.status = status; self.createdAt = createdAt; self.updatedAt = updatedAt
  }
  public var label: String { TeamPeopleRow.label(of: self) }
  private enum CodingKeys: String, CodingKey {
    case id, role, status
    case teamID = "team_id", githubUserID = "github_user_id", githubUsername = "github_username"
    case mentionHandle = "mention_handle", displayName = "display_name", avatarURL = "avatar_url"
    case accountUserID = "account_user_id", createdAt = "created_at", updatedAt = "updated_at"
  }
}

// MARK: - Agents (addendum A2.1)
public struct TeamHubAgent: Codable, Equatable, Sendable, Identifiable {
  public let id, name, hostID, ownerMemberID, hostStatus: String
  public init(id: String, name: String, hostID: String, ownerMemberID: String, hostStatus: String) {
    self.id = id; self.name = name; self.hostID = hostID; self.ownerMemberID = ownerMemberID; self.hostStatus = hostStatus
  }
  public var isHostOnline: Bool { hostStatus == "online" }
  private enum CodingKeys: String, CodingKey {
    case id, name, hostID = "host_id", ownerMemberID = "owner_member_id", hostStatus = "host_status"
  }
}

// MARK: - Issues (§3, §4)
public enum TeamIssueStatus: String, Codable, Sendable, CaseIterable {
  case todo, assigned, waitingHost = "waiting_host", running, inReview = "in_review", done, canceled, failed
  public var isTerminal: Bool { self == .done || self == .canceled || self == .failed }
  public var label: String {
    switch self {
    case .todo: "Todo"
    case .assigned: "Assigned"
    case .waitingHost: "Waiting for host"
    case .running: "Running"
    case .inReview: "In review"
    case .done: "Done"
    case .canceled: "Canceled"
    case .failed: "Failed"
    }
  }
}

public enum TeamAssigneeType: String, Codable, Sendable { case member, agent }

public struct TeamIssue: Codable, Equatable, Sendable, Identifiable {
  public let id, teamID, title, description, status, creatorMemberID: String
  public let issueNumber: Int
  public let assigneeType: TeamAssigneeType?
  public let assigneeMemberID, assigneeAgentID, reviewerMemberID, executingHostID: String?
  public let executionSummary, reworkInstructions, failureError: String?
  public let createdAt, updatedAt: Date
  public init(
    id: String, teamID: String, issueNumber: Int, title: String, description: String = "", status: String,
    creatorMemberID: String, assigneeType: TeamAssigneeType? = nil, assigneeMemberID: String? = nil,
    assigneeAgentID: String? = nil, reviewerMemberID: String? = nil, executingHostID: String? = nil,
    executionSummary: String? = nil, reworkInstructions: String? = nil, failureError: String? = nil,
    createdAt: Date, updatedAt: Date
  ) {
    self.id = id; self.teamID = teamID; self.issueNumber = issueNumber; self.title = title; self.description = description
    self.status = status; self.creatorMemberID = creatorMemberID; self.assigneeType = assigneeType
    self.assigneeMemberID = assigneeMemberID; self.assigneeAgentID = assigneeAgentID; self.reviewerMemberID = reviewerMemberID
    self.executingHostID = executingHostID; self.executionSummary = executionSummary
    self.reworkInstructions = reworkInstructions; self.failureError = failureError
    self.createdAt = createdAt; self.updatedAt = updatedAt
  }
  public var statusKind: TeamIssueStatus? { TeamIssueStatus(rawValue: status) }
  public var statusLabel: String { statusKind?.label ?? status }
  public var reference: String { "#\(issueNumber)" }
  public func with(status newStatus: String) -> TeamIssue {
    TeamIssue(
      id: id, teamID: teamID, issueNumber: issueNumber, title: title, description: description, status: newStatus,
      creatorMemberID: creatorMemberID, assigneeType: assigneeType, assigneeMemberID: assigneeMemberID,
      assigneeAgentID: assigneeAgentID, reviewerMemberID: reviewerMemberID, executingHostID: executingHostID,
      executionSummary: executionSummary, reworkInstructions: reworkInstructions, failureError: failureError,
      createdAt: createdAt, updatedAt: updatedAt)
  }
  public func assigneeLabel(member: (String) -> String?, agent: (String) -> String?) -> String {
    switch assigneeType {
    case .member: return assigneeMemberID.flatMap(member) ?? "Unassigned"
    case .agent: return assigneeAgentID.map { agent($0) ?? "An agent" } ?? "Unassigned"
    case .none: return "Unassigned"
    }
  }
  private enum CodingKeys: String, CodingKey {
    case id, title, description, status
    case teamID = "team_id", issueNumber = "issue_number", creatorMemberID = "creator_member_id"
    case assigneeType = "assignee_type", assigneeMemberID = "assignee_member_id", assigneeAgentID = "assignee_agent_id"
    case reviewerMemberID = "reviewer_member_id", executingHostID = "executing_host_id"
    case executionSummary = "execution_summary", reworkInstructions = "rework_instructions", failureError = "failure_error"
    case createdAt = "created_at", updatedAt = "updated_at"
  }
}

// MARK: - Comments (§3, §7)
public struct TeamComment: Codable, Equatable, Sendable, Identifiable {
  public let id, teamID, issueID, authorType, content: String
  public let authorMemberID, authorAgentID: String?
  public let createdAt, updatedAt: Date
  public init(
    id: String, teamID: String, issueID: String, authorType: String,
    authorMemberID: String? = nil, authorAgentID: String? = nil, content: String, createdAt: Date, updatedAt: Date
  ) {
    self.id = id; self.teamID = teamID; self.issueID = issueID; self.authorType = authorType
    self.authorMemberID = authorMemberID; self.authorAgentID = authorAgentID
    self.content = content; self.createdAt = createdAt; self.updatedAt = updatedAt
  }
  public var mentions: [String] { TeamMention.handles(in: content) }
  private enum CodingKeys: String, CodingKey {
    case id, content, teamID = "team_id", issueID = "issue_id", authorType = "author_type"
    case authorMemberID = "author_member_id", authorAgentID = "author_agent_id"
    case createdAt = "created_at", updatedAt = "updated_at"
  }
}

public enum TeamMention {
  private static let expression = try! NSRegularExpression(pattern: "(?:^|\\s)@([a-zA-Z0-9_-]+)")
  public static func handles(in content: String) -> [String] {
    let range = NSRange(content.startIndex..<content.endIndex, in: content)
    return expression.matches(in: content, range: range).compactMap {
      Range($0.range(at: 1), in: content).map { String(content[$0]).lowercased() }
    }
  }
  public static func mentions(_ handle: String, in content: String) -> Bool {
    let wanted = handle.lowercased()
    return !wanted.isEmpty && handles(in: content).contains(wanted)
  }
  public static func mentions(_ member: TeamMember, in content: String) -> Bool {
    [member.mentionHandle, member.githubUsername].contains { handle in
      guard let handle, !handle.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
      return mentions(handle, in: content)
    }
  }
}

// MARK: - Questions (§6; addendum A2.2)
public struct TeamQuestion: Codable, Equatable, Sendable, Identifiable {
  public let id, issueID, text, status: String
  public let options: [TeamQuestionOption]
  public let multiSelect: Bool
  public let answer: TeamQuestionAnswerValue?
  public let firstResponderMemberID: String?
  public let createdAt: Date
  public let answeredAt: Date?
  public init(
    id: String, issueID: String, text: String, options: [TeamQuestionOption] = [], multiSelect: Bool = false,
    status: String = "pending", answer: TeamQuestionAnswerValue? = nil, firstResponderMemberID: String? = nil,
    createdAt: Date, answeredAt: Date? = nil
  ) {
    self.id = id; self.issueID = issueID; self.text = text; self.options = options; self.multiSelect = multiSelect
    self.status = status; self.answer = answer; self.firstResponderMemberID = firstResponderMemberID
    self.createdAt = createdAt; self.answeredAt = answeredAt
  }
  public var statusKind: TeamQuestionStatus? { TeamQuestionStatus(rawValue: status) }
  public var isOpen: Bool { statusKind == .pending }
  private enum CodingKeys: String, CodingKey {
    case id, text, options, status, answer, issueID = "issue_id", multiSelect = "multi_select"
    case firstResponderMemberID = "first_responder_member_id", createdAt = "created_at", answeredAt = "answered_at"
  }
}

public enum TeamQuestionStatus: String, Codable, Sendable, CaseIterable { case pending, answered, dismissed, expired }

public struct TeamQuestionOption: Codable, Equatable, Sendable {
  public let label: String
  public let description: String?
  public init(label: String, description: String? = nil) { self.label = label; self.description = description }
}

public struct TeamQuestionAnswerValue: Codable, Equatable, Sendable {
  public let selected: [String]
  public let custom: String?
  public init(selected: [String] = [], custom: String? = nil) { self.selected = selected; self.custom = custom }
}

public struct TeamQuestionAnswer: Encodable, Equatable, Sendable {
  public let selected: [String]
  public let custom: String?
  public init?(selected: [String] = [], custom: String? = nil) {
    let chosen = selected.compactMap { let t = $0.trimmingCharacters(in: .whitespacesAndNewlines); return t.isEmpty ? nil : t }
    let trimmed = custom?.trimmingCharacters(in: .whitespacesAndNewlines)
    let text = (trimmed?.isEmpty == false) ? trimmed : nil
    guard !chosen.isEmpty || text != nil else { return nil }
    self.selected = chosen; self.custom = text
  }
}

// MARK: - Session tokens (§2)
public struct TeamHubTokens: Codable, Equatable, Sendable {
  public let accessToken, refreshToken, tokenType: String
  public let expiresIn: Int
  public let issuedAt: Date
  public init(accessToken: String, refreshToken: String, tokenType: String = "Bearer", expiresIn: Int, issuedAt: Date) {
    self.accessToken = accessToken; self.refreshToken = refreshToken; self.tokenType = tokenType
    self.expiresIn = expiresIn; self.issuedAt = issuedAt
  }
  public var expiresAt: Date { issuedAt.addingTimeInterval(TimeInterval(expiresIn)) }
  public func isValid(at now: Date, margin: TimeInterval = 60) -> Bool { expiresAt.timeIntervalSince(now) > margin }
  public func issued(at date: Date) -> TeamHubTokens {
    TeamHubTokens(accessToken: accessToken, refreshToken: refreshToken, tokenType: tokenType, expiresIn: expiresIn, issuedAt: date)
  }
  private enum CodingKeys: String, CodingKey {
    case accessToken = "access_token", refreshToken = "refresh_token", tokenType = "token_type", expiresIn = "expires_in", issuedAt = "issued_at"
  }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    accessToken = try box.decode(String.self, forKey: .accessToken)
    refreshToken = try box.decode(String.self, forKey: .refreshToken)
    tokenType = try box.decodeIfPresent(String.self, forKey: .tokenType) ?? "Bearer"
    expiresIn = try box.decodeIfPresent(Int.self, forKey: .expiresIn) ?? 7_200
    issuedAt = try box.decodeIfPresent(Date.self, forKey: .issuedAt) ?? Date(timeIntervalSince1970: 0)
  }
  public func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(accessToken, forKey: .accessToken); try box.encode(refreshToken, forKey: .refreshToken)
    try box.encode(tokenType, forKey: .tokenType); try box.encode(expiresIn, forKey: .expiresIn)
    try box.encode(issuedAt, forKey: .issuedAt)
  }
}

// MARK: - Human review (§8) & Errors (§9)
public struct TeamHubReviewReceipt: Decodable, Equatable, Sendable {
  public let status: String?
  public init(status: String? = nil) { self.status = status }
}

public struct TeamHubErrorBody: Decodable, Equatable, Sendable {
  public struct Payload: Decodable, Equatable, Sendable {
    public let code: String
    public let message: String?
  }
  public let error: Payload
  public init(error: Payload) { self.error = error }
}

public enum TeamHubErrorCode: String, Codable, Sendable, CaseIterable {
  case unauthorized = "UNAUTHORIZED", forbidden = "FORBIDDEN", notFound = "NOT_FOUND", conflict = "CONFLICT"
  case validationFailed = "VALIDATION_FAILED", unsupportedProtocolVersion = "UNSUPPORTED_PROTOCOL_VERSION"
  case invalidStateTransition = "INVALID_STATE_TRANSITION", leaseExpired = "LEASE_EXPIRED"
  case leaseHeldByOther = "LEASE_HELD_BY_OTHER", hostOffline = "HOST_OFFLINE"
  case questionAlreadyAnswered = "QUESTION_ALREADY_ANSWERED", questionNotPending = "QUESTION_NOT_PENDING"
  case hostMismatch = "HOST_MISMATCH", payloadTooLarge = "PAYLOAD_TOO_LARGE", rateLimited = "RATE_LIMITED"
  case internalError = "INTERNAL_ERROR", invalidPKCE = "INVALID_PKCE", invalidOAuthCode = "INVALID_OAUTH_CODE"
  case invalidRefreshToken = "INVALID_REFRESH_TOKEN", issueNotFound = "ISSUE_NOT_FOUND"
  case hostNotFound = "HOST_NOT_FOUND", memberNotFound = "MEMBER_NOT_FOUND", userNotFound = "USER_NOT_FOUND"
  case alreadyMember = "ALREADY_MEMBER", notConfigured = "NOT_CONFIGURED", notLinked = "NOT_LINKED"
  case accountUnavailable = "ACCOUNT_UNAVAILABLE"
}

public enum TeamHubError: Error, Equatable, Sendable {
  case missingSession, unauthorized
  case refused(status: Int, code: TeamHubErrorCode?, message: String?)
  case transport(String), malformed(String), invalidRequest(String)
  public var isQuestionAlreadyAnswered: Bool { if case .refused(_, .questionAlreadyAnswered, _) = self { return true }; return false }
  public var isQuestionNotPending: Bool { if case .refused(_, .questionNotPending, _) = self { return true }; return false }
  public var isInvalidStateTransition: Bool {
    if case .refused(let status, let code, _) = self { return code == .invalidStateTransition || status == 422 }
    return false
  }
  public var isSessionGone: Bool {
    switch self {
    case .unauthorized, .missingSession: true
    case .refused(let status, let code, _): status == 401 || code == .unauthorized || code == .invalidRefreshToken
    case .transport, .malformed, .invalidRequest: false
    }
  }
}

extension TeamHubError: LocalizedError {
  public var errorDescription: String? {
    switch self {
    case .missingSession: return "Sign in to your team first."
    case .unauthorized: return "Your team session ended. Sign in again."
    case .refused(_, let code, _):
      switch code {
      case .questionAlreadyAnswered: return "Someone answered this question first."
      case .questionNotPending: return "This question is no longer open."
      case .invalidStateTransition: return "That change is not allowed from the issue's current state."
      case .forbidden: return "You do not have permission to do that on this team."
      case .notFound: return "That issue or question is gone."
      case .issueNotFound: return "That issue is gone."
      case .hostNotFound: return "The host that would run this is not registered with the hub."
      case .memberNotFound: return "That person is not on this team."
      case .userNotFound: return "This address has no Whale account yet. Ask them to sign in to the Whale app once, then invite again."
      case .alreadyMember: return "That person is already on this team."
      case .notConfigured: return "This hub is not configured for that yet."
      case .notLinked: return "No member of this hub is bound to your Whale account. Ask an admin on that server to link it."
      case .accountUnavailable: return "The hub could not reach the account service to check the sign-in. Try again in a moment."
      case .rateLimited: return "The hub is receiving too many requests. Try again in a moment."
      case .payloadTooLarge: return "That text is too long to send."
      case .hostOffline: return "The host that runs this issue is offline."
      case .unsupportedProtocolVersion: return "This app speaks a different team-hub protocol version."
      case .validationFailed: return "The hub refused that request as invalid."
      case .unauthorized, .invalidRefreshToken: return "Your team session ended. Sign in again."
      default: return "The team hub returned an error. Try again."
      }
    case .transport(let detail): return detail
    case .malformed: return "The team hub's reply could not be read."
    case .invalidRequest(let sentence): return sentence
    }
  }
}

// MARK: - Push (§10), Identity (A1.1), Inbox (A1.2), Activity (A1.4)
public enum TeamPushEvent: String, Codable, Sendable, CaseIterable {
  case assigned, questionAsked = "question_asked", reviewRequested = "review_requested", mentioned
}

public struct TeamPushTarget: Equatable, Sendable {
  public let event: TeamPushEvent
  public let teamID, questionID: String?
  public let issueID: String
  public init(event: TeamPushEvent, teamID: String?, issueID: String, questionID: String? = nil) {
    self.event = event; self.teamID = teamID; self.issueID = issueID; self.questionID = questionID
  }
  public init?(userInfo: [AnyHashable: Any]) {
    guard let rawEvent = userInfo["event_type"] as? String, let event = TeamPushEvent(rawValue: rawEvent),
          let issueID = (userInfo["issue_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines), !issueID.isEmpty
    else { return nil }
    let trim = { (k: String) -> String? in
      let s = (userInfo[k] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
      return s?.isEmpty == false ? s : nil
    }
    self.event = event; self.teamID = trim("team_id"); self.issueID = issueID; self.questionID = trim("question_id")
  }
}

public struct TeamIdentityTeam: Codable, Equatable, Sendable, Identifiable {
  public let teamID, role: String
  public var id: String { teamID }
  public init(teamID: String, role: String) { self.teamID = teamID; self.role = role }
  private enum CodingKeys: String, CodingKey { case teamID = "team_id", role }
}

public struct TeamIdentity: Codable, Equatable, Sendable {
  public let member: TeamMember
  public let teams: [TeamIdentityTeam]
  public init(member: TeamMember, teams: [TeamIdentityTeam]) { self.member = member; self.teams = teams }
}

public struct TeamHubTokenGrant: Decodable, Equatable, Sendable {
  public let accessToken, refreshToken, tokenType: String
  public let expiresIn: Int
  public let member: TeamMember?
  public init(accessToken: String, refreshToken: String, tokenType: String = "Bearer", expiresIn: Int = 7_200, member: TeamMember? = nil) {
    self.accessToken = accessToken; self.refreshToken = refreshToken; self.tokenType = tokenType; self.expiresIn = expiresIn; self.member = member
  }
  private enum CodingKeys: String, CodingKey {
    case accessToken = "access_token", refreshToken = "refresh_token", tokenType = "token_type", expiresIn = "expires_in", member
  }
  public func tokens(issuedAt: Date) -> TeamHubTokens {
    TeamHubTokens(accessToken: accessToken, refreshToken: refreshToken, tokenType: tokenType, expiresIn: expiresIn, issuedAt: issuedAt)
  }
}

public struct TeamInboxMention: Codable, Equatable, Sendable, Identifiable {
  public let comment: TeamComment
  public let issueID: String
  public var id: String { comment.id }
  public init(comment: TeamComment, issueID: String) { self.comment = comment; self.issueID = issueID }
  private enum CodingKeys: String, CodingKey { case comment, issueID = "issue_id" }
}

public struct TeamInbox: Codable, Equatable, Sendable {
  public let assigned, review: [TeamIssue]
  public let questions: [TeamQuestion]
  public let mentions: [TeamInboxMention]
  public init(assigned: [TeamIssue] = [], review: [TeamIssue] = [], questions: [TeamQuestion] = [], mentions: [TeamInboxMention] = []) {
    self.assigned = assigned; self.review = review; self.questions = questions; self.mentions = mentions
  }
  public static let empty = TeamInbox()
  public var isEmpty: Bool { assigned.isEmpty && review.isEmpty && questions.isEmpty && mentions.isEmpty }
}

public struct TeamActivity: Codable, Equatable, Sendable, Identifiable {
  public let id, issueID, actorType, activityType: String
  public let actorID: String?
  public let payload: JSONValue
  public let createdAt: Date
  public init(id: String, issueID: String, actorType: String, actorID: String? = nil, activityType: String, payload: JSONValue = .object([:]), createdAt: Date) {
    self.id = id; self.issueID = issueID; self.actorType = actorType; self.actorID = actorID
    self.activityType = activityType; self.payload = payload; self.createdAt = createdAt
  }
  private enum CodingKeys: String, CodingKey {
    case id, payload, issueID = "issue_id", actorType = "actor_type", actorID = "actor_id", activityType = "activity_type", createdAt = "created_at"
  }
  public init(from decoder: any Decoder) throws {
    let box = try decoder.container(keyedBy: CodingKeys.self)
    id = try box.decode(String.self, forKey: .id); issueID = try box.decode(String.self, forKey: .issueID)
    actorType = try box.decode(String.self, forKey: .actorType); actorID = try box.decodeIfPresent(String.self, forKey: .actorID)
    activityType = try box.decode(String.self, forKey: .activityType)
    payload = try box.decodeIfPresent(JSONValue.self, forKey: .payload) ?? .object([:])
    createdAt = try box.decode(Date.self, forKey: .createdAt)
  }
  public func encode(to encoder: any Encoder) throws {
    var box = encoder.container(keyedBy: CodingKeys.self)
    try box.encode(id, forKey: .id); try box.encode(issueID, forKey: .issueID); try box.encode(actorType, forKey: .actorType)
    try box.encodeIfPresent(actorID, forKey: .actorID); try box.encode(activityType, forKey: .activityType)
    try box.encode(payload, forKey: .payload); try box.encode(createdAt, forKey: .createdAt)
  }
}

public struct TeamActivityPage: Codable, Equatable, Sendable {
  public let activity: [TeamActivity]
  public let nextCursor: String?
  public init(activity: [TeamActivity], nextCursor: String? = nil) { self.activity = activity; self.nextCursor = nextCursor }
  private enum CodingKeys: String, CodingKey { case activity, nextCursor = "next_cursor" }
  public static let defaultLimit = 50
  public static func clampedLimit(_ limit: Int) -> Int { min(max(limit, 1), 100) }
}
