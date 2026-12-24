import Foundation
import Testing
@testable import RemoteKit
@Suite("work items") struct WorkItemsTests {
  private static let stamp = Date(timeIntervalSince1970: 1_793_232_000)
  private func issue(_ id: String, number: Int, status: String, agent: String? = nil, member: String? = nil, host: String? = nil, updated: TimeInterval = 0) -> TeamIssue {
    TeamIssue(id: id, teamID: "team_1", issueNumber: number, title: "Issue \(number)", status: status, creatorMemberID: "mem_ren", assigneeType: agent != nil ? .agent : (member != nil ? .member : nil), assigneeMemberID: member, assigneeAgentID: agent, executingHostID: host, createdAt: Self.stamp, updatedAt: Self.stamp.addingTimeInterval(updated))
  }
  private func mirror(_ cardID: String, issueID: String, number: Int, agent: String = "qa-bot", open: Bool = false, updated: Int = 0) -> BoardTask {
    BoardTask(id: cardID, title: "#\(number) Issue \(number)", prompt: "Team issue \(issueID) (issue #\(number)) claimed for agent \(agent).\n\nIssue \(number)", status: open ? "running" : "done", updatedAt: updated, executions: [BoardExecution(id: cardID + "-x", startedAt: 1, endedAt: open ? nil : 2)])
  }
  private let agents = [TeamHubAgent(id: "agent_qa", name: "qa-bot", hostID: "host_a", ownerMemberID: "mem_ren", hostStatus: "online"), TeamHubAgent(id: "agent_rel", name: "release-bot", hostID: "host_b", ownerMemberID: "mem_mei", hostStatus: "offline")]
  @Test func mirrorPromptYieldsTheExactIssueID() {
    let link = TeamMirrorLink.parse(prompt: "Team issue issue_01j7 (issue #11) claimed for agent qa-bot.\n\nBody")
    #expect(link == TeamMirrorLink(issueID: "issue_01j7", issueNumber: 11, agentName: "qa-bot"))
  }
  @Test func aPromptThatOnlyMentionsAnIssueIsALocalCard() {
    #expect(TeamMirrorLink.parse(prompt: "Fix the Team issue issue_01j7 (issue #11) bug") == nil)
    #expect(TeamMirrorLink.parse(prompt: "Write the release note") == nil)
    #expect(TeamMirrorLink.parse(prompt: "") == nil)
  }
  @Test func aMirrorLineThatDoesNotOpenThePromptIsALocalCard() {
    #expect(TeamMirrorLink.parse(prompt: " Team issue issue_01j7 (issue #11) claimed for agent qa-bot.") == nil)
    #expect(TeamMirrorLink.parse(prompt: "\nTeam issue issue_01j7 (issue #11) claimed for agent qa-bot.") == nil)
    #expect(TeamMirrorLink.parse(prompt: "Rework.\n\nTeam issue issue_01j7 (issue #11) claimed for agent qa-bot.") == nil)
  }
  private func wire(_ text: String) -> BoardTask? {
    guard let value = try? JSONDecoder().decode(JSONValue.self, from: Data(text.utf8)) else { return nil }
    return BoardTask.parse(value)
  }
  @Test func theCardsOwnPayloadIsTheJoinKey() throws {
    let card = try #require(wire("""
    {"id":"task-m","title":"#11 Confirm the hello capability name","status":"running",
     "prompt":"Rewritten by hand, no team line",
     "integrations":{"task-board-team":{"issueId":"issue_01j7","issueNumber":11,
       "leaseExpiresAt":1793321214072,"agentId":"agent_qa","leaseToken":"lt_secret"}}}
    """))
    let link = try #require(TeamMirrorLink.of(card))
    #expect(link.issueID == "issue_01j7")
    #expect(link.issueNumber == 11)
    #expect(link.agentID == "agent_qa")
    #expect(link.leaseExpiresAt == 1_793_321_214_072)
    #expect(link.agentName == nil)
  }
  @Test func thePayloadOutranksAPromptLineThatDisagrees() throws {
    let card = try #require(wire("""
    {"id":"task-m","title":"#11 Mirror","status":"running",
     "prompt":"Team issue issue_prompt (issue #11) claimed for agent qa-bot.\\n\\nBody",
     "integrations":{"task-board-team":{"issueId":"issue_payload","issueNumber":11,"agentId":"agent_qa"}}}
    """))
    let link = try #require(TeamMirrorLink.of(card))
    #expect(link.issueID == "issue_payload")
    #expect(link.agentID == "agent_qa")
    #expect(link.agentName == nil)
  }
  @Test func aCardWithoutAPayloadStillJoinsThroughThePromptLine() throws {
    let card = try #require(wire("""
    {"id":"task-m","title":"#11 Mirror","status":"running",
     "prompt":"Team issue issue_01j7 (issue #11) claimed for agent qa-bot.\\n\\nBody"}
    """))
    #expect(card.team == nil)
    let link = try #require(TeamMirrorLink.of(card))
    #expect(link.issueID == "issue_01j7")
    #expect(link.agentName == "qa-bot")
    #expect(link.agentID == nil)
    #expect(link.leaseExpiresAt == nil)
  }
  @Test func aPayloadThatNamesNoIssueNumberFallsBackToThePromptLine() throws {
    let card = try #require(wire("""
    {"id":"task-m","title":"#11 Mirror","status":"running",
     "prompt":"Team issue issue_prompt (issue #11) claimed for agent qa-bot.",
     "integrations":{"task-board-team":{"issueId":"issue_payload"}}}
    """))
    #expect(card.team?.issueID == "issue_payload")
    #expect(TeamMirrorLink.of(card)?.issueID == "issue_prompt")
  }
  @Test func aMirrorWithNoIssueHereNamesItsAgentFromThePayload() throws {
    let card = try #require(wire("""
    {"id":"task-m","title":"#12 Confirm the hello capability name","prompt":"","status":"done",
     "integrations":{"task-board-team":{"issueId":"issue_12","issueNumber":12,"agentId":"agent_rel"}}}
    """))
    let items = WorkItems.build(cards: [card], issues: [], members: [], agents: agents)
    let only = try #require(items.first)
    #expect(items.count == 1)
    #expect(only.source == .unresolvedMirror)
    #expect(only.teamReference == "#12")
    #expect(only.title == "Confirm the hello capability name")
    #expect(only.assignee == .agent(name: "release-bot", hostOnline: false))
  }
  @Test func theLeaseInstantIsSaidInWordsAndNothingElse() throws {
    let ahead = Int((Date().timeIntervalSince1970 * 1000).rounded()) + 20 * 60 * 1000
    let behind = Int((Date().timeIntervalSince1970 * 1000).rounded()) - 20 * 60 * 1000
    let running = try #require(wire("""
    {"id":"task-a","title":"#13 Mirror","status":"running","prompt":"",
     "integrations":{"task-board-team":{"issueId":"issue_13","issueNumber":13,"leaseExpiresAt":\(ahead)}}}
    """))
    let lapsed = try #require(wire("""
    {"id":"task-b","title":"#14 Mirror","status":"done","prompt":"",
     "integrations":{"task-board-team":{"issueId":"issue_14","issueNumber":14,"leaseExpiresAt":\(behind)}}}
    """))
    #expect(TeamMirrorLink.of(running)?.leaseWord()?.hasPrefix("lease ends") == true)
    #expect(TeamMirrorLink.of(lapsed)?.leaseWord()?.hasPrefix("lease ended") == true)
    let noLease = try #require(wire("""
    {"id":"task-c","title":"#15 Mirror","status":"todo","prompt":"",
     "integrations":{"task-board-team":{"issueId":"issue_15","issueNumber":15}}}
    """))
    #expect(TeamMirrorLink.of(noLease)?.leaseWord() == nil)
  }
  @Test func aMirroredIssueIsOneRowCarryingBothSides() {
    let card = mirror("task-m", issueID: "issue_11", number: 11, open: true)
    let local = BoardTask(id: "task-l", title: "Local", status: "todo")
    let items = WorkItems.build(cards: [local, card], issues: [issue("issue_11", number: 11, status: "running", agent: "agent_qa", host: "host_a")], members: [], agents: agents)
    #expect(items.count == 2)
    #expect(items.map(\.id) == ["card:task-l", "issue:issue_11"])
    let merged = items[1]
    #expect(merged.source == .team)
    #expect(merged.card?.id == "task-m")
    #expect(merged.execution == .thisHost(running: true))
    #expect(merged.assignee == .agent(name: "qa-bot", hostOnline: true))
    #expect(merged.title == "Issue 11")
    #expect(items[0].source == .local)
    #expect(items[0].assignee == .none)
  }
  @Test func anIssueWithNoMirrorSaysWhereItRunsOrThatNothingDoes() {
    let items = WorkItems.build(cards: [], issues: [issue("issue_15", number: 15, status: "waiting_host", agent: "agent_rel", updated: 30), issue("issue_13", number: 13, status: "running", agent: "agent_qa", host: "host_z", updated: 20), issue("issue_12", number: 12, status: "assigned", member: "mem_mei", updated: 10)], members: [], agents: agents)
    #expect(items.map(\.teamReference) == ["#15", "#13", "#12"])
    #expect(items[0].execution == .noHost)
    #expect(items[0].assignee == .agent(name: "release-bot", hostOnline: false))
    #expect(items[1].execution == .anotherHost(hostID: "host_z"))
    #expect(items[2].execution == .person)
    #expect(items[2].assignee == .member(name: "A member", avatarURL: nil))
  }
  @Test func anUnreadBoardDoesNotClaimTheHostIsAnotherOne() {
    let running = issue("issue_11", number: 11, status: "running", agent: "agent_qa", host: "host_a")
    let unread = WorkItems.build(cards: [], issues: [running], members: [], agents: agents, boardKnown: false)
    let read = WorkItems.build(cards: [], issues: [running], members: [], agents: agents)
    #expect(unread[0].execution == .hostUnconfirmed(hostID: "host_a"))
    #expect(read[0].execution == .anotherHost(hostID: "host_a"))
  }
  @Test func aMirrorWhoseIssueIsNotHeldStaysATeamCardWithUnknownStage() {
    let card = mirror("task-m", issueID: "issue_99", number: 99, agent: "ghost-bot")
    let items = WorkItems.build(cards: [card], issues: [], members: [], agents: agents)
    #expect(items.count == 1)
    #expect(items[0].source == .unresolvedMirror)
    #expect(items[0].hubStatus == nil)
    #expect(items[0].teamReference == "#99")
    #expect(items[0].title == "Issue 99")
    #expect(items[0].assignee == .agent(name: "ghost-bot", hostOnline: nil))
  }
  @Test func twoMirrorsOfOneIssueFoldTheOpenOneAndKeepTheOther() {
    let old = mirror("task-old", issueID: "issue_11", number: 11, updated: 50)
    let live = mirror("task-live", issueID: "issue_11", number: 11, open: true, updated: 10)
    let items = WorkItems.build(cards: [old, live], issues: [issue("issue_11", number: 11, status: "running", agent: "agent_qa")], members: [], agents: agents)
    #expect(items.count == 2)
    #expect(items.first { $0.source == .team }?.card?.id == "task-live")
    #expect(items.first { $0.source == .unresolvedMirror }?.card?.id == "task-old")
  }
  @Test func hubStagesLandInTheBoardsColumns() {
    #expect(WorkItems.column(for: .waitingHost) == .todo)
    #expect(WorkItems.column(for: .assigned) == .todo)
    #expect(WorkItems.column(for: .inReview) == .running)
    #expect(WorkItems.column(for: .canceled) == .failed)
    #expect(WorkItems.column(for: nil) == nil)
  }
  @Test func anAgentShowsTheIssueTheHubReportsRunningAndWhetherItRunsHere() {
    let issues = [issue("issue_11", number: 11, status: "running", agent: "agent_qa", host: "host_a"), issue("issue_15", number: 15, status: "waiting_host", agent: "agent_rel")]
    let lenses = WorkItems.agents(agents, members: [TeamMember(id: "mem_ren", teamID: "team_1", githubUserID: 1, githubUsername: "ren", displayName: "Ren", avatarURL: nil, role: "admin", status: "active", createdAt: Self.stamp, updatedAt: Self.stamp)], issues: issues, cards: [mirror("task-m", issueID: "issue_11", number: 11, open: true)])
    #expect(lenses.map(\.agent.name) == ["qa-bot", "release-bot"])
    #expect(lenses[0].current?.reference == "#11")
    #expect(lenses[0].runsOnThisHost)
    #expect(lenses[0].ownerName == "Ren")
    #expect(lenses[1].current == nil)
    #expect(lenses[1].waiting == 1)
    #expect(lenses[1].ownerName == nil)
  }
}
