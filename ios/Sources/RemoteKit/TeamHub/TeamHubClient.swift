import Foundation

public struct TeamHubClient: Sendable {
  public let baseURL: URL
  private let token: String?
  let transport: any TeamHubHTTPTransport
  public init(baseURL: URL, transport: any TeamHubHTTPTransport = URLSessionTeamHubTransport()) {
    self.baseURL = baseURL; self.token = nil; self.transport = transport
  }
  private init(baseURL: URL, token: String?, transport: any TeamHubHTTPTransport) {
    self.baseURL = baseURL; self.token = token; self.transport = transport
  }
  public func session(_ token: String) -> TeamHubClient { TeamHubClient(baseURL: baseURL, token: token, transport: transport) }
  public var accessToken: String? { token }

  // MARK: - OAuth (§2, §9, A1.6)
  public func authorizeURL(state: String, codeChallenge: String, redirectURI: String = TeamHubProtocol.authCallbackURL) -> URL? {
    var c = URLComponents(url: baseURL.appending(path: "auth/github/authorize"), resolvingAgainstBaseURL: false)
    c?.queryItems = [
      URLQueryItem(name: "client", value: "ios"), URLQueryItem(name: "redirect_uri", value: redirectURI),
      URLQueryItem(name: "state", value: state), URLQueryItem(name: "code_challenge", value: codeChallenge),
      URLQueryItem(name: "code_challenge_method", value: "S256"),
    ]
    return c?.url
  }
  public func exchangeAuthorizationCode(code: String, codeVerifier: String, redirectURI: String = TeamHubProtocol.authCallbackURL) async throws -> TeamHubTokenGrant {
    try await fetch("POST", "/auth/token", body: ["code": code, "code_verifier": codeVerifier, "redirect_uri": redirectURI], authenticated: false)
  }
  public func refresh(refreshToken: String) async throws -> TeamHubTokenGrant {
    try await fetch("POST", "/auth/refresh", body: ["refresh_token": refreshToken], authenticated: false)
  }
  public func revoke(refreshToken: String) async throws {
    try await expectStatus("POST", "/auth/revoke", body: ["refresh_token": refreshToken])
  }
  public func signInWithAccount(assertion: String) async throws -> TeamHubTokenGrant {
    let text = assertion.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { throw TeamHubError.invalidRequest("The account assertion was empty.") }
    return try await fetch("POST", "/auth/account", body: ["assertion": text], authenticated: false)
  }

