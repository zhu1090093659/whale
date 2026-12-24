import Foundation
import Testing
@testable import RemoteKit
@Suite("host liveness") struct HostLivenessTests {
  private let now = Date(timeIntervalSince1970: 1_760_000_000)
  private actor Scripted {
    private var answers: [HostAnswer]
    private var asks = 0
    init(_ answers: [HostAnswer]) { self.answers = answers }
    func next() -> HostAnswer {
      asks += 1
      return answers.isEmpty ? .inconclusive : answers.removeFirst()
    }
    var count: Int { asks }
  }
  @Test("the first answer ends the round, and a second silence is what makes a silence") func theFirstAnswerEndsTheRound() async {
    let immediate = Scripted([.answered, .noAnswer])
    let answered = await HostLiveness.round(now: now) { await immediate.next() }
    #expect(answered == .answered(now))
    #expect(await immediate.count == 1)
    let second = Scripted([.noAnswer, .answered])
    let saved = await HostLiveness.round(now: now) { await second.next() }
    #expect(saved == .answered(now))
    #expect(await second.count == 2)
    let both = Scripted([.noAnswer, .noAnswer, .answered])
    let silent = await HostLiveness.round(now: now) { await both.next() }
    #expect(silent == .silent(now))
    #expect(silent.isSilent)
    #expect(await both.count == 2)
  }
  @Test("a round that could not put its question is no news at all") func anUnputQuestionIsNoNews() async {
    let doubtful = Scripted([.inconclusive, .noAnswer])
    let unknown = await HostLiveness.round(now: now) { await doubtful.next() }
    #expect(unknown == .unknown)
    #expect(!unknown.isSilent)
    let cutShort = Scripted([.noAnswer, .inconclusive])
    #expect(await HostLiveness.round(now: now) { await cutShort.next() } == .unknown)
  }
  @Test("a live socket is never probed into doubt") func aLiveSocketNeedsNoQuestion() {
    #expect(!HostLiveness.needsRound(linkIsLive: true, now: now, lastAnsweredAt: nil, lastRound: .unknown))
    #expect(HostLiveness.reach(linkIsLive: true, now: now, lastAnsweredAt: nil, lastRound: .silent(now)) == .answered(now))
  }
  @Test("an answer covers one window and is then asked again") func anAnswerCoversOneWindow() {
    let answered = now.addingTimeInterval(-1)
    #expect(!HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: answered, lastRound: .answered(answered)))
    #expect(HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: answered, lastRound: .answered(answered)) == .answered(answered))
    let stale = now.addingTimeInterval(-HostLiveness.freshFor)
    #expect(HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: stale, lastRound: .answered(stale)))
  }
  @Test("a silence stands until the host answers, and is re-asked once a window") func aSilenceStandsUntilTheHostAnswers() {
    let silent = now.addingTimeInterval(-1)
    #expect(!HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: nil, lastRound: .silent(silent)))
    #expect(HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: nil, lastRound: .silent(silent)) == .silent(silent))
    let old = now.addingTimeInterval(-HostLiveness.freshFor * 4)
    #expect(HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: nil, lastRound: .silent(old)) == .silent(old))
    #expect(HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: nil, lastRound: .silent(old)))
    #expect(HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: silent, lastRound: .silent(old)) == .answered(silent))
  }
  @Test("an answer that came after a silence is the newer news") func anAnswerAfterASilenceWins() {
    let answered = now.addingTimeInterval(-1)
    let olderSilence = now.addingTimeInterval(-5)
    #expect(HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: answered, lastRound: .silent(olderSilence)) == .answered(answered))
  }
  @Test("nothing known asks, and says nothing until it is answered") func nothingKnownAsksAndClaimsNothing() {
    #expect(HostLiveness.needsRound(linkIsLive: false, now: now, lastAnsweredAt: nil, lastRound: .unknown))
    #expect(HostLiveness.reach(linkIsLive: false, now: now, lastAnsweredAt: nil, lastRound: .unknown) == .unknown)
  }
  @Test("one round fits inside the card's own freshness window, with time to spare") func oneRoundFitsInsideTheFreshWindow() {
    #expect(HostLiveness.attemptsPerRound == 2)
    #expect(HostLiveness.handshakeDeadline == 8)
    #expect(HostLiveness.retryGapMilliseconds == 1_500)
    let round = Double(HostLiveness.attemptsPerRound) * HostLiveness.handshakeDeadline + Double(HostLiveness.retryGapMilliseconds) / 1_000
    #expect(round < 20)
    #expect(SessionActivity.freshWindow == 90)
    #expect(HostLiveness.freshFor * 3 <= SessionActivity.freshWindow)
  }
  @Test("the periodic tick has a pass to schedule only while a card waits on a link that is not live") func theTickSchedulesAPassOnlyWhenItHasOne() {
    #expect(HostLiveness.tickNeedsAPass(linkIsLive: false, hasCard: true))
    #expect(!HostLiveness.tickNeedsAPass(linkIsLive: true, hasCard: true))
    #expect(!HostLiveness.tickNeedsAPass(linkIsLive: false, hasCard: false))
    #expect(!HostLiveness.tickNeedsAPass(linkIsLive: true, hasCard: false))
    #expect(HostLiveness.freshFor <= SessionActivity.freshWindow)
  }
}
@Suite("the card that outlived its host") struct SessionActivityReachTests {
  private let now = Date(timeIntervalSince1970: 1_760_000_000)
  private func session(id: String = "sess-1", running: Bool = true) -> RemoteSession { RemoteSession(id: id, title: "Fix the flaky test", updatedAt: 0, agentRunning: running, cwd: "/Users/zcl/code/whale") }
  private func question() -> QuestionRequest {
    QuestionRequest(sessionID: "sess-1", callID: "call-1", state: QuestionRequest.State.open.rawValue, questions: [RemoteQuestion(id: "q-1", question: "Which branch should this land on?", header: "Which branch", detail: "", options: [QuestionOption(label: "main", description: ""), QuestionOption(label: "dev", description: "")])])
  }
  private func facts(
    sessions: [RemoteSession],
    questions: [QuestionRequest] = [],
    link: LinkState = .retrying(attempt: 6, delaySeconds: 14.4, reason: "unreachable"),
    turnEnd: SessionActivityTurnEnd? = nil,
    reach: SessionActivityReach
  ) -> SessionActivityFacts { SessionActivityFacts(sessions: sessions, questions: questions, link: link, turnEnd: turnEnd, reach: reach) }
  @Test("a host that did not answer takes the running claim away") func aSilentHostTakesTheRunningClaimAway() {
    let state = SessionActivity.state(for: "sess-1", from: facts(sessions: [session(running: true)], reach: .silent(now)), asOf: now)
    #expect(state.phase == .unreachable)
    #expect(state.statusLine == "Host unreachable")
    #expect(state.claimLine == "Host unreachable")
    #expect(!state.isLiveClaim)
    #expect(state.runningCount == 1)
    let attributes = SessionActivity.attributes(for: session(), startedAt: now)
    let drawn = state.cardRows(attributes: attributes)
    #expect(drawn.count == 1)
    #expect(drawn.first?.name == attributes.displayName)
    #expect(drawn.first?.status == "Host unreachable")
    #expect(drawn.first?.phase == .unreachable)
    #expect(drawn.first?.optionLabels.isEmpty ?? false)
  }
  @Test("a question nobody can answer is not drawn on it") func aQuestionIsNotDrawnOnASilentCard() {
    let state = SessionActivity.state(for: "sess-1", from: facts(sessions: [session(running: true)], questions: [question()], reach: .silent(now)), asOf: now)
    #expect(state.phase == .unreachable)
    #expect(state.questionHeader == nil)
    #expect(state.optionLabels.isEmpty)
    let drawn = state.cardRows(attributes: SessionActivity.attributes(for: session(), startedAt: now))
    #expect(drawn.allSatisfy { $0.questionHeader == nil && $0.optionLabels.isEmpty })
  }
  @Test("an ending drawn from a roster read before the silence is not said either") func anEndingIsNotInventedFromAStaleRoster() {
    let gone = SessionActivity.state(for: "sess-gone", from: facts(sessions: [session(running: true)], reach: .silent(now)), asOf: now)
    #expect(gone.phase == .unreachable)
    #expect(gone.statusLine == "Host unreachable")
    let stopped = SessionActivity.state(for: "sess-1", from: facts(sessions: [session(running: false)], turnEnd: .stopped("interrupted"), reach: .silent(now)), asOf: now)
    #expect(stopped.phase == .unreachable)
  }
  @Test("an answer — old or new — changes nothing about what the card says") func anAnswerChangesNothing() {
    for reach in [SessionActivityReach.answered(now), .unknown] {
      let state = SessionActivity.state(for: "sess-1", from: facts(sessions: [session(running: true)], reach: reach), asOf: now)
      #expect(state.phase == .running, "\(reach.label) changed a running card")
      #expect(state.statusLine == "Running")
      #expect(state.isLiveClaim)
    }
    let waiting = SessionActivity.state(for: "sess-1", from: facts(sessions: [session(running: true)], questions: [question()], reach: .answered(now)), asOf: now)
    #expect(waiting.phase == .waitingForAnswer)
    #expect(waiting.questionHeader == "Which branch")
  }
  @Test("the fifth phase has one word, and it is in the table both faces read") func theFifthPhaseHasItsOwnWord() {
    #expect(SessionPhaseWord(phase: .unreachable) == .unreachable)
    #expect(SessionActivityState.phrase(for: .unreachable) == "Host unreachable")
    #expect(!SessionActivityState.phraseTable.contains("Host unreachable"))
    #expect(SessionActivityState.phraseTable == ["Running", "Waiting for your answer", "Stopped", "Turn finished"])
    let phases: [SessionActivityState.Phase] = [.running, .waitingForAnswer, .failed, .ended, .unreachable]
    let words = phases.map { SessionPhaseWord(phase: $0) }
    #expect(Set(words) == Set(SessionPhaseWord.allCases))
    #expect(Set(words).count == phases.count)
    #expect(SessionPhaseWords.english(.unreachable) == "Host unreachable")
  }
}
@Suite("a roster row that may not outlive its host") struct RosterRowReachTests {
  private let now = Date(timeIntervalSince1970: 1_760_000_000)
  private func row(agent: Bool = false, subagent: Bool = false, connection: Bool = false, reach: SessionActivityReach) -> RosterRow { RosterRow(id: "sess-1", label: "Fix the flaky test", hasName: true, workspaceShort: "whale", updatedAt: 0, agentRunning: agent, subagentRunning: subagent, connectionRunning: connection, depth: 0, hostReach: reach) }
  @Test("a host that did not answer takes the row's running claim away, and the evidence stays") func aSilentHostTakesTheRowsClaimAway() {
    let silent = row(agent: true, subagent: true, connection: true, reach: .silent(now))
    #expect(silent.runClaim == .unreachable)
    #expect(!silent.isRunning)
    #expect(silent.runningWord == SessionPhaseWord.unreachable.word)
    #expect(silent.runningWord == "Host unreachable")
    #expect(silent.agentRunning)
    #expect(silent.subagentRunning)
    #expect(silent.connectionRunning)
    #expect(silent.runClaim != .idle)
  }
  @Test("an answered host, or a phone that has not asked, leaves the row exactly as it was") func anAnsweredHostChangesNothing() {
    for reach in [SessionActivityReach.answered(now), .unknown] {
      let working = row(agent: true, reach: reach)
      #expect(working.runClaim == .running, "\(reach.label) changed a running row")
      #expect(working.isRunning)
      #expect(working.runningWord == SessionRun.runningPhrase)
      let under = row(subagent: true, reach: reach)
      #expect(under.runClaim == .running)
      #expect(under.runningWord == SessionRun.subagentPhrase)
      let child = row(agent: true, subagent: true, reach: reach)
      #expect(child.runningWord == SessionRun.runningPhrase)
    }
  }
  @Test("a silent host says nothing about a row that was not claiming anything") func aSilentHostAddsNothingToAnIdleRow() {
    let idle = row(reach: .silent(now))
    #expect(idle.runClaim == .idle)
    #expect(!idle.isRunning)
    #expect(idle.runningWord == nil)
  }
  @Test("the roster threads the host's silence from the query into every row") func thePipelineThreadsTheSilence() {
    let session = RemoteSession(id: "sess-1", title: "Fix the flaky test", updatedAt: 0, agentRunning: true, cwd: "/Users/zcl/code/whale")
    #expect(RosterQuery().hostReach == .unknown)
    let quiet = Roster.sections([session], query: RosterQuery(hostReach: .silent(now)))
    #expect(quiet.count == 1)
    #expect(quiet[0].rows.count == 1)
    #expect(quiet[0].rows[0].runClaim == .unreachable)
    #expect(quiet[0].rows[0].runningWord == SessionPhaseWord.unreachable.word)
    let answered = Roster.sections([session], query: RosterQuery(hostReach: .answered(now)))
    #expect(answered[0].rows[0].runClaim == .running)
    #expect(quiet[0].rows[0].label == answered[0].rows[0].label)
    #expect(quiet[0].rows[0].workspaceShort == answered[0].rows[0].workspaceShort)
    #expect(quiet[0].rows[0].depth == answered[0].rows[0].depth)
    #expect(quiet[0].rows[0].waitingOnYou == answered[0].rows[0].waitingOnYou)
    #expect(quiet[0].rows[0].updatedAt == answered[0].rows[0].updatedAt)
  }
}
