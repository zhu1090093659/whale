import Foundation
import Testing
@testable import RemoteKit
@Suite("team-hub store") @MainActor struct TeamHubStoreTests {
  private let F = TeamHubFixture.self
  private func decodeEvent(_ frame: String) throws -> TeamHubEvent {
    guard case .event(let e) = try TeamHubFrameCodec.decode(frame) else { throw ScriptedTeamHubError.noAnswerScripted }
    return e
  }
  private func member(_ id: String, role: String = "member") -> TeamMember {
    TeamMember(id: id, teamID: F.teamID, githubUserID: 1, githubUsername: "someone", displayName: "Someone", role: role, status: "active", createdAt: F.now, updatedAt: F.now)
  }
  private func issue(status: String, assigneeMemberID: String? = TeamHubFixture.memberID, reviewerMemberID: String? = TeamHubFixture.otherMemberID, creatorMemberID: String = TeamHubFixture.otherMemberID) -> TeamIssue {
    TeamIssue(id: F.issueID, teamID: F.teamID, issueNumber: 14, title: "Confirm API endpoint", status: status, creatorMemberID: creatorMemberID, assigneeType: assigneeMemberID == nil ? .agent : .member, assigneeMemberID: assigneeMemberID, assigneeAgentID: assigneeMemberID == nil ? F.agentID : nil, reviewerMemberID: reviewerMemberID, createdAt: F.now, updatedAt: F.now)
  }
  @Test func refreshInboxFillsAllFourLists() async throws {
    let (s, _) = makeTeamHubStore(thOK(F.inbox), thOK(F.memberList))
    await s.refreshInbox(); await s.refreshMembers()
    #expect((s.inbox.assigned.count, s.inbox.review.map(\.id), s.inbox.mentions.first?.comment.id, s.pendingQuestions.map(\.id)) == (1, [F.issueID], F.commentID, [F.questionID]))
    #expect((s.currentMember == nil, s.members.count, s.errorMessage == nil, s.issues.count) == (true, 2, true, 2))
  }
  @Test func loadIssueAndMoreActivity() async throws {
    let (s, t) = makeTeamHubStore(thOK(F.issueBody), thOK(F.commentList), thOK(F.activityPage), thOK(F.questionList), thOK(F.activityFirstPage))
    await s.loadIssue(id: F.issueID)
    #expect((s.issue(id: F.issueID)?.reviewerMemberID, s.comments(issueID: F.issueID).count, s.activity(issueID: F.issueID).first?.activityType, s.pendingQuestions(issueID: F.issueID).count) == (F.memberID, 1, "issue.settled_in_review", 1))
    #expect(t.requests.map(\.url?.path) == ["/api/v1/teams/\(F.teamID)/issues/\(F.issueID)", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/comments", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/activity", "/api/v1/teams/\(F.teamID)/questions"])
    await s.loadMoreActivity(issueID: F.issueID)
    #expect((s.activity(issueID: F.issueID).count, s.activityCursors[F.issueID] == nil, queryMap(t.requests.last?.url)["before"]) == (2, true, F.activityID))
  }
  @Test func markMentionReadDropsTheInboxRow() async throws {
    let (s, t) = makeTeamHubStore(thOK(F.inbox), thOK(F.ok))
    await s.refreshInbox(); await s.markMentionRead(commentID: F.commentID)
    #expect((s.inbox.mentions.isEmpty, t.requests.last?.url?.path) == (true, "/api/v1/teams/\(F.teamID)/inbox/mentions/\(F.commentID)/read"))
  }
  @Test func answeringAndConflictAndEmptyAnswer() async throws {
    let (s1, t1) = makeTeamHubStore(thOK(F.inbox), thOK(F.ok))
    await s1.refreshInbox(); #expect(s1.pendingQuestions.count == 1)
    #expect(await s1.answer(questionID: F.questionID, selected: ["Keep it"]))
    #expect((s1.pendingQuestions.isEmpty, s1.questionNotice == nil, try reqJSONObject(t1.lastRequest)["selected"] as? [String]) == (true, true, ["Keep it"]))
    let (s2, _) = makeTeamHubStore(thOK(F.inbox), thResp(409, F.questionAlreadyAnswered))
    await s2.refreshInbox()
    #expect(!(await s2.answer(questionID: F.questionID, custom: "Keep it")))
    #expect((s2.questionNotice, s2.pendingQuestions.isEmpty, s2.errorMessage == nil) == ("Someone answered this question first.", true, true))
    let (s3, t3) = makeTeamHubStore(thOK(F.inbox))
    await s3.refreshInbox()
    #expect(!(await s3.answer(questionID: F.questionID)))
    #expect((s3.errorMessage, t3.count) == ("Choose an answer or write one before sending.", 1))
  }
  @Test func answeredExpiredAndWithdrawnQuestionsAreHidden() async throws {
    let qs = [("answered", "ques_answered"), ("expired", "ques_expired"), ("dismissed", "ques_withdrawn")].map { F.question(status: $0.0).replacingOccurrences(of: F.questionID, with: $0.1) }.joined(separator: ",")
    let (s, _) = makeTeamHubStore(thOK(#"{"assigned":[],"review":[],"questions":[\#(qs)],"mentions":[]}"#))
    await s.refreshInbox()
    #expect((s.errorMessage == nil, s.questions.count, s.pendingQuestions.isEmpty) == (true, 3, true))
  }
  @Test func rejectionValidatesAndReturnsCard() async throws {
    let (s0, t0) = makeTeamHubStore()
    #expect(await s0.reject(issueID: F.issueID, instructions: "   \n") == .failed)
    #expect((s0.errorMessage, t0.count) == ("Rework instructions are required to send work back.", 0))
    let sentBack = F.issue(status: "assigned", assigneeType: "member", assigneeMemberID: F.memberID, reviewerMemberID: nil)
    let (s, t) = makeTeamHubStore(thOK(F.inbox), thOK(F.reviewRejected), thOK(F.issueBody(sentBack)), thOK(F.activityPage("issue.rework_requested")), thOK(F.inbox(assigned: [sentBack])))
    await s.refreshInbox(); #expect(s.inbox.review.map(\.id) == [F.issueID])
    #expect(await s.reject(issueID: F.issueID, instructions: " Keep the old name ") == .accepted)
    let post = try #require(t.requests.first { $0.httpMethod == "POST" })
    #expect((post.url?.path, try reqJSONObject(post)["instructions"] as? String) == ("/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/review/reject", "Keep the old name"))
    #expect((s.issue(id: F.issueID)?.status, s.issue(id: F.issueID)?.statusLabel, s.inbox.review.isEmpty, s.inbox.assigned.map(\.id), s.activity(issueID: F.issueID).first?.activityType, s.errorMessage == nil) == ("assigned", "Assigned", true, [F.issueID], "issue.rework_requested", true))
  }
  @Test func approvalFailure422AndInFlight() async throws {
    let done = F.issue(status: "done")
    let (s1, t1) = makeTeamHubStore(thOK(F.inbox), thOK(F.reviewApproved), thOK(F.issueBody(done)), thOK(F.activityPage("issue.approved")), thOK(F.inbox(assigned: [F.issue(id: F.otherIssueID, number: 12, status: "assigned", assigneeType: "member", assigneeMemberID: F.memberID)])))
    await s1.refreshInbox(); #expect(await s1.approve(issueID: F.issueID) == .accepted)
    #expect(t1.requests.map(\.url?.path) == ["/api/v1/teams/\(F.teamID)/inbox", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/review/approve", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)/activity", "/api/v1/teams/\(F.teamID)/inbox"])
    #expect((s1.issue(id: F.issueID)?.status, s1.issue(id: F.issueID)?.statusLabel, s1.inbox.review.isEmpty, s1.activity(issueID: F.issueID).first?.activityType, s1.errorMessage == nil, s1.isWriting) == ("done", "Done", true, "issue.approved", true, false))
    let (s2, _) = makeTeamHubStore(thOK(F.inbox))
    await s2.refreshInbox(); let before = s2.issue(id: F.issueID)
    let fail = await s2.approve(issueID: F.issueID)
    #expect((fail, fail.isSettled, s2.errorMessage != nil, s2.issue(id: F.issueID) == before, s2.inbox.review.map(\.id), s2.isWriting) == (.failed, false, true, true, [F.issueID], false))
    let (s3, t3) = makeTeamHubStore(thOK(F.inbox), thResp(422, F.invalidStateTransition), thOK(F.issueBody(done)), thOK(F.activityPage("issue.approved")), thOK(F.inbox()))
    await s3.refreshInbox(); let moved = await s3.approve(issueID: F.issueID)
    #expect((moved, moved.isSettled, s3.errorMessage == nil, s3.issue(id: F.issueID)?.status, s3.inbox.review.isEmpty, t3.requests.count) == (.alreadyMoved, true, true, "done", true, 5))
    let (s4, t4) = makeTeamHubStore(thOK(F.reviewApproved), thOK(F.issueBody(done)), thOK(F.activityPage("issue.approved")), thOK(F.inbox()))
    let rec = InFlightRecord(); t4.onRequest = { rec.record(s4.isWriting) }
    #expect((await s4.approve(issueID: F.issueID), rec.seen, s4.isWriting) == (.accepted, [true, true, true, true], false))
  }
  @Test func commentCreateIssueAndActionPatch() async throws {
    let (s1, _) = makeTeamHubStore(thOK(F.issueBody), thOK(F.commentList), thOK(F.activityFirstPage), thOK(F.questionList), thResp(201, F.commentBody.replacingOccurrences(of: F.commentID, with: "comm_01j7b5w8m4f9q2e3r6t1y8u4iz")))
    await s1.loadIssue(id: F.issueID); #expect(s1.errorMessage == nil)
    #expect(await s1.postComment(issueID: F.issueID, content: "On it."))
    #expect(s1.comments(issueID: F.issueID).count == 2)
    let (s2, _) = makeTeamHubStore(thResp(201, F.issueBody))
    #expect((await s2.createIssue(TeamIssueDraft(title: "Confirm API endpoint"))?.id, s2.issues.map(\.id)) == (F.issueID, [F.issueID]))
    let (s3, t3) = makeTeamHubStore(thOK(F.issueBody))
    #expect(await s3.perform(.submitForReview, on: F.issueID))
    let req = try #require(t3.lastRequest), body = try reqJSONObject(req)
    #expect((req.httpMethod, req.url?.path, body["status"] as? String, body.count) == ("PATCH", "/api/v1/teams/\(F.teamID)/issues/\(F.issueID)", "in_review", 1))
  }
  @Test func realtimeEventsAndResync() async throws {
    let (s1, _) = makeTeamHubStore(thOK(F.issueBody), thOK(F.commentList), thOK(F.activityFirstPage), thOK(F.questionList))
    await s1.loadIssue(id: F.issueID); let before = s1.comments(issueID: F.issueID).count
    #expect((s1.apply(.event(try decodeEvent(F.commentCreatedFrame))), s1.comments(issueID: F.issueID).count, s1.lastEventSeq) == (.nothing, before, 5))
    #expect((s1.apply(.resyncRequired(reason: "buffer overflow", latestSeq: 4096)), s1.comments(issueID: F.issueID).isEmpty, s1.activity(issueID: F.issueID).isEmpty, s1.questions.isEmpty) == (.inbox, true, true, true))
    let (s2, _) = makeTeamHubStore(thOK(F.identity))
    await s2.refreshIdentity(); #expect(s2.currentMember?.githubUsername == "mei")
    #expect(s2.apply(.event(try decodeEvent(F.commentCreatedFrame))) == .inbox)
    let (s3, _) = makeTeamHubStore()
    #expect((s3.apply(.event(try decodeEvent(F.questionCreatedFrame))), s3.pendingQuestions.map(\.id)) == (.inbox, [F.questionID]))
    _ = s3.apply(.event(try decodeEvent(F.questionAnsweredFrame))); #expect(s3.pendingQuestions.isEmpty)
    #expect(s3.apply(.event(try decodeEvent(F.issueStatusChangedFrame))) == .issue(F.issueID))
    let (s4, t4) = makeTeamHubStore(thOK(F.inbox))
    await s4.refreshInbox(); #expect(s4.inbox.review.count == 1)
    let statusEvt = try decodeEvent(F.eventFrame(seq: 9, name: "issue.status_changed", payload: #"{"issue_id":"\#(F.issueID)","old_status":"in_review","new_status":"done"}"#))
    #expect((s4.apply(.event(statusEvt)), s4.issue(id: F.issueID)?.status, s4.inbox.review.isEmpty, s4.lastEventSeq, t4.count) == (.issue(F.issueID), "done", true, 9, 1))
    let (s5, _) = makeTeamHubStore(thOK(F.inbox))
    await s5.refreshInbox()
    let appEvt = try decodeEvent(F.eventFrame(seq: 10, name: "issue.approved", payload: #"{"issue_id":"\#(F.issueID)"}"#))
    #expect((s5.apply(.event(appEvt)), s5.issue(id: F.issueID)?.status, s5.inbox.review.isEmpty) == (.issue(F.issueID), "done", true))
    let s6 = TeamHubStore(account: makeTeamHubAccount(.unreachable())); s6.setTeam(F.teamID)
    await s6.refreshInbox(); #expect((s6.errorMessage != nil, s6.inbox.isEmpty) == (true, true))
  }
  @Test func hydrateAndAgentLookup() {
    let (s, _) = makeTeamHubStore()
    let m = TeamMember(id: F.memberID, teamID: F.teamID, githubUserID: 42, githubUsername: "mei", displayName: "Mei Lin", createdAt: F.now, updatedAt: F.now)
    let iss = issue(status: "in_review", assigneeMemberID: nil, reviewerMemberID: F.memberID)
    let c = TeamComment(id: F.commentID, teamID: F.teamID, issueID: F.issueID, authorType: "human", authorMemberID: F.otherMemberID, content: "@mei can you check the error path?", createdAt: F.now, updatedAt: F.now)
    let a = TeamActivity(id: F.activityID, issueID: F.issueID, actorType: "host", actorID: F.hostID, activityType: "issue.settled_in_review", createdAt: F.now)
    let q = TeamQuestion(id: F.questionID, issueID: F.issueID, text: "Keep the old capability name?", options: [TeamQuestionOption(label: "Keep it")], status: "pending", createdAt: F.now)
    s.hydrate(members: [m], agents: [TeamHubAgent(id: "agent_1", name: "qa-bot", hostID: "host_1", ownerMemberID: "mem_1", hostStatus: "online")], issues: [iss], inbox: TeamInbox(review: [iss], questions: [q], mentions: [TeamInboxMention(comment: c, issueID: F.issueID)]), comments: [F.issueID: [c]], activity: [F.issueID: [a]])
    #expect((s.members.count, s.inbox.review.count, s.pendingQuestions.count, s.comments(issueID: F.issueID).count, s.activity(issueID: F.issueID).count, s.inbox.mentions.count) == (1, 1, 1, 1, 1, 1))
    #expect((s.agentName(id: "agent_1"), s.agentName(id: "agent_unknown"), s.agentName(id: nil)) == ("qa-bot", nil, nil))
  }
  @Test func actionAndReviewPermissions() {
    let me = member(F.memberID), other = member(F.otherMemberID), stranger = member("mem_stranger"), admin = member("mem_admin", role: "admin")
    let withRev = issue(status: "assigned", reviewerMemberID: F.otherMemberID), noRev = issue(status: "assigned", reviewerMemberID: nil)
    #expect((TeamHubStore.allows(.submitForReview, issue: withRev, member: me), TeamHubStore.allows(.complete, issue: withRev, member: me), TeamHubStore.allows(.complete, issue: noRev, member: me), TeamHubStore.allows(.submitForReview, issue: noRev, member: me)) == (true, false, true, false))
    #expect((TeamHubStore.allows(.retry, issue: issue(status: "failed"), member: me), TeamHubStore.allows(.retry, issue: issue(status: "assigned"), member: me), TeamHubStore.allows(.cancel, issue: issue(status: "running"), member: me), TeamHubStore.allows(.cancel, issue: issue(status: "done"), member: me), TeamHubStore.allows(.cancel, issue: issue(status: "canceled"), member: me)) == (true, false, true, false, false))
    let otherFailed = issue(status: "failed", assigneeMemberID: F.otherMemberID)
    #expect((TeamHubStore.allows(.retry, issue: otherFailed, member: stranger), TeamHubStore.allows(.retry, issue: otherFailed, member: admin), TeamHubStore.allows(.retry, issue: otherFailed, member: nil)) == (false, true, false))
    let inRev = issue(status: "in_review", reviewerMemberID: F.otherMemberID)
    #expect((TeamHubStore.allowsReview(inRev, member: other), TeamHubStore.allowsReview(inRev, member: admin), TeamHubStore.allowsReview(inRev, member: stranger), TeamHubStore.allowsReview(issue(status: "running"), member: other)) == (true, true, false, false))
    let stale = TeamInbox(review: [issue(status: "in_review", reviewerMemberID: F.memberID)])
    #expect((TeamHubStore.allowsReview(issue(status: "done", reviewerMemberID: F.memberID), member: me, reviewing: stale), TeamHubStore.allowsReview(issue(status: "in_review", reviewerMemberID: F.memberID), member: me, reviewing: stale), TeamHubStore.allowsReview(inRev, member: me, reviewing: stale)) == (false, true, true))
  }
}