  // MARK: - Identity, members, inbox (A1.1, A1.2, §9)
  public func me() async throws -> TeamIdentity { try await fetch("GET", "/api/v1/me") }
  public func members(teamID: String) async throws -> [TeamMember] {
    let b: MembersBody = try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/members"); return b.members
  }
  public func inviteMember(teamID: String, email: String, role: String) async throws -> TeamMember {
    let b: InviteMemberBody = try await fetch("POST", "/api/v1/teams/\(Self.path(teamID))/members/invite", body: ["email": email, "role": role], status: 201)
    return b.member
  }
  public func agents(teamID: String) async throws -> [TeamHubAgent] {
    let b: AgentsBody = try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/agents"); return b.agents
  }
  public func inbox(teamID: String) async throws -> TeamInbox { try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/inbox") }
  public func markMentionRead(teamID: String, commentID: String) async throws {
    try await expectStatus("POST", "/api/v1/teams/\(Self.path(teamID))/inbox/mentions/\(Self.path(commentID))/read")
  }

  // MARK: - Issues, review, comments, questions, activity, push (§6-§10)
  public func issues(teamID: String, status: String? = nil, assignee: String? = nil) async throws -> [TeamIssue] {
    var query: [URLQueryItem] = []
    if let status, !status.isEmpty { query.append(URLQueryItem(name: "status", value: status)) }
    if let assignee, !assignee.isEmpty { query.append(URLQueryItem(name: "assignee", value: assignee)) }
    let b: IssuesBody = try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/issues", query: query); return b.issues
  }
  public func issue(teamID: String, issueID: String) async throws -> TeamIssue {
    let b: IssueBody = try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))"); return b.issue
  }
  public func createIssue(teamID: String, draft: TeamIssueDraft) async throws -> TeamIssue {
    let b: IssueBody = try await fetch("POST", "/api/v1/teams/\(Self.path(teamID))/issues", body: draft, status: 201); return b.issue
  }
  public func patchIssue(teamID: String, issueID: String, patch: TeamIssuePatch) async throws -> TeamIssue {
    let b: IssueBody = try await fetch("PATCH", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))", body: patch); return b.issue
  }
  @discardableResult
  public func approve(teamID: String, issueID: String) async throws -> TeamHubReviewReceipt {
    let r = try await send("POST", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))/review/approve")
    try Self.expect(r, status: 200)
    return Self.receipt(from: r.body)
  }
  @discardableResult
  public func reject(teamID: String, issueID: String, instructions: String) async throws -> TeamHubReviewReceipt {
    let text = instructions.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { throw TeamHubError.invalidRequest("Rework instructions are required to send work back.") }
    let r = try await send("POST", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))/review/reject", body: try Self.encode(["instructions": text]))
    try Self.expect(r, status: 200)
    return Self.receipt(from: r.body)
  }
  public func comments(teamID: String, issueID: String) async throws -> [TeamComment] {
    let b: CommentsBody = try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))/comments"); return b.comments
  }
  public func postComment(teamID: String, issueID: String, content: String) async throws -> TeamComment {
    let text = content.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { throw TeamHubError.invalidRequest("Write something before posting.") }
    let b: CommentBodyEnvelope = try await fetch("POST", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))/comments", body: ["content": text], status: 201)
    return b.comment
  }
  public func questions(teamID: String, status: String? = nil, issueID: String? = nil) async throws -> [TeamQuestion] {
    var query: [URLQueryItem] = []
    if let status, !status.isEmpty { query.append(URLQueryItem(name: "status", value: status)) }
    if let issueID, !issueID.isEmpty { query.append(URLQueryItem(name: "issue_id", value: issueID)) }
    let b: QuestionsBody = try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/questions", query: query); return b.questions
  }
  public func answer(teamID: String, questionID: String, answer: TeamQuestionAnswer) async throws {
    try await expectStatus("POST", "/api/v1/teams/\(Self.path(teamID))/questions/\(Self.path(questionID))/answer", body: answer)
  }
  public func activity(teamID: String, issueID: String, before: String? = nil, limit: Int = TeamActivityPage.defaultLimit) async throws -> TeamActivityPage {
    var query = [URLQueryItem(name: "limit", value: String(TeamActivityPage.clampedLimit(limit)))]
    if let before, !before.isEmpty { query.append(URLQueryItem(name: "before", value: before)) }
    return try await fetch("GET", "/api/v1/teams/\(Self.path(teamID))/issues/\(Self.path(issueID))/activity", query: query)
  }
  public func registerPushToken(_ registration: TeamPushRegistration) async throws {
    try await expectStatus("POST", "/api/v1/push-tokens", body: registration)
  }
  public func deletePushToken(_ token: String) async throws {
    try await expectStatus("DELETE", "/api/v1/push-tokens/\(Self.path(token))")
  }

  // MARK: - WebSocket address (§9)
  public func channelRequest(teamID: String, token: String, sinceSeq: Int) -> URLRequest? {
    guard var c = URLComponents(url: baseURL.appending(path: "/api/v1/teams/\(Self.path(teamID))/ws"), resolvingAgainstBaseURL: false) else { return nil }
    c.scheme = baseURL.scheme == "https" ? "wss" : "ws"
    c.queryItems = [URLQueryItem(name: "protocol_version", value: TeamHubProtocol.version), URLQueryItem(name: "since_seq", value: String(max(sinceSeq, 0)))]
    guard let url = c.url else { return nil }
    var req = URLRequest(url: url)
    req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    req.setValue(TeamHubProtocol.version, forHTTPHeaderField: TeamHubProtocol.versionHeader)
    return req
  }

  // MARK: - Wire
  private static func path(_ segment: String) -> String { segment.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed) ?? segment }
  private func fetch<T: Decodable>(_ method: String, _ path: String, query: [URLQueryItem] = [], authenticated: Bool = true, status: Int = 200) async throws -> T {
    let r = try await send(method, path, query: query, authenticated: authenticated)
    try Self.expect(r, status: status)
    return try Self.decode(T.self, from: r.body)
  }
  private func fetch<T: Decodable, B: Encodable>(_ method: String, _ path: String, body: B, authenticated: Bool = true, status: Int = 200) async throws -> T {
    let r = try await send(method, path, body: try Self.encode(body), authenticated: authenticated)
    try Self.expect(r, status: status)
    return try Self.decode(T.self, from: r.body)
  }
  private func expectStatus(_ method: String, _ path: String, status: Int = 200) async throws {
    try Self.expect(try await send(method, path), status: status)
  }
  private func expectStatus<B: Encodable>(_ method: String, _ path: String, body: B, status: Int = 200) async throws {
    try Self.expect(try await send(method, path, body: try Self.encode(body)), status: status)
  }
  private func send(_ method: String, _ path: String, query: [URLQueryItem] = [], body: Data? = nil, authenticated: Bool = true) async throws -> TeamHubHTTPResponse {
    guard var c = URLComponents(url: baseURL.appending(path: path), resolvingAgainstBaseURL: false) else { throw TeamHubError.malformed("\(method) \(path)") }
    if !query.isEmpty { c.queryItems = query }
    guard let url = c.url else { throw TeamHubError.malformed("\(method) \(path)") }
    var req = URLRequest(url: url)
    req.httpMethod = method
    req.setValue("application/json", forHTTPHeaderField: "Accept")
    req.setValue(TeamHubProtocol.version, forHTTPHeaderField: TeamHubProtocol.versionHeader)
    if authenticated {
      guard let token else { throw TeamHubError.missingSession }
      req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
    }
    if let body { req.httpBody = body; req.setValue("application/json", forHTTPHeaderField: "Content-Type") }
    do { return try await transport.send(req) }
    catch let error as TeamHubError { throw error }
    catch { throw TeamHubError.transport(error.localizedDescription) }
  }
  private static func expect(_ response: TeamHubHTTPResponse, status: Int) throws {
    guard response.status != status else { return }
    let body = try? JSONDecoder().decode(TeamHubErrorBody.self, from: response.body)
    let code = body.flatMap { TeamHubErrorCode(rawValue: $0.error.code) }
    throw TeamHubError.refused(status: response.status, code: response.status == 401 ? (code ?? .unauthorized) : code, message: body?.error.message)
  }
  static func encode(_ value: some Encodable) throws -> Data {
    let e = JSONEncoder(); e.dateEncodingStrategy = .millisecondsSince1970
    do { return try e.encode(value) } catch { throw TeamHubError.malformed("encode: \(error.localizedDescription)") }
  }
  private static func receipt(from body: Data) -> TeamHubReviewReceipt { (try? decoder.decode(TeamHubReviewReceipt.self, from: body)) ?? TeamHubReviewReceipt() }
  static func decode<T: Decodable>(_ type: T.Type, from data: Data) throws -> T {
    do { return try decoder.decode(type, from: data) } catch { throw TeamHubError.malformed("decode \(T.self): \(error.localizedDescription)") }
  }
  static var decoder: JSONDecoder { let d = JSONDecoder(); d.dateDecodingStrategy = .millisecondsSince1970; return d }
}

