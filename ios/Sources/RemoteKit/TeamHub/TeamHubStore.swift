import Foundation
import Observation

public enum TeamHubRefreshHint: Equatable, Sendable {
  case nothing, inbox, issue(String)
  public static func combined(_ lhs: TeamHubRefreshHint, _ rhs: TeamHubRefreshHint) -> TeamHubRefreshHint {
    switch (lhs, rhs) {
    case (.nothing, let other), (let other, .nothing): return other
    case (.inbox, _), (_, .inbox): return .inbox
    case (.issue(let a), .issue(let b)): return a == b ? lhs : .inbox
    }
  }
}

public enum TeamHubReviewOutcome: Equatable, Sendable {
  case accepted, alreadyMoved, failed
  public var isSettled: Bool { self != .failed }
}

@Observable @MainActor
public final class TeamHubStore {
  public private(set) var members: [TeamMember] = []
  public private(set) var agents: [TeamHubAgent] = []
  public private(set) var issues: [TeamIssue] = []
  public private(set) var inbox: TeamInbox = .empty
  public private(set) var questions: [String: TeamQuestion] = [:]
  public private(set) var comments: [String: [TeamComment]] = [:]
  public private(set) var activity: [String: [TeamActivity]] = [:]
  public private(set) var activityCursors: [String: String] = [:]
  public private(set) var isLoading = false
  public private(set) var isWriting = false
  public private(set) var errorMessage: String?
  public private(set) var questionNotice: String?
  public private(set) var teamID: String?
  public private(set) var closedQuestions: Set<String> = []
  public private(set) var lastEventSeq = 0
  private let account: TeamHubAccount
  private let log: EventLog?
  public init(account: TeamHubAccount, log: EventLog? = nil) { self.account = account; self.log = log }
  public func setTeam(_ teamID: String?) {
    guard teamID != self.teamID else { return }
    self.teamID = teamID; reset()
  }
  public var currentMember: TeamMember? { account.member }
  public var pendingQuestions: [TeamQuestion] {
    questions.values.filter { $0.isOpen && !closedQuestions.contains($0.id) }.sorted { $0.createdAt > $1.createdAt }
  }
  public func pendingQuestions(issueID: String) -> [TeamQuestion] { pendingQuestions.filter { $0.issueID == issueID } }
  public func issue(id: String) -> TeamIssue? {
    issues.first { $0.id == id } ?? (inbox.assigned + inbox.review).first { $0.id == id }
  }
  public func member(id: String) -> TeamMember? { members.first { $0.id == id } }
  public func memberName(id: String?) -> String? { id.flatMap { member(id: $0)?.displayName } }
  public func agentName(id: String?) -> String? { id.flatMap { id in agents.first { $0.id == id }?.name } }
  public func comments(issueID: String) -> [TeamComment] { (comments[issueID] ?? []).sorted { $0.createdAt < $1.createdAt } }
  public func activity(issueID: String) -> [TeamActivity] { activity[issueID] ?? [] }
  public func clearError() { errorMessage = nil }

  // MARK: - Reads
  public func refreshIdentity() async {
    do { try await account.refreshIdentity() }
    catch { errorMessage = Self.sentence(for: error); log?.write("TEAM", "me failed: \(Self.rawDescription(error))") }
  }
  public func refreshAgents() async { await teamRead("agents") { c, t in self.agents = try await c.agents(teamID: t) } }
  public func refreshMembers() async { await teamRead("members") { c, t in self.members = try await c.members(teamID: t) } }
  public func refreshInbox() async {
    await teamRead("inbox") { c, t in self.adoptInbox(try await c.inbox(teamID: t)) }
  }
  public func refreshIssues(status: String? = nil, assignee: String? = nil) async {
    await teamRead("issues") { c, t in self.issues = try await c.issues(teamID: t, status: status, assignee: assignee) }
  }
  public func loadIssue(id: String) async {
    await teamRead("issue") { c, t in
      self.merge(issues: [try await c.issue(teamID: t, issueID: id)])
      self.comments[id] = try await c.comments(teamID: t, issueID: id)
      let page = try await c.activity(teamID: t, issueID: id)
      self.activity[id] = page.activity; self.activityCursors[id] = page.nextCursor
      for q in try await c.questions(teamID: t, issueID: id) { self.questions[q.id] = q }
    }
  }
  public func loadMoreActivity(issueID: String) async {
    guard let cursor = activityCursors[issueID] else { return }
    await teamRead("activity") { c, t in
      let page = try await c.activity(teamID: t, issueID: issueID, before: cursor)
      self.activity[issueID, default: []].append(contentsOf: page.activity)
      self.activityCursors[issueID] = page.nextCursor
    }
  }
  public func markMentionRead(commentID: String) async {
    _ = await teamWrite("mention.read") { c, t in
      try await c.markMentionRead(teamID: t, commentID: commentID)
      self.inbox = TeamInbox(assigned: self.inbox.assigned, review: self.inbox.review, questions: self.inbox.questions, mentions: self.inbox.mentions.filter { $0.comment.id != commentID })
    }
  }

