import Foundation
import Testing
@testable import RemoteKit
@Suite("squad channel (§27)") @MainActor struct SquadsTests {
  private let F = SquadFixtures.self
  private func mk(_ fake: FakeSquadsTransport, cap: Bool = true) -> SquadsStore { SquadsStore(transport: fake, capabilities: { cap ? [ProtocolV1.squadsCapability] : [] }) }
  @Test func wireNamesPayloadsAndParsing() throws {
    #expect((ProtocolV1.Method.squadsState, ProtocolV1.Method.squadsList, ProtocolV1.Method.squadsRuns, ProtocolV1.Method.squadsRunMember, ProtocolV1.Method.squadsRunSquad, ProtocolV1.squadsCapability) == ("squads.state", "squads.list", "squads.runs", "squads.runMember", "squads.runSquad", "squads.v1"))
    #expect((ProtocolV1.Code.squadsUnavailable, ProtocolV1.Code.squadsRunUnavailable, ProtocolV1.clientCapabilities.dropLast(20).last, ProtocolV1.minor) == ("squads-unavailable", "squads-run-unavailable", ProtocolV1.squadsCapability, 1))
    #expect(ProtocolV1.clientCapabilities.dropLast(21) == ["session.stream.v1", "session.snapshot.trim.v1", "session.snapshot.page.v1", "questions.v1", "board.v1", "subagent.thread.v1", "jobs.v1", "delta.v1", "session.deep-history.v1", "agents.v1", "approvals.v1", "frame.deflate.v1", "session.snapshot.since.v1", "session.fork.v1", "commands.v1", "questions.list.v1", "workspace.v1", "session.admin.v1"])
    #expect(try Envelope.request(id: 1, method: ProtocolV1.Method.hello, payload: ProtocolV1.helloPayload).hasSuffix(#""workspace.v1","session.admin.v1","squads.v1","push.v1","usage.v1","usage.stats.v1","ui.v1","ui.list.v1","approvals.query.v1","push.prefs.v1","push.fcm.v1","host.ops.v1","jobs.output.v1","jobs.kill.v1","schedule.v1","queue.v1","queue.edit.v1","search.v1","session.file-references.v1","prompt.file.v1","files.read.v1","diagnostics.v1","terminal.v1"],"client":"ios/0.1","minor":1,"proto":1},"t":"req"}"#))
    let rmBase: JSONValue = .object(["squadId": .string("squad-release"), "memberId": .string("m-review")])
    #expect((SquadsRequest.runMember(squadID: "squad-release", memberID: "m-review", firstMessage: nil), SquadsRequest.runMember(squadID: "squad-release", memberID: "m-review", firstMessage: ""), SquadsRequest.runMember(squadID: "s1", memberID: "m1", firstMessage: "   \n ")) == (rmBase, rmBase, .object(["squadId": .string("s1"), "memberId": .string("m1")])))
    let rmFull = SquadsRequest.runMember(squadID: "squad-release", memberID: "m-review", firstMessage: "  read the diff ")
    #expect((rmFull, try Envelope.encode(rmFull)) == (.object(["squadId": .string("squad-release"), "memberId": .string("m-review"), "firstMessage": .string("read the diff")]), #"{"firstMessage":"read the diff","memberId":"m-review","squadId":"squad-release"}"#))
    let rsBase: JSONValue = .object(["squadId": .string("squad-release")]), rsFull = SquadsRequest.runSquad(squadID: "squad-release", goal: "ship 0.5.0")
    #expect((SquadsRequest.runSquad(squadID: "squad-release", goal: nil), SquadsRequest.runSquad(squadID: "squad-release", goal: "  "), rsFull, try Envelope.encode(rsFull)) == (rsBase, rsBase, .object(["squadId": .string("squad-release"), "goal": .string("ship 0.5.0")]), #"{"goal":"ship 0.5.0","squadId":"squad-release"}"#))
    let bare = Squad.parse(F.squad("squad-1", name: "Release"))
    #expect((bare, bare?.summary, bare?.leadPreset, bare?.order, bare?.members.isEmpty) == (Squad(id: "squad-1", name: "Release"), nil, nil, nil, true))
    let full = Squad.parse(F.squad("squad-release", name: "Release", description: "the release squad", workspaceId: "w-1", leadPreset: "liangshen", order: 1, members: [F.member("m-lead", name: "Lead", preset: "liangshen", permission: "workspace-write"), F.member("m-review", name: "Reviewer", model: "deepseek/deepseek-chat", reasoningEffort: "high", brief: "read the diff before the merge")]))
    #expect((full?.summary, full?.workspaceID, full?.leadPreset, full?.order, full?.memberCount, full?.members.map(\.id)) == ("the release squad", "w-1", "liangshen", 1, 2, ["m-lead", "m-review"]))
    let empSq = Squad.parse(.object(["id": .string("s1"), "name": .string("S"), "description": .string(""), "workspaceId": .string("   "), "leadPreset": .string("")]))
    let empMb = SquadMember.parse(.object(["id": .string("m1"), "name": .string("M"), "brief": .string(""), "model": .string("")]))
    #expect((empSq?.summary, empSq?.workspaceID, empSq?.leadPreset, empMb?.brief, empMb?.model) == (nil, nil, nil, nil, nil))
    #expect((SquadMember.parse(F.member("m1", name: "M", permission: "read-only"))?.permission, SquadMember.parse(F.member("m1", name: "M", permission: "audit-only"))?.permission, SquadMember.parse(F.member("m1", name: "M"))?.permission) == ("read-only", "audit-only", nil))
    #expect((SquadRun.parse(F.run(id: "r", kind: nil)), SquadRun.parse(F.run(id: "r", kind: "team")), SquadRun.parse(F.run(id: "", kind: "member")), SquadRun.parse(F.run(id: "r", squadID: "", kind: "member")), SquadRun.parse(F.run(id: "r", kind: "member", createdAt: nil))) == (nil, nil, nil, nil, nil))
    let sl = SquadRun.parse(F.run(id: "run-2", kind: "squad", sessionID: nil, status: "failed", failure: "session/create refused"))
    #expect((SquadRun.parse(F.run(id: "r1", kind: "member"))?.kind, sl?.kind, sl?.sessionID, sl?.status, sl?.failure) == (.member, .squad, nil, .failed, "session/create refused"))
    #expect((SquadRunStatus("running"), SquadRunStatus("settled"), SquadRunStatus("failed"), SquadRunStatus("paused"), SquadRunStatus("").word, SquadRunStatus("paused").word) == (.running, .settled, .failed, .other("paused"), "unknown", "paused"))
    #expect((SquadRunStatus("paused").isRunning, SquadRunStatus("running").isRunning) == (false, true))
    #expect((SquadsState.parse(.object(["squads": .array([])])), SquadsState.parse(.object(["runs": .array([])])), SquadsState.parse(.object([:]))) == (nil, nil, nil))
    let stAbs = SquadsState.parse(F.state(squads: [F.squad("s1", name: "S")], runs: [], presets: nil)), stEmp = SquadsState.parse(F.state(squads: [], runs: [], presets: [], ownerPid: 4242))
    #expect((stAbs?.presets, stAbs?.ownerPid, stEmp?.presets, stEmp?.ownerPid) == (nil, nil, [], 4242))
  }
  @Test func storeCapabilityRefusalsRefreshAndRuns() async {
    let f0 = FakeSquadsTransport(), s0 = mk(f0, cap: false)
    await s0.refresh()
    #expect((await f0.calls.isEmpty, s0.availability, s0.squads.isEmpty, s0.errorMessage == nil, s0.isCapable) == (true, .unavailable("squads.v1"), true, true, false))
    let om0 = await s0.runMember(squadID: "s1", memberID: "m1", firstMessage: "go"), os0 = await s0.runSquad(squadID: "s1", goal: "ship")
    #expect((await f0.calls.isEmpty, om0, os0, s0.lastRun == nil) == (true, .notSent("This host doesn't run squads"), .notSent("This host doesn't run squads"), true))
    for code in ["unknown-method", "squads-unavailable"] {
      let s = mk(FakeSquadsTransport(state: [.failure(.init(code: code, message: "no"))])); await s.refresh()
      #expect((s.availability, s.errorMessage == nil, s.squads.isEmpty) == (.unavailable(code), true, true))
    }
    let sInt = mk(FakeSquadsTransport(state: [.failure(.init(code: "internal", message: "workspaceRegistry missing"))])); await sInt.refresh()
    #expect((sInt.availability, sInt.errorMessage) == (.unknown, "squads.state: internal — workspaceRegistry missing"))
    let f1 = FakeSquadsTransport(state: [.success(F.state(squads: [F.squad("squad-1", name: "四季如歌科研小队", members: [F.member("m-1", name: "Lead"), F.member("m-2", name: "Reviewer", brief: "read the diff")]), F.squad("squad-2", name: "梁神")], runs: [F.run(id: "run-1", squadID: "squad-1", kind: "member", memberID: "m-1")], presets: ["liangshen", "coder"], ownerPid: 4242))])
    let s1 = mk(f1); async let r1a: Void = s1.refresh(); async let r1b: Void = s1.refresh(); _ = await (r1a, r1b)
    #expect((s1.availability, s1.squads.map(\.title), s1.squads.first?.memberCount, s1.runs.map(\.id), s1.presets, s1.ownerPid) == (.available, ["四季如歌科研小队", "梁神"], 2, ["run-1"], ["liangshen", "coder"], 4242))
    #expect((s1.errorMessage == nil, s1.loading, await f1.calls) == (true, false, [.state]))
    let f2 = FakeSquadsTransport(state: [.success(F.state(squads: [F.squad("squad-release", name: "Release")], runs: []))], runs: [.success(.object(["runs": .array([F.run(id: "run-2", squadID: "squad-release", kind: "member", memberID: "m-review", sessionID: "session-b", createdAt: 1_760_000_002_000), F.run(id: "run-1", squadID: "squad-release", kind: "member", memberID: "m-lead", sessionID: "session-a", createdAt: 1_760_000_001_000)])]))], member: [.success(.object(["run": F.run(id: "run-2", squadID: "squad-release", kind: "member", memberID: "m-review", sessionID: "session-b", createdAt: 1_760_000_002_000)]))])
    let s2 = mk(f2); await s2.refresh()
    if case .started(let run) = await s2.runMember(squadID: "squad-release", memberID: "m-review", firstMessage: "read the diff") {
      #expect((run.id, run.kind, run.sessionID, s2.lastRun == run, s2.runs(for: "squad-release").map(\.id), s2.runningMemberID == nil) == ("run-2", .member, "session-b", true, ["run-2", "run-1"], true))
      #expect(await f2.calls == [.state, .runMember(squadID: "squad-release", memberID: "m-review", firstMessage: "read the diff"), .runs])
    } else { Issue.record("expected started") }
    let s3 = mk(FakeSquadsTransport(state: [.success(F.state(squads: [], runs: []))], squad: [.success(.object(["run": F.run(id: "run-3", squadID: "squad-release", kind: "squad", sessionID: "session-c", createdAt: 1_760_000_003_000)]))]))
    await s3.refresh()
    if case .started(let run) = await s3.runSquad(squadID: "squad-release", goal: "ship 0.5.0") {
      #expect((run.id, run.kind, s3.runs.map(\.id), s3.errorMessage == nil, s3.lastRun == run) == ("run-3", .squad, ["run-3"], true, true))
    } else { Issue.record("expected started") }
    let s4 = mk(FakeSquadsTransport(state: [.success(F.state(squads: [F.squad("squad-release", name: "Release")], runs: []))], member: [.failure(.init(code: "team-not-found", message: "no team has that id"))], squad: [.failure(.init(code: "squads-run-unavailable", message: "no loopback run route"))]))
    await s4.refresh()
    let o4m = await s4.runMember(squadID: "squad-404", memberID: "m-lead")
    #expect((o4m, o4m.failure, s4.squads.map(\.id), s4.availability, s4.errorMessage, s4.lastRun == nil) == (.refused(.init(code: "team-not-found", message: "no team has that id")), "team-not-found — no team has that id", ["squad-release"], .available, "squads.runMember: team-not-found — no team has that id", true))
    #expect((await s4.runSquad(squadID: "squad-release"), s4.availability, s4.squads.count) == (.refused(.init(code: ProtocolV1.Code.squadsRunUnavailable, message: "no loopback run route")), .available, 1))
    let f5 = FakeSquadsTransport(member: [.success(.object([:]))]), s5 = mk(f5)
    #expect((await s5.runMember(squadID: "s1", memberID: ""), await s5.runSquad(squadID: "  "), await f5.calls.isEmpty) == (.notSent("This run is missing its squad or member"), .notSent("This run is missing its squad or member"), true))
    let s6 = mk(FakeSquadsTransport())
    #expect((await s6.runSquad(squadID: "squad-release"), s6.errorMessage?.contains("squads.runSquad") == true, s6.availability) == (.failed("This phone isn't connected to the host"), true, .unknown))
    let s7 = mk(FakeSquadsTransport(squad: [.success(.object(["run": .object([:])]))]))
    #expect((await s7.runSquad(squadID: "squad-release"), s7.lastRun == nil, s7.errorMessage) == (.unreadable("The host's reply didn't include the run"), true, "The host's reply didn't include the run"))
    let s8 = mk(FakeSquadsTransport(state: [.success(F.state(squads: [F.squad("a", name: "A"), F.squad("b", name: "B")], runs: [F.run(id: "old", squadID: "a", kind: "member", createdAt: 1_000), F.run(id: "other-squad", squadID: "b", kind: "squad", createdAt: 9_000), F.run(id: "tie-1", squadID: "a", kind: "squad", createdAt: 2_000), F.run(id: "tie-2", squadID: "a", kind: "member", createdAt: 2_000), F.run(id: "new", squadID: "a", kind: "member", createdAt: 3_000)]))]))
    await s8.refresh()
    #expect((s8.runs(for: "a").map(\.id), s8.runs(for: "b").map(\.id), s8.runs(for: "missing").isEmpty) == (["new", "tie-1", "tie-2", "old"], ["other-squad"], true))
  }
}
actor FakeSquadsTransport: SquadsTransport {
  enum Call: Sendable, Equatable { case state, list, runs, runMember(squadID: String, memberID: String, firstMessage: String?), runSquad(squadID: String, goal: String?) }
  private var st: [Result<JSONValue, BridgeFailure>], rn: [Result<JSONValue, BridgeFailure>], mb: [Result<JSONValue, BridgeFailure>], sq: [Result<JSONValue, BridgeFailure>]
  private(set) var calls: [Call] = []
  init(state: [Result<JSONValue, BridgeFailure>] = [], runs: [Result<JSONValue, BridgeFailure>] = [], member: [Result<JSONValue, BridgeFailure>] = [], squad: [Result<JSONValue, BridgeFailure>] = []) { st = state; rn = runs; mb = member; sq = squad }
  func squadsState() async throws -> JSONValue { calls.append(.state); return try take(&st) }
  func squadsList() async throws -> JSONValue { calls.append(.list); return .object(["squads": .array([])]) }
  func squadsRuns() async throws -> JSONValue { calls.append(.runs); return try take(&rn) }
  func squadsRunMember(squadID: String, memberID: String, firstMessage: String?) async throws -> JSONValue { calls.append(.runMember(squadID: squadID, memberID: memberID, firstMessage: firstMessage)); return try take(&mb) }
  func squadsRunSquad(squadID: String, goal: String?) async throws -> JSONValue { calls.append(.runSquad(squadID: squadID, goal: goal)); return try take(&sq) }
  private func take(_ q: inout [Result<JSONValue, BridgeFailure>]) throws -> JSONValue {
    guard !q.isEmpty else { throw BridgeRequestFailure.notConnected }
    switch q.removeFirst() { case .success(let v): return v; case .failure(let f): throw BridgeRequestFailure.refused(f) }
  }
}
enum SquadFixtures {
  static func squad(_ id: String, name: String, description: String? = nil, workspaceId: String? = nil, leadPreset: String? = nil, order: Int? = nil, members: [JSONValue] = []) -> JSONValue {
    var b: [String: JSONValue] = ["id": .string(id), "name": .string(name), "members": .array(members)]
    if let description { b["description"] = .string(description) }; if let workspaceId { b["workspaceId"] = .string(workspaceId) }
    if let leadPreset { b["leadPreset"] = .string(leadPreset) }; if let order { b["order"] = .int(order) }
    return .object(b)
  }
  static func member(_ id: String, name: String, preset: String? = nil, permission: String? = nil, model: String? = nil, reasoningEffort: String? = nil, brief: String? = nil) -> JSONValue {
    var b: [String: JSONValue] = ["id": .string(id), "name": .string(name)]
    if let preset { b["preset"] = .string(preset) }; if let permission { b["permission"] = .string(permission) }
    if let model { b["model"] = .string(model) }; if let reasoningEffort { b["reasoningEffort"] = .string(reasoningEffort) }; if let brief { b["brief"] = .string(brief) }
    return .object(b)
  }
  static func run(id: String, squadID: String = "squad-release", kind: String?, memberID: String? = nil, sessionID: String? = "session-a", createdAt: Int? = 1_760_000_001_000, status: String? = "running", failure: String? = nil) -> JSONValue {
    var b: [String: JSONValue] = ["id": .string(id), "squadId": .string(squadID)]
    if let kind { b["kind"] = .string(kind) }; if let memberID { b["memberId"] = .string(memberID) }; if let sessionID { b["sessionId"] = .string(sessionID) }
    if let createdAt { b["createdAt"] = .int(createdAt) }; if let status { b["status"] = .string(status) }; if let failure { b["failure"] = .string(failure) }
    return .object(b)
  }
  static func state(squads: [JSONValue], runs: [JSONValue], presets: [String]? = nil, ownerPid: Int? = nil) -> JSONValue {
    var b: [String: JSONValue] = ["squads": .array(squads), "runs": .array(runs)]
    if let presets { b["presets"] = .array(presets.map { .string($0) }) }; if let ownerPid { b["host"] = .object(["ownerPid": .int(ownerPid)]) }
    return .object(b)
  }
}