// MARK: - Bodies & Transport
public struct TeamIssueDraft: Encodable, Equatable, Sendable {
  public let title: String
  public let description, assigneeID, reviewerMemberID: String?
  public let assigneeType: TeamAssigneeType?
  public init(title: String, description: String? = nil, assigneeType: TeamAssigneeType? = nil, assigneeID: String? = nil, reviewerMemberID: String? = nil) {
    self.title = title; self.description = description; self.assigneeType = assigneeType; self.assigneeID = assigneeID; self.reviewerMemberID = reviewerMemberID
  }
  private enum CodingKeys: String, CodingKey {
    case title, description, assigneeType = "assignee_type", assigneeID = "assignee_id", reviewerMemberID = "reviewer_member_id"
  }
}

public struct TeamIssuePatch: Encodable, Equatable, Sendable {
  public let title, description, assigneeID, reviewerMemberID: String?
  public let assigneeType: TeamAssigneeType?
  public let status: TeamIssueStatus?
  public init(title: String? = nil, description: String? = nil, assigneeType: TeamAssigneeType? = nil, assigneeID: String? = nil, reviewerMemberID: String? = nil, status: TeamIssueStatus? = nil) {
    self.title = title; self.description = description; self.assigneeType = assigneeType; self.assigneeID = assigneeID; self.reviewerMemberID = reviewerMemberID; self.status = status
  }
  private enum CodingKeys: String, CodingKey {
    case title, description, assigneeType = "assignee_type", assigneeID = "assignee_id", reviewerMemberID = "reviewer_member_id", status
  }
}

public struct TeamPushRegistration: Encodable, Equatable, Sendable {
  public let platform, deviceToken, bundleID, environment: String
  public init(platform: String = "ios", deviceToken: String, bundleID: String, environment: String) {
    self.platform = platform; self.deviceToken = deviceToken; self.bundleID = bundleID; self.environment = environment
  }
  private enum CodingKeys: String, CodingKey { case platform, deviceToken = "device_token", bundleID = "bundle_id", environment }
}

private struct IssueBody: Decodable { let issue: TeamIssue }
private struct IssuesBody: Decodable { let issues: [TeamIssue] }
private struct MembersBody: Decodable { let members: [TeamMember] }
private struct InviteMemberBody: Decodable { let member: TeamMember }
private struct AgentsBody: Decodable { let agents: [TeamHubAgent] }
private struct QuestionsBody: Decodable { let questions: [TeamQuestion] }
private struct CommentsBody: Decodable { let comments: [TeamComment] }
private struct CommentBodyEnvelope: Decodable { let comment: TeamComment }

public struct TeamHubHTTPResponse: Equatable, Sendable {
  public let status: Int
  public let body: Data
  public init(status: Int, body: Data = Data()) { self.status = status; self.body = body }
}

public protocol TeamHubHTTPTransport: Sendable {
  func send(_ request: URLRequest) async throws -> TeamHubHTTPResponse
}

public struct URLSessionTeamHubTransport: TeamHubHTTPTransport {
  public init() {}
  public func send(_ request: URLRequest) async throws -> TeamHubHTTPResponse {
    let (data, response) = try await URLSession.shared.data(for: request)
    return TeamHubHTTPResponse(status: (response as? HTTPURLResponse)?.statusCode ?? 0, body: data)
  }
}