  // MARK: - Writes
  @discardableResult
  public func createIssue(_ draft: TeamIssueDraft) async -> TeamIssue? {
    var created: TeamIssue?
    let ok = await teamWrite("issue.create") { c, t in
      let issue = try await c.createIssue(teamID: t, draft: draft)
      created = issue; self.merge(issues: [issue])
    }
    return ok ? created : nil
  }
  @discardableResult
  public func invite(email: String, role: String) async -> TeamMember? {
    let address = email.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !address.isEmpty else { return nil }
    var invited: TeamMember?
    guard await teamWrite("member.invite", { c, t in invited = try await c.inviteMember(teamID: t, email: address, role: role) }) else { return nil }
    await refreshMembers()
    return invited
  }
  @discardableResult
  public func postComment(issueID: String, content: String) async -> Bool {
    await teamWrite("comment.create") { c, t in self.append(try await c.postComment(teamID: t, issueID: issueID, content: content)) }
  }
  @discardableResult
  public func approve(issueID: String) async -> TeamHubReviewOutcome {
    await review("review.approve", issueID: issueID) { try await $0.approve(teamID: $1, issueID: issueID).status }
  }
  @discardableResult
  public func reject(issueID: String, instructions: String) async -> TeamHubReviewOutcome {
    let text = instructions.trimmingCharacters(in: .whitespacesAndNewlines)
    guard !text.isEmpty else { errorMessage = "Rework instructions are required to send work back."; return .failed }
    return await review("review.reject", issueID: issueID) { try await $0.reject(teamID: $1, issueID: issueID, instructions: text).status }
  }
  @discardableResult
  public func answer(questionID: String, selected: [String] = [], custom: String? = nil) async -> Bool {
    guard let teamID else { return false }
    guard let answer = TeamQuestionAnswer(selected: selected, custom: custom) else {
      errorMessage = "Choose an answer or write one before sending."; return false
    }
    questionNotice = nil; isWriting = true; errorMessage = nil; defer { isWriting = false }
    do {
      try await account.reauthorized { try await $0.answer(teamID: teamID, questionID: questionID, answer: answer) }
      closedQuestions.insert(questionID); log?.write("TEAM", "question \(questionID) answered here"); return true
    } catch let error as TeamHubError where error.isQuestionAlreadyAnswered || error.isQuestionNotPending {
      closedQuestions.insert(questionID); questionNotice = error.errorDescription
      log?.write("TEAM", "question \(questionID) was already resolved: \(Self.rawDescription(error))"); return false
    } catch {
      errorMessage = Self.sentence(for: error); log?.write("TEAM", "answer failed: \(Self.rawDescription(error))"); return false
    }
  }

