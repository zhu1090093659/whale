import Foundation
@testable import RemoteKit
func thOK(_ body: String) -> TeamHubHTTPResponse { TeamHubHTTPResponse(status: 200, body: TeamHubFixture.json(body)) }
func thResp(_ status: Int, _ body: String = "") -> TeamHubHTTPResponse { TeamHubHTTPResponse(status: status, body: TeamHubFixture.json(body)) }
@MainActor func makeTeamHubAccount(_ transport: RecordingTeamHubTransport, tokens: TeamHubTokens? = nil) -> TeamHubAccount {
  let tok = tokens ?? TeamHubTokens(accessToken: "stored-access", refreshToken: TeamHubFixture.refreshToken, expiresIn: 7_200, issuedAt: TeamHubFixture.now)
  let account = TeamHubAccount(baseURL: TeamHubFixture.baseURL, transport: transport, vault: MemoryTeamHubCredential(tok), now: { TeamHubFixture.now })
  account.restoreFromVault()
  return account
}
@MainActor func makeTeamHubStore(_ answers: TeamHubHTTPResponse...) -> (TeamHubStore, RecordingTeamHubTransport) {
  let t = RecordingTeamHubTransport(answers: answers)
  let s = TeamHubStore(account: makeTeamHubAccount(t))
  s.setTeam(TeamHubFixture.teamID)
  return (s, t)
}
enum TeamHubFixture {
  static let baseURL = URL(string: "https://hub.example.com")!
  static let teamID = "team_01j7b5w8m4f9q2e3r6t1y8u4i5", memberID = "mem_01j7b5w8m4f9q2e3r6t1y8u4i6", otherMemberID = "mem_01j7b5w8m4f9q2e3r6t1y8u4i7"
  static let hostID = "host_01j7b5w8m4f9q2e3r6t1y8u4i7", agentID = "agent_01j7b5w8m4f9q2e3r6t1y8u4i8"
  static let issueID = "issue_01j7b5w8m4f9q2e3r6t1y8u4i9", otherIssueID = "issue_01j7b5w8m4f9q2e3r6t1y8u4ia", commentID = "comm_01j7b5w8m4f9q2e3r6t1y8u4ia"
  static let activityID = "act_01j7b5w8m4f9q2e3r6t1y8u4ib", questionID = "ques_01j7b5w8m4f9q2e3r6t1y8u4ic", pushTokenID = "ptok_01j7b5w8m4f9q2e3r6t1y8u4id"
  static let accessToken = "{{SECRET_team_access}}", refreshToken = "{{SECRET_team_refresh}}", rotatedRefreshToken = "{{SECRET_team_refresh_rotated}}"
  static let now = Date(timeIntervalSince1970: 1_793_232_000), nowMilliseconds = 1_793_232_000_000
  static func json(_ text: String) -> Data { Data(text.utf8) }
  static var member: String { #"{"id":"\#(memberID)","team_id":"\#(teamID)","github_user_id":42424242,"github_username":"mei","display_name":"Mei Lin","avatar_url":"https://avatars.example.com/mei.png","role":"member","status":"active","created_at":1766000000000,"updated_at":1766000000000}"# }
  static var otherMember: String { #"{"id":"\#(otherMemberID)","team_id":"\#(teamID)","github_user_id":51515151,"github_username":"ren","display_name":"Ren Ito","avatar_url":null,"role":"admin","status":"active","created_at":1766000000000,"updated_at":1766000000000}"# }
  static func issue(id: String = issueID, number: Int = 14, title: String = "Confirm API endpoint", status: String = "in_review", assigneeType: String = "agent", assigneeMemberID: String? = nil, reviewerMemberID: String? = memberID) -> String {
    let am = assigneeMemberID.map { "\"\($0)\"" } ?? "null", rv = reviewerMemberID.map { "\"\($0)\"" } ?? "null"
    return #"{"id":"\#(id)","team_id":"\#(teamID)","issue_number":\#(number),"title":"\#(title)","description":"The bridge answers hello with a capability set.","status":"\#(status)","creator_member_id":"\#(otherMemberID)","assignee_type":"\#(assigneeType)","assignee_member_id":\#(am),"assignee_agent_id":"\#(agentID)","reviewer_member_id":\#(rv),"executing_host_id":"\#(hostID)","execution_summary":"Automated acceptance passed.","created_at":1766000000000,"updated_at":1766000123000}"#
  }
  static var issueList: String { #"{"issues":[\#(issue())]}"# }
  static var issueBody: String { #"{"issue":\#(issue())}"# }
  static func issueBody(_ issue: String) -> String { #"{"issue":\#(issue)}"# }
  static var comment: String { #"{"id":"\#(commentID)","team_id":"\#(teamID)","issue_id":"\#(issueID)","author_type":"human","author_member_id":"\#(otherMemberID)","author_agent_id":null,"content":"Looks close. @mei can you check the error path?","created_at":1766000200000,"updated_at":1766000200000}"# }
  static var commentList: String { #"{"comments":[\#(comment)]}"# }
  static var commentBody: String { #"{"comment":\#(comment)}"# }
  static var question: String { #"{"id":"\#(questionID)","issue_id":"\#(issueID)","text":"Should the hello reply keep the old capability name?","options":[{"label":"Keep it"},{"label":"Rename it","description":"Additive alias"}],"multi_select":false,"status":"pending","answer":null,"first_responder_member_id":null,"created_at":1766000300000,"answered_at":null}"# }
  static func question(status: String = "pending") -> String { question.replacingOccurrences(of: #""status":"pending""#, with: #""status":"\#(status)""#) }
  static var questionList: String { #"{"questions":[\#(question)]}"# }
  static var questionBody: String { #"{"question":\#(question)}"# }
  static var activity: String { #"{"id":"\#(activityID)","issue_id":"\#(issueID)","actor_type":"host","actor_id":"\#(hostID)","activity_type":"issue.settled_in_review","payload":{"outcome":"succeeded"},"created_at":1766000400000}"# }
  static var activityPage: String { #"{"activity":[\#(activity)],"next_cursor":"\#(activityID)"}"# }
  static var activityFirstPage: String { #"{"activity":[\#(activity)],"next_cursor":null}"# }
  static func activityPage(_ activityType: String, actorType: String = "member", actorID: String = memberID) -> String { #"{"activity":[{"id":"\#(activityID)","issue_id":"\#(issueID)","actor_type":"\#(actorType)","actor_id":"\#(actorID)","activity_type":"\#(activityType)","payload":{},"created_at":1766000400000}],"next_cursor":null}"# }
  static var identity: String { #"{"member":\#(member),"teams":[{"team_id":"\#(teamID)","role":"member"}]}"# }
  static var memberList: String { #"{"members":[\#(member),\#(otherMember)]}"# }
  static var agentList: String { #"{"agents":[{"id":"\#(agentID)","name":"qa-bot","host_id":"\#(hostID)","owner_member_id":"\#(memberID)","host_status":"online"},{"id":"agent_01j7b5w8m4f9q2e3r6t1y8u4iz","name":"release-bot","host_id":"\#(hostID)","owner_member_id":"\#(otherMemberID)","host_status":"offline"}]}"# }
  static var inbox: String { #"{"assigned":[\#(issue(id: otherIssueID, number: 12, status: "assigned", assigneeType: "member", assigneeMemberID: memberID))],"review":[\#(issue())],"questions":[\#(question)],"mentions":[{"comment":\#(comment),"issue_id":"\#(issueID)"}]}"# }
  static func inbox(assigned: [String] = [], review: [String] = []) -> String { #"{"assigned":[\#(assigned.joined(separator: ","))],"review":[\#(review.joined(separator: ","))],"questions":[],"mentions":[]}"# }
  static var tokenGrant: String { #"{"access_token":"\#(accessToken)","refresh_token":"\#(refreshToken)","token_type":"Bearer","expires_in":7200,"member":\#(member)}"# }
  static var refreshedGrant: String { #"{"access_token":"{{SECRET_team_access_rotated}}","refresh_token":"\#(rotatedRefreshToken)","token_type":"Bearer","expires_in":7200,"member":\#(member)}"# }
  static var ok: String { #"{"ok":true}"# }
  static func reviewReceipt(_ status: String) -> String { #"{"ok":true,"status":"\#(status)"}"# }
  static var reviewApproved: String { reviewReceipt("done") }
  static var reviewRejected: String { reviewReceipt("assigned") }
  static func error(_ code: String, message: String = "refused") -> String { #"{"error":{"code":"\#(code)","message":"\#(message)","details":{}}}"# }
  static var questionAlreadyAnswered: String { error("QUESTION_ALREADY_ANSWERED") }
  static var questionNotPending: String { error("QUESTION_NOT_PENDING") }
  static var invalidRefreshToken: String { error("INVALID_REFRESH_TOKEN") }
  static var invalidStateTransition: String { error("INVALID_STATE_TRANSITION") }
  static func eventFrame(seq: Int, name: String, payload: String) -> String { #"{"t":"event","seq":\#(seq),"event":"\#(name)","payload":\#(payload),"ts":\#(nowMilliseconds)}"# }
  static var commentCreatedFrame: String { eventFrame(seq: 5, name: "comment.created", payload: #"{"comment":\#(comment)}"#) }
  static var questionCreatedFrame: String { eventFrame(seq: 6, name: "question.created", payload: #"{"question":\#(question)}"#) }
  static var questionAnsweredFrame: String { eventFrame(seq: 7, name: "question.answered", payload: #"{"question_id":"\#(questionID)","answer":{"selected":["Keep it"]},"responder_member_id":"\#(otherMemberID)"}"#) }
  static var issueStatusChangedFrame: String { eventFrame(seq: 8, name: "issue.status_changed", payload: #"{"issue_id":"\#(issueID)","old_status":"running","new_status":"in_review"}"#) }
  static var pongFrame: String { #"{"t":"pong","ts":\#(nowMilliseconds)}"# }
  static var resyncFrame: String { #"{"t":"resync_required","reason":"buffer overflow","latest_seq":4096}"# }
}
final class RecordingTeamHubTransport: TeamHubHTTPTransport, @unchecked Sendable {
  private let lock = NSLock()
  private var pending: [TeamHubHTTPResponse]; private var sent: [URLRequest] = []; private var unreachable = false
  init(_ answers: TeamHubHTTPResponse...) { self.pending = answers }
  init(answers: [TeamHubHTTPResponse]) { self.pending = answers }
  static func unreachable() -> RecordingTeamHubTransport { let t = RecordingTeamHubTransport(); t.unreachable = true; return t }
  var onRequest: (@MainActor @Sendable () async -> Void)?
  func send(_ request: URLRequest) async throws -> TeamHubHTTPResponse {
    let answer: TeamHubHTTPResponse? = lock.withLock { sent.append(request); return pending.isEmpty ? nil : pending.removeFirst() }
    await onRequest?()
    if unreachable { throw URLError(.notConnectedToInternet) }
    guard let answer else { throw ScriptedTeamHubError.noAnswerScripted }
    return answer
  }
  var requests: [URLRequest] { lock.withLock { sent } }
  var lastRequest: URLRequest? { lock.withLock { sent.last } }
  var count: Int { lock.withLock { sent.count } }
}
enum ScriptedTeamHubError: Error { case noAnswerScripted }
final class InFlightRecord: @unchecked Sendable {
  private let lock = NSLock(); private var values: [Bool] = []
  func record(_ inFlight: Bool) { lock.withLock { values.append(inFlight) } }
  var seen: [Bool] { lock.withLock { values } }
}
final class MemoryTeamHubCredential: TeamHubCredential, @unchecked Sendable {
  private let lock = NSLock(); private var tokens: TeamHubTokens?; private var clears = 0
  init(_ tokens: TeamHubTokens? = nil) { self.tokens = tokens }
  var stored: TeamHubTokens? { lock.withLock { tokens } }
  var clearCount: Int { lock.withLock { clears } }
  func load() throws -> TeamHubTokens? { lock.withLock { tokens } }
  func save(_ tokens: TeamHubTokens) throws { lock.withLock { self.tokens = tokens } }
  func clear() throws { lock.withLock { tokens = nil; clears += 1 } }
}
final class ScriptedTeamHubSocket: TeamHubSocket, @unchecked Sendable {
  private let lock = NSLock(); private var incoming: [TeamHubSocketMessage]; private var outgoing: [String] = []; private var closed = false
  init(_ messages: [TeamHubSocketMessage] = []) { self.incoming = messages }
  func receive() async throws -> TeamHubSocketMessage {
    guard let next: TeamHubSocketMessage = lock.withLock({ incoming.isEmpty ? nil : incoming.removeFirst() }) else { throw TeamHubError.transport("script exhausted") }
    return next
  }
  func send(_ text: String) async throws { lock.withLock { outgoing.append(text) } }
  func close() { lock.withLock { closed = true } }
  var sent: [String] { lock.withLock { outgoing } }
  var isClosed: Bool { lock.withLock { closed } }
}
final class ScriptedSocketFactory: TeamHubSocketFactory, @unchecked Sendable {
  private let lock = NSLock(); private var scripts: [[TeamHubSocketMessage]]; private var opened: [URLRequest] = []; private var sockets: [ScriptedTeamHubSocket] = []
  init(_ scripts: [[TeamHubSocketMessage]]) { self.scripts = scripts }
  func open(_ request: URLRequest) -> any TeamHubSocket {
    lock.withLock {
      opened.append(request)
      let socket = ScriptedTeamHubSocket(scripts.isEmpty ? [] : scripts.removeFirst())
      sockets.append(socket)
      return socket
    }
  }
  var requests: [URLRequest] { lock.withLock { opened } }
  var lastRequest: URLRequest? { lock.withLock { opened.last } }
  var urls: [URL] { lock.withLock { opened.compactMap(\.url) } }
  var lastURL: URL? { lock.withLock { opened.last?.url } }
  var madeSockets: [ScriptedTeamHubSocket] { lock.withLock { sockets } }
}
