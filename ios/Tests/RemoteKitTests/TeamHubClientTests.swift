import Foundation
import Testing
@testable import RemoteKit
@Suite("team-hub client (routes)") struct TeamHubClientTests {
  private let F = TeamHubFixture.self
  private func client(_ t: RecordingTeamHubTransport, token: String? = "session-token") -> TeamHubClient {
    let base = TeamHubClient(baseURL: F.baseURL, transport: t)
    return token.map { base.session($0) } ?? base
  }
  @Test func authorizeAndTokenExchangeAndRefreshRevoke() async throws {
    let url = try #require(TeamHubClient(baseURL: F.baseURL, transport: RecordingTeamHubTransport()).authorizeURL(state: "state-value", codeChallenge: "challenge-value"))
    let q = queryMap(url)
    #expect((url.path, q["client"], q["redirect_uri"], q["state"], q["code_challenge"], q["code_challenge_method"]) == ("/auth/github/authorize", "ios", "whale://auth/callback", "state-value", "challenge-value", "S256"))
    let t1 = RecordingTeamHubTransport(thOK(F.tokenGrant))
    let grant = try await TeamHubClient(baseURL: F.baseURL, transport: t1).exchangeAuthorizationCode(code: "the-code", codeVerifier: "the-verifier")
    #expect((grant.accessToken, grant.refreshToken, grant.expiresIn, grant.member?.id) == (F.accessToken, F.refreshToken, 7_200, F.memberID))
    let r1 = try #require(t1.lastRequest), b1 = try reqJSONObject(r1)
    #expect((r1.httpMethod, r1.url?.path, r1.value(forHTTPHeaderField: "Authorization"), r1.value(forHTTPHeaderField: "X-Team-Hub-Protocol-Version")) == ("POST", "/auth/token", nil, "1.0.0"))
    #expect((b1["code"] as? String, b1["code_verifier"] as? String, b1["redirect_uri"] as? String) == ("the-code", "the-verifier", "whale://auth/callback"))
    let t2 = RecordingTeamHubTransport(thOK(F.refreshedGrant), thOK(F.ok))
    let api = client(t2)
    #expect(try await api.refresh(refreshToken: F.refreshToken).refreshToken == F.rotatedRefreshToken)
    try await api.revoke(refreshToken: F.refreshToken)
    #expect((t2.requests.count, t2.requests[0].url?.path, t2.requests[1].url?.path, t2.requests[1].value(forHTTPHeaderField: "Authorization"), try reqJSONObject(t2.requests[1])["refresh_token"] as? String) == (2, "/auth/refresh", "/auth/revoke", "Bearer session-token", F.refreshToken))
  }
  @Test func readRoutesAndHeaders() async throws {
    let t1 = RecordingTeamHubTransport(thOK(F.agentList))
    let agents = try await client(t1).agents(teamID: F.teamID)
    #expect((agents.count, agents[0].name, agents[0].isHostOnline, agents[1].isHostOnline, agents[1].ownerMemberID) == (2, "qa-bot", true, false, F.otherMemberID))
    #expect((t1.lastRequest?.httpMethod, t1.lastRequest?.url?.path, t1.lastRequest?.value(forHTTPHeaderField: "Authorization")) == ("GET", "/api/v1/teams/\(F.teamID)/agents", "Bearer session-token"))
    let t2 = RecordingTeamHubTransport(thOK(F.identity))
    let id = try await client(t2).me()
    #expect((id.member.githubUsername, id.teams.first?.teamID, id.teams.first?.role, t2.lastRequest?.url?.path, t2.lastRequest?.value(forHTTPHeaderField: "Authorization")) == ("mei", F.teamID, "member", "/api/v1/me", "Bearer session-token"))
    let t3 = RecordingTeamHubTransport(thOK(F.memberList))
    let members = try await client(t3).members(teamID: F.teamID)
    #expect((members.count, members[0].displayName, members[1].role, t3.lastRequest?.url?.path, t3.lastRequest?.value(forHTTPHeaderField: "X-Team-Hub-Protocol-Version"), t3.lastRequest?.value(forHTTPHeaderField: "Accept")) == (2, "Mei Lin", "admin", "/api/v1/teams/\(F.teamID)/members", "1.0.0", "application/json"))
    let t4 = RecordingTeamHubTransport(thResp(201, #"{"member":\#(F.member)}"#))
    let inv = try await client(t4).inviteMember(teamID: F.teamID, email: "new@example.com", role: "admin")
    let r4 = try #require(t4.lastRequest), b4 = try reqJSONObject(r4)
    #expect((inv.id, r4.httpMethod, r4.url?.path, b4["email"] as? String, b4["role"] as? String) == (F.memberID, "POST", "/api/v1/teams/\(F.teamID)/members/invite", "new@example.com", "admin"))
    let t5 = RecordingTeamHubTransport(thOK(F.inbox), thOK(F.ok))
    let inbox = try await client(t5).inbox(teamID: F.teamID)
    #expect((inbox.assigned.map(\.id), inbox.review.map(\.id), inbox.questions.map(\.id), inbox.mentions.first?.comment.id, inbox.mentions.first?.issueID) == ([F.otherIssueID], [F.issueID], [F.questionID], F.commentID, F.issueID))
    try await client(t5).markMentionRead(teamID: F.teamID, commentID: F.commentID)
    #expect((t5.requests[0].url?.path, t5.requests[1].httpMethod, t5.requests[1].url?.path) == ("/api/v1/teams/\(F.teamID)/inbox", "POST", "/api/v1/teams/\(F.teamID)/inbox/mentions/\(F.commentID)/read"))
  }
  @Test func issuesCreatePatchAndReview() async throws {
    let t1 = RecordingTeamHubTransport(thOK(F.issueList), thOK(F.issueBody))
    let list = try await client(t1).issues(teamID: F.teamID, status: "assigned,waiting_host", assignee: F.memberID)
    let q = queryMap(t1.requests[0].url)
    #expect((list.count, list[0].issueNumber, list[0].status, list[0].statusKind, list[0].reference) == (1, 14, "in_review", .inReview, "#14"))
    #expect((q["status"], q["assignee"], t1.requests[0].url?.path) == ("assigned,waiting_host", F.memberID, "/api/v1/teams/\(F.teamID)/issues"))
    let one = try await client(t1).issue(teamID: F.teamID, issueID: F.issueID)
    #expect((one.reviewerMemberID, one.assigneeType, t1.lastRequest?.url?.path) == (F.memberID, .agent, "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)"))
    let t2 = RecordingTeamHubTransport(thResp(201, F.issueBody), thOK(F.issueBody))
    let api2 = client(t2)
    _ = try await api2.createIssue(teamID: F.teamID, draft: TeamIssueDraft(title: "Confirm API endpoint", description: "The bridge answers hello.", assigneeType: .member, assigneeID: F.memberID, reviewerMemberID: F.otherMemberID))
    let cBody = try reqJSONObject(t2.requests.first)
    #expect((t2.requests.first?.httpMethod, t2.requests.first?.url?.path, cBody["title"] as? String, cBody["description"] as? String, cBody["assignee_type"] as? String, cBody["assignee_id"] as? String) == ("POST", "/api/v1/teams/\(F.teamID)/issues", "Confirm API endpoint", "The bridge answers hello.", "member", F.memberID))
    #expect(cBody["reviewer_member_id"] as? String == F.otherMemberID)
    _ = try await api2.patchIssue(teamID: F.teamID, issueID: F.issueID, patch: TeamIssuePatch(assigneeType: .agent, assigneeID: F.agentID))
    let pBody = try reqJSONObject(t2.requests.last)
    #expect((t2.requests.last?.httpMethod, pBody["assignee_type"] as? String, pBody["assignee_id"] as? String, pBody["title"] == nil) == ("PATCH", "agent", F.agentID, true))
    let t3 = RecordingTeamHubTransport(thOK(F.ok), thOK(F.ok))
    try await client(t3).approve(teamID: F.teamID, issueID: F.issueID)
    try await client(t3).reject(teamID: F.teamID, issueID: F.issueID, instructions: "Keep the old capability name and alias the new one.")
    #expect((t3.requests[0].url?.path, t3.requests[1].url?.path, try reqJSONObject(t3.requests[1])["instructions"] as? String) == ("/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/review/approve", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/review/reject", "Keep the old capability name and alias the new one."))
    let empty = RecordingTeamHubTransport()
    await #expect(throws: TeamHubError.self) { try await client(empty).reject(teamID: F.teamID, issueID: F.issueID, instructions: "   \n ") }
    await #expect(throws: TeamHubError.self) { try await client(empty).postComment(teamID: F.teamID, issueID: F.issueID, content: "  ") }
    await #expect(throws: TeamHubError.missingSession) { try await client(empty, token: nil).inbox(teamID: F.teamID) }
    #expect(empty.requests.isEmpty)
  }
  @Test func commentsQuestionsActivityPushAndHandshake() async throws {
    let t1 = RecordingTeamHubTransport(thOK(F.commentList), thResp(201, F.commentBody))
    let thread = try await client(t1).comments(teamID: F.teamID, issueID: F.issueID)
    let created = try await client(t1).postComment(teamID: F.teamID, issueID: F.issueID, content: "Checking the error path now.")
    #expect((thread.first?.authorType, thread.first?.mentions, created.id, t1.requests[0].url?.path, t1.requests[1].httpMethod, try reqJSONObject(t1.requests[1])["content"] as? String) == ("human", ["mei"], F.commentID, "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/comments", "POST", "Checking the error path now."))
    let t2 = RecordingTeamHubTransport(thOK(F.questionList), thOK(F.ok))
    let qs = try await client(t2).questions(teamID: F.teamID, status: "pending", issueID: F.issueID)
    let qq = queryMap(t2.requests[0].url)
    #expect((qs.count, qs[0].text.contains("capability name"), qs[0].options.count, qs[0].options.last?.description, qs[0].statusKind) == (1, true, 2, "Additive alias", .pending))
    #expect((qq["status"], qq["issue_id"]) == ("pending", F.issueID))
    #expect((TeamQuestionAnswer(selected: [], custom: "  ") == nil, TeamQuestionAnswer(selected: [""]) == nil, TeamQuestionAnswer(selected: ["x"]) != nil) == (true, true, true))
    try await client(t2).answer(teamID: F.teamID, questionID: F.questionID, answer: try #require(TeamQuestionAnswer(selected: ["Keep it", " "], custom: " and alias it ")))
    let ab = try reqJSONObject(t2.requests[1])
    #expect((t2.requests[1].httpMethod, t2.requests[1].url?.path, ab["selected"] as? [String], ab["custom"] as? String) == ("POST", "/api/v1/teams/\(F.teamID)/questions/\(F.questionID)/answer", ["Keep it"], "and alias it"))
    let t3 = RecordingTeamHubTransport(thOK(F.activityPage), thOK(F.activityFirstPage))
    let p1 = try await client(t3).activity(teamID: F.teamID, issueID: F.issueID, limit: 500)
    let p2 = try await client(t3).activity(teamID: F.teamID, issueID: F.issueID, before: p1.nextCursor)
    #expect((p1.activity.count, p1.activity[0].activityType, p1.activity[0].actorType, p1.activity[0].actorID, p1.activity[0].payload["outcome"]?.stringValue, p1.nextCursor) == (1, "issue.settled_in_review", "host", F.hostID, "succeeded", F.activityID))
    #expect((p2.nextCursor == nil, queryMap(t3.requests[0].url)["limit"], queryMap(t3.requests[0].url)["before"] == nil, queryMap(t3.requests[1].url)["before"], t3.requests[0].url?.path) == (true, "100", true, F.activityID, "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/activity"))
    let t4 = RecordingTeamHubTransport(thOK(F.ok), thOK(F.ok))
    try await client(t4).registerPushToken(TeamPushRegistration(deviceToken: "aabbccdd", bundleID: "dev.dsh.Whale", environment: "sandbox"))
    try await client(t4).deletePushToken("aabbccdd")
    let pb = try reqJSONObject(t4.requests[0])
    #expect((t4.requests[0].url?.path, t4.requests[0].httpMethod, pb["platform"] as? String, pb["device_token"] as? String, pb["bundle_id"] as? String, pb["environment"] as? String) == ("/api/v1/push-tokens", "POST", "ios", "aabbccdd", "dev.dsh.Whale", "sandbox"))
    #expect((t4.requests[1].httpMethod, t4.requests[1].url?.path) == ("DELETE", "/api/v1/push-tokens/aabbccdd"))
    let wsReq = try #require(TeamHubClient(baseURL: F.baseURL, transport: RecordingTeamHubTransport()).channelRequest(teamID: F.teamID, token: "access-token", sinceSeq: 42))
    let wsURL = try #require(wsReq.url), wq = queryMap(wsURL)
    #expect((wsURL.scheme, wsURL.path, wsReq.value(forHTTPHeaderField: "Authorization"), wsReq.value(forHTTPHeaderField: "X-Team-Hub-Protocol-Version"), wsURL.query) == ("wss", "/api/v1/teams/\(F.teamID)/ws", "Bearer access-token", "1.0.0", "protocol_version=1.0.0&since_seq=42"))
    #expect((wq["protocol_version"], wq["since_seq"], wq["token"] == nil, !wsURL.absoluteString.contains("access-token")) == ("1.0.0", "42", true, true))
  }
  @Test(arguments: [
    ("QUESTION_ALREADY_ANSWERED", TeamHubErrorCode.questionAlreadyAnswered, 409, "Someone answered this question first."),
    ("QUESTION_NOT_PENDING", .questionNotPending, 409, "This question is no longer open."),
    ("INVALID_STATE_TRANSITION", .invalidStateTransition, 422, nil),
    ("ISSUE_NOT_FOUND", .issueNotFound, 404, "That issue is gone."),
    ("HOST_NOT_FOUND", .hostNotFound, 404, "The host that would run this is not registered with the hub."),
    ("MEMBER_NOT_FOUND", .memberNotFound, 404, "That person is not on this team."),
    ("USER_NOT_FOUND", .userNotFound, 404, "This address has no Whale account yet. Ask them to sign in to the Whale app once, then invite again."),
    ("ALREADY_MEMBER", .alreadyMember, 409, "That person is already on this team."),
    ("NOT_CONFIGURED", .notConfigured, 503, "This hub is not configured for that yet."),
  ] as [(String, TeamHubErrorCode, Int, String?)])
  func refusalCodesDecodeAndDescribe(wire: String, expectedCode: TeamHubErrorCode, expectedStatus: Int, sentence: String?) async {
    let t = RecordingTeamHubTransport(thResp(expectedStatus, F.error(wire)))
    do {
      _ = try await client(t).issue(teamID: F.teamID, issueID: F.issueID)
      Issue.record("\(wire) has to be thrown")
    } catch let error as TeamHubError {
      if case .refused(let status, let code, _) = error {
        #expect((status, code, code?.rawValue) == (expectedStatus, expectedCode, wire))
        if let sentence { #expect(error.errorDescription == sentence) }
        if expectedCode == .questionAlreadyAnswered { #expect(error.isQuestionAlreadyAnswered) }
        if expectedCode == .questionNotPending { #expect(error.isQuestionNotPending) }
      } else { Issue.record("expected refusal, got \(error)") }
    } catch { Issue.record("unexpected error: \(error)") }
  }
  @Test func aDeadConnectionIsATransportFailure() async throws {
    let t = RecordingTeamHubTransport.unreachable()
    await #expect(throws: (any Error).self) { try await client(t).members(teamID: F.teamID) }
    #expect(t.count == 1)
  }
}