  // MARK: - §4 matrix
  public enum IssueAction: String, Sendable, CaseIterable {
    case submitForReview = "in_review", complete = "done", retry = "assigned", cancel = "canceled"
    public var title: String {
      switch self {
      case .submitForReview: "Submit for review"
      case .complete: "Complete"
      case .retry: "Retry"
      case .cancel: "Cancel issue"
      }
    }
  }
  public static func allows(_ action: IssueAction, issue: TeamIssue, member: TeamMember?) -> Bool {
    guard let member else { return false }
    let isAssignee = issue.assigneeType == .member && issue.assigneeMemberID == member.id
    let maySteer = member.role == "admin" || isAssignee || issue.creatorMemberID == member.id
    switch action {
    case .submitForReview: return isAssignee && issue.statusKind == .assigned && issue.reviewerMemberID != nil
    case .complete: return isAssignee && issue.statusKind == .assigned && issue.reviewerMemberID == nil
    case .retry: return issue.statusKind == .failed && maySteer
    case .cancel: return issue.statusKind.map { !$0.isTerminal } == true && maySteer
    }
  }
  public static func allowsReview(_ issue: TeamIssue, member: TeamMember?, reviewing inbox: TeamInbox = .empty) -> Bool {
    guard issue.statusKind == .inReview, let member else { return false }
    return inbox.review.contains(where: { $0.id == issue.id }) || member.role == "admin" || issue.reviewerMemberID == member.id
  }
  @discardableResult
  public func perform(_ action: IssueAction, on issueID: String) async -> Bool {
    await teamWrite("issue.status") { c, t in
      self.merge(issues: [try await c.patchIssue(teamID: t, issueID: issueID, patch: TeamIssuePatch(status: TeamIssueStatus(rawValue: action.rawValue)))])
    }
  }

  // MARK: - Events (§9)
  @discardableResult
  public func apply(_ update: TeamHubChannelUpdate) -> TeamHubRefreshHint {
    switch update {
    case .event(let event): lastEventSeq = max(lastEventSeq, event.seq); return apply(event)
    case .resyncRequired(let reason, let latestSeq):
      log?.write("TEAM", "resync required (\(reason), latest \(latestSeq)); snapshots dropped")
      activity.removeAll(); activityCursors.removeAll(); comments.removeAll(); questions.removeAll(); closedQuestions.removeAll()
      return .inbox
    case .pong, .ignored: return .nothing
    }
  }
  private func apply(_ event: TeamHubEvent) -> TeamHubRefreshHint {
    guard let name = event.name else {
      let status = event.rawName == "issue.approved" ? TeamIssueStatus.done.rawValue : (event.rawName == "issue.rejected" ? TeamIssueStatus.assigned.rawValue : nil)
      guard let status, let issueID = event.payload.string("issue_id") else { return .nothing }
      settle(issueID: issueID, status: status); return .issue(issueID)
    }
    switch name {
    case .issueCreated, .issueUpdated:
      guard let issue = decode(TeamIssue.self, from: event.payload["issue"]) else { return .inbox }
      merge(issues: [issue]); return .issue(issue.id)
    case .issueStatusChanged:
      guard let issueID = event.payload.string("issue_id") else { return .inbox }
      if let status = event.payload.string("new_status") { settle(issueID: issueID, status: status) }
      return .issue(issueID)
    case .issueClaimed, .issueRework: return event.payload.string("issue_id").map(TeamHubRefreshHint.issue) ?? .inbox
    case .commentCreated:
      guard let comment = decode(TeamComment.self, from: event.payload["comment"]) else { return .nothing }
      append(comment)
      return currentMember.map { TeamMention.mentions($0, in: comment.content) ? .inbox : .nothing } ?? .nothing
    case .commentMentioned, .hostStatusChanged: return .nothing
    case .questionCreated:
      guard let q = decode(TeamQuestion.self, from: event.payload["question"]) else { return .inbox }
      questions[q.id] = q; closedQuestions.remove(q.id); return .inbox
    case .questionAnswered:
      if let id = event.payload.string("question_id") { closedQuestions.insert(id) }
      return .inbox
    case .questionExpired, .questionWithdrawn:
      if let id = event.payload.string("question_id") { closedQuestions.insert(id) }
      return event.payload.string("issue_id").map(TeamHubRefreshHint.issue) ?? .inbox
    }
  }
  #if DEBUG
  public func hydrate(
    members: [TeamMember], agents: [TeamHubAgent] = [], issues: [TeamIssue], inbox: TeamInbox,
    comments: [String: [TeamComment]] = [:], activity: [String: [TeamActivity]] = [:], activityCursors: [String: String] = [:]
  ) {
    self.members = members; self.agents = agents; self.issues = issues; self.inbox = inbox
    for q in inbox.questions { self.questions[q.id] = q }
    self.comments = comments; self.activity = activity; self.activityCursors = activityCursors
    log?.write("TEAM", "DEBUG fixture hydrated: \(issues.count) issue(s), \(inbox.questions.count) question(s), \(issues.count) row(s), no hub is called")
  }
  #endif

  // MARK: - Internals
  private func teamRead(_ label: String, _ body: (TeamHubClient, String) async throws -> Void) async {
    guard let teamID else { return }
    isLoading = true; errorMessage = nil; defer { isLoading = false }
    do { try await account.reauthorized { try await body($0, teamID) } }
    catch { errorMessage = Self.sentence(for: error); log?.write("TEAM", "\(label) failed: \(Self.rawDescription(error))") }
  }
  private func teamWrite(_ label: String, _ body: (TeamHubClient, String) async throws -> Void) async -> Bool {
    guard let teamID else { return false }
    isWriting = true; errorMessage = nil; defer { isWriting = false }
    do { try await account.reauthorized { try await body($0, teamID) }; return true }
    catch { errorMessage = Self.sentence(for: error); log?.write("TEAM", "\(label) failed: \(Self.rawDescription(error))"); return false }
  }
  private func review(_ label: String, issueID: String, _ body: (TeamHubClient, String) async throws -> String?) async -> TeamHubReviewOutcome {
    guard let teamID else { return .failed }
    isWriting = true; errorMessage = nil; defer { isWriting = false }
    do {
      if let status = try await account.reauthorized({ try await body($0, teamID) }) { settle(issueID: issueID, status: status) }
      await reloadAfterReview(issueID: issueID); return .accepted
    } catch let error as TeamHubError where error.isInvalidStateTransition {
      log?.write("TEAM", "\(label) answers that the issue already moved: \(Self.rawDescription(error)); re-reading")
      await reloadAfterReview(issueID: issueID); return .alreadyMoved
    } catch {
      errorMessage = Self.sentence(for: error); log?.write("TEAM", "\(label) failed: \(Self.rawDescription(error))"); return .failed
    }
  }
  private func reloadAfterReview(issueID: String) async {
    guard let teamID else { return }
    do {
      try await account.reauthorized { client in
        self.merge(issues: [try await client.issue(teamID: teamID, issueID: issueID)])
        let page = try await client.activity(teamID: teamID, issueID: issueID)
        self.activity[issueID] = page.activity; self.activityCursors[issueID] = page.nextCursor
        self.adoptInbox(try await client.inbox(teamID: teamID))
      }
    } catch { log?.write("TEAM", "re-read after review failed: \(Self.rawDescription(error))") }
  }
  private func adoptInbox(_ inbox: TeamInbox) {
    self.inbox = inbox
    for q in inbox.questions { questions[q.id] = q }
    merge(issues: inbox.assigned + inbox.review)
  }
  private func settle(issueID: String, status: String) {
    if let i = issues.firstIndex(where: { $0.id == issueID }) { issues[i] = issues[i].with(status: status) }
    guard status != TeamIssueStatus.inReview.rawValue, inbox.review.contains(where: { $0.id == issueID }) else { return }
    inbox = TeamInbox(assigned: inbox.assigned, review: inbox.review.filter { $0.id != issueID }, questions: inbox.questions, mentions: inbox.mentions)
  }
  private func reset() {
    members = []; agents = []; issues = []; inbox = .empty; questions = [:]; comments = [:]
    activity = [:]; activityCursors = [:]; closedQuestions = []; errorMessage = nil; questionNotice = nil; lastEventSeq = 0
  }
  private func merge(issues incoming: [TeamIssue]) {
    for issue in incoming {
      if let i = issues.firstIndex(where: { $0.id == issue.id }) { issues[i] = issue } else { issues.append(issue) }
    }
    issues.sort { $0.issueNumber > $1.issueNumber }
  }
  private func append(_ comment: TeamComment) {
    guard var thread = comments[comment.issueID], !thread.contains(where: { $0.id == comment.id }) else { return }
    thread.append(comment); comments[comment.issueID] = thread
  }
  private func decode<T: Decodable>(_ type: T.Type, from payload: JSONValue?) -> T? {
    guard let payload, let data = try? JSONEncoder().encode(payload) else { return nil }
    return try? TeamHubClient.decoder.decode(type, from: data)
  }
  private static func sentence(for error: any Error) -> String {
    (error as? any LocalizedError)?.errorDescription ?? error.localizedDescription
  }
  private static func rawDescription(_ error: any Error) -> String {
    if case TeamHubError.refused(let status, let code, let message) = error {
      return "status \(status) \(code?.rawValue ?? "-")\(message.map { ": \($0)" } ?? "")"
    }
    return error.localizedDescription
  }
}
