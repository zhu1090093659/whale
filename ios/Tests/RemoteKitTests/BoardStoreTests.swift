import Foundation
import Testing
@testable import RemoteKit
private func boardBody(revision: Int, token: String, tasks: [JSONValue]) -> JSONValue {
  guard case .object(var f) = BoardFixtures.snapshot(revision: revision, tasks: tasks) else { return .null }
  f["token"] = .string(token); return .object(f)
}
@MainActor private func boardWait(_ cond: () async -> Bool) async {
  for _ in 0..<2_000 { if await cond() { return }; await Task.yield() }
  Issue.record("board condition timed out")
}
@Suite("board store & cache writes") @MainActor struct BoardStoreTests {
  private let F = BoardFixtures.self
  @Test func loadAvailabilityOptionsAndQueryFiltering() async {
    let f1 = FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 3, tasks: [F.task(id: "t1", status: "todo")]))]), s1 = BoardStore(transport: f1)
    await s1.load()
    #expect((s1.isLoaded, s1.availability, s1.revision, s1.errorMessage == nil, s1.groups.map(\.column), s1.groups[1].tasks.map(\.id)) == (true, .available, 3, true, BoardColumn.displayOrder, ["t1"]))
    #expect((s1.onBoardCount, await f1.snapshotCalls) == (1, 1))
    let s2 = BoardStore(transport: FakeBoardTransport(snapshots: [.failure(.init(code: ProtocolV1.Code.unknownMethod, message: "unknown method"))]))
    await s2.load()
    #expect((s2.availability, s2.availability.isUnavailable, s2.errorMessage == nil, s2.snapshot == nil) == (.unavailable("unknown-method"), true, true, true))
    let s3 = BoardStore(transport: FakeBoardTransport(snapshots: [.failure(.init(code: ProtocolV1.Code.boardUnavailable, message: "snapshot exploded"))]))
    await s3.load()
    #expect((s3.availability, s3.errorMessage, s3.isLoaded) == (.unknown, "board.snapshot: board-unavailable — snapshot exploded", false))
    let s4 = BoardStore(transport: FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 2, tasks: [F.task(id: "ios", status: "todo", tags: [.init(name: "ios")]), F.task(id: "web", status: "todo", tags: [.init(name: "web")]), F.task(id: "old", status: "todo", tags: [.init(name: "ios")], archivedAt: 1_757_000_000_000)]))]))
    await s4.load(); #expect((s4.groups[1].tasks.map(\.id), s4.archivedCount) == (["ios", "web"], 1))
    s4.query.tag = "ios"; #expect(s4.groups[1].tasks.map(\.id) == ["ios"])
    s4.query.tag = nil; s4.query.includeArchived = true; #expect(s4.groups[1].tasks.map(\.id) == ["ios", "web", "old"])
    s4.query.includeArchived = false; s4.query.needle = "WEB"; #expect(s4.groups[1].tasks.map(\.id) == ["web"])
    let f5 = FakeBoardTransport(options: .body(F.options)), s5 = BoardStore(transport: f5)
    await s5.loadOptions()
    #expect((s5.availability, s5.catalog != nil, s5.modelOptions.map(\.id), s5.effortOptions(provider: "acme", model: "coder").map(\.id), s5.sessionDefaultPermission, s5.permissionChoices.map(\.isSelectable)) == (.available, true, ["acme/coder", "acme/writer"], ["low", "high"], "read-only", [true, false, false]))
    #expect((s5.permissionChoices[2].reason != nil, s5.maxSubtaskDepth, s5.teamRunAvailable, s5.goalRunEnabled, await f5.optionCalls) == (true, 1, false, true, 1))
  }
  @Test func optimisticApplyRollbackDeleteLaunchAndConcurrency() async {
    let f1 = FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 3, tasks: [F.task(id: "t1", status: "todo")]))], applies: [.body(F.snapshot(revision: 4, tasks: [F.task(id: "t1", status: "done")])), .body(F.snapshot(revision: 5, tasks: [F.task(id: "t1", status: "done")]))])
    let s1 = BoardStore(transport: f1); await s1.load(); await f1.holdNextReplies()
    let w1 = Task { await s1.apply(.move(taskID: "t1", status: .done)) }
    await boardWait { await f1.applyCalls == 1 }
    #expect(s1.snapshot?.task(id: "t1")?.status == "done")
    #expect((s1.revision, s1.groups[3].tasks.map(\.id), s1.applying) == (3, ["t1"], true))
    let queuedArchive = Task { await s1.apply(.archive(taskID: "t1")) }
    for _ in 0..<20 { await Task.yield() }
    #expect((s1.applying, s1.errorMessage == nil, await f1.applyCalls) == (true, true, 1))
    await f1.release()
    #expect(await w1.value)
    _ = await queuedArchive.value
    #expect((s1.revision, s1.errorMessage == nil, await f1.applied.first?.action.kind, await f1.applyCalls) == (5, true, "move", 2))
    let queuedKinds = await f1.applied.map { $0.action.kind }
    #expect((await queuedArchive.value, queuedKinds, s1.applying) == (true, ["move", "archive"], false))
    let f2 = FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 5, tasks: [F.task(id: "t1", status: "todo")]))], applies: [.failure(.init(code: ProtocolV1.Code.boardRefused, message: "archived task is read-only"))])
    let s2 = BoardStore(transport: f2); await s2.load(); await f2.holdNextReplies()
    let w2 = Task { await s2.apply(.archive(taskID: "t1")) }
    await boardWait { await f2.applyCalls == 1 }
    #expect(s2.snapshot?.task(id: "t1")?.isArchived == true)
    await f2.release()
    #expect((await w2.value, s2.snapshot?.task(id: "t1")?.isArchived, s2.revision, s2.errorMessage, s2.groups[1].tasks.map(\.id)) == (false, false, 5, "board.apply archive: board-refused — archived task is read-only", ["t1"]))
    let s3 = BoardStore(transport: FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 5, tasks: [F.task(id: "t1", status: "todo"), F.task(id: "t2", status: "todo")]))], applies: [.body(F.snapshot(revision: 6, tasks: [F.task(id: "t2", status: "todo")]))]))
    await s3.load(); #expect((await s3.apply(.delete(taskID: "t1")), s3.snapshot?.task(id: "t1") == nil, s3.revision, s3.groups[1].tasks.map(\.id)) == (true, true, 6, ["t2"]))
    let s4 = BoardStore(transport: FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 8, tasks: [F.task(id: "t1", status: "todo")]))], applies: [.body(.object(["revision": .int(9), "snapshot": .object(["revision": .int(9), "tasks": .array([F.task(id: "t1", status: "done")])])]))]))
    await s4.load(); #expect((await s4.apply(.move(taskID: "t1", status: .done)), s4.revision, s4.sessionDefaultPermission, s4.maxSubtaskDepth, s4.teamRunAvailable) == (true, 9, "workspace-write", 2, true))
    let launched: JSONValue = .object(["revision": .int(4), "snapshot": .object(["revision": .int(4), "tasks": .array([.object(["id": .string("t1"), "title": .string("t1"), "status": .string("todo"), "executions": .array([.object(["id": .string("e1"), "startedAt": .int(1_757_000_000_000)])])])])])])
    let f5 = FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 3, tasks: [F.task(id: "t1", status: "todo")]))], applies: [.body(launched)]), s5 = BoardStore(transport: f5)
    await s5.load(); await f5.holdNextReplies()
    let w5 = Task { await s5.apply(.run(taskID: "t1")) }
    // `applying` is set when the write is queued, before the transport sees the command.
    await boardWait { await f5.applyCalls == 1 }
    #expect(s5.applying)
    #expect(s5.snapshot?.task(id: "t1")?.hasOpenExecution == false)
    await f5.release()
    let ran = await w5.value
    let cmd = await f5.applied.first
    #expect(ran)
    #expect(s5.revision == 4)
    #expect(s5.snapshot?.task(id: "t1")?.hasOpenExecution == true)
    #expect(cmd?.action.kind == "run")
    #expect(cmd?.requestID.count == 36)
    #expect(cmd?.payload["action"]?["taskId"]?.stringValue == "t1")
    let s6 = BoardStore(transport: FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 3, tasks: [F.task(id: "t1", status: "todo")]))], applies: [.failure(.init(code: ProtocolV1.Code.boardRefused, message: "no")), .failure(.init(code: ProtocolV1.Code.boardRefused, message: "still")), .body(F.snapshot(revision: 4, tasks: [F.task(id: "t1", status: "done")]))]))
    await s6.load(); _ = await s6.apply(.settle(taskID: "t1")); #expect(s6.errorMessage != nil)
    s6.clearError(); #expect(s6.errorMessage == nil)
    _ = await s6.apply(.settle(taskID: "t1")); #expect(s6.errorMessage != nil)
    _ = await s6.apply(.settle(taskID: "t1")); #expect((s6.errorMessage == nil, s6.revision) == (true, 4))
  }
  @Test func eventsCatchUpAndCacheWrites() async throws {
    let f1 = FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 5, tasks: [F.task(id: "t1", status: "todo")])), .body(F.snapshot(revision: 6, tasks: [F.task(id: "t1", status: "done")]))]), s1 = BoardStore(transport: f1)
    await s1.load()
    await s1.noteEvent(topic: ProtocolV1.Topic.boardChanged, payload: .object(["revision": .int(5)]))
    await s1.noteEvent(topic: ProtocolV1.Topic.sessionDelta, payload: .object(["revision": .int(99)]))
    await s1.noteEvent(topic: ProtocolV1.Topic.boardChanged, payload: .object([:]))
    #expect(await f1.snapshotCalls == 1)
    await s1.noteEvent(topic: ProtocolV1.Topic.boardChanged, payload: .object(["revision": .int(6)]))
    #expect((await f1.snapshotCalls, s1.revision, s1.snapshot?.task(id: "t1")?.status) == (2, 6, "done"))
    let s2 = BoardStore(transport: FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 5, tasks: [F.task(id: "t1", status: "todo")])), .body(F.snapshot(revision: 4, tasks: [F.task(id: "t1", status: "backlog")]))]))
    await s2.load(); await s2.noteEvent(topic: ProtocolV1.Topic.boardChanged, payload: .object(["revision": .int(6)]))
    #expect((s2.revision, s2.snapshot?.task(id: "t1")?.status) == (5, "todo"))
    let f3 = FakeBoardTransport(snapshots: [.body(F.snapshot(revision: 6, tasks: [F.task(id: "t1", status: "todo")])), .body(F.snapshot(revision: 7, tasks: [F.task(id: "t1", status: "done")]))]), s3 = BoardStore(transport: f3)
    await f3.holdNextReplies(); let loading = Task { await s3.load() }; await boardWait { await f3.snapshotCalls == 1 }
    await s3.noteEvent(topic: ProtocolV1.Topic.boardChanged, payload: .object(["revision": .int(7)])); await f3.release(); await loading.value
    #expect((s3.revision, s3.snapshot?.task(id: "t1")?.status, await f3.snapshotCalls) == (7, "done", 2))
    let temp1 = try TempCache(); defer { temp1.destroy() }
    let cards = (0..<240).map { F.task(id: "t\($0)", status: "todo") }
    let sc1 = BoardStore(transport: FakeBoardTransport(snapshots: [3, 4, 5].map { .body(boardBody(revision: $0, token: "tok-\($0)", tasks: cards)) }), launchCache: temp1.cache)
    await sc1.load(); await sc1.load(); await sc1.load(); await sc1.flushBoardWrites()
    let c1 = temp1.cache.read(.board), e1 = temp1.cache.meta().entry(.board)
    #expect((sc1.revision, c1?.payload["snapshot"]?["revision"]?.intValue, c1?.payload["snapshot"]?["tasks"]?.arrayValue?.count, e1?.token, e1?.rows, (e1?.bytes ?? 0) > 0) == (5, 5, cards.count, "tok-5", cards.count, true))
    let temp2 = try TempCache(); defer { temp2.destroy() }
    let sc2 = BoardStore(transport: FakeBoardTransport(snapshots: [.body(boardBody(revision: 3, token: "tok-3", tasks: [F.task(id: "t1", status: "todo")])), .body(.object(["mode": .string("delta"), "token": .string("tok-4"), "revision": .int(4), "changed": .array([F.task(id: "t1", status: "doing")]), "removed": .array([]), "snapshot": .object(["revision": .int(4)])]))]), launchCache: temp2.cache)
    await sc2.load(); await sc2.load(); await sc2.flushBoardWrites()
    let c2 = temp2.cache.read(.board), rows2 = c2?.payload["snapshot"]?["tasks"]?.arrayValue ?? []
    #expect((sc2.revision, rows2.compactMap { $0["id"]?.stringValue }, rows2.compactMap { $0["status"]?.stringValue }, c2?.payload["snapshot"]?["revision"]?.intValue, temp2.cache.meta().entry(.board)?.token) == (4, ["t1"], ["doing"], 4, "tok-4"))
  }
}
@Suite("board snapshot & actions") struct BoardSnapshotAndActionTests {
  private let F = BoardFixtures.self
  @Test func snapshotParsingGroupingMergingSchedulesAndOptions() throws {
    let snap = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 12, tasks: [F.fullTask])))
    #expect((snap.revision, snap.schemaVersion, snap.scheduler?.timeZone, snap.power?.phase, snap.power?.enabled, snap.power?.runningSessions) == (12, 6, "Europe/Berlin", "active", true, 1))
    #expect((snap.power?.armedSchedules, snap.sessionDefaultPermission, snap.maxSubtaskDepth, snap.teamRunAvailable, snap.goalRunEnabled, snap.cardDefaults) == (2, "workspace-write", 2, true, true, BoardCardDefaults(mode: "coding", permission: "read-only")))
    let t = try #require(snap.task(id: "t1")), sch = try #require(t.schedule), ex0 = t.executions[0], ver = try #require(ex0.verification)
    #expect((t.title, t.description, t.prompt, t.status, t.column, t.parentID) == ("Ship the board", "protocol 12", "do the thing", "running", .running, "t0"))
    #expect((t.createdAt, t.updatedAt, t.tags, t.workspaceID, t.mode, t.permission) == (1_757_000_000_000, 1_757_000_100_000, [BoardTag(name: "ios", promptPrefix: "Prefer Swift."), BoardTag(name: "ui")], "w1", "coding", "workspace-write"))
    #expect((t.model, t.reasoningEffort, t.reuseSession, t.teamRun, t.goalRun, t.skipVerification) == ("acme/coder", "high", true, false, true, false))
    #expect((t.archivedAt, t.hidden, t.isArchived, t.isOnBoard, t.executions.count, t.latestExecution?.id) == (1_757_000_200_000, false, true, false, 2, "e2"))
    #expect((sch.enabled, sch.mode, sch.cron, sch.timeZone, sch.nextRunAt, sch.lastTriggeredAt) == (true, "cron", "30 9 * * 1", "Europe/Berlin", 1_757_060_000_000, 1_757_000_000_000))
    #expect((sch.runCount, sch.maxRuns, sch.isOnce, sch.plannedAt, sch.runBudget, sch.isExhausted) == (2, 5, false, 1_757_060_000_000, 5, false))
    #expect((ex0.id, ex0.sessionID, ex0.startedAt, ex0.endedAt, ex0.result, ex0.initiatedBy) == ("e1", "s1", 1_757_000_050_000, 1_757_000_060_000, "succeeded", "agent"))
    #expect((ex0.isOpen, ex0.isExternal, t.executions[1].isOpen, t.executions[1].endedAt == nil, t.hasOpenExecution) == (false, false, true, true, true))
    #expect((ver.applicability, ver.isInFlight, ver.contract?.enabled, ver.contract?.modelSource, ver.contract?.route, ver.contract?.threshold) == ("enforced", false, true, "explicit", BoardModelRoute(provider: "acme", model: "judge", reasoningEffort: "high"), 0.7))
    #expect((ver.attempts.count, ver.latestAttempt?.stage, ver.latestAttempt?.score, ver.latestAttempt?.baseline, ver.hasPassingQualityAttempt) == (2, "quality", 0.9, 0.2, true))
    let bare = try #require(BoardSnapshot.parseResponse(F.bareSnapshot(revision: 1, tasks: [.object(["id": .string("t1"), "title": .string("Bare")])]))), bt = try #require(bare.task(id: "t1"))
    #expect((bare.sessionDefaultPermission, bare.teamRunAvailable, bare.cardDefaults, bare.power == nil, bare.scheduler == nil) == (nil, nil, nil, true, true))
    #expect((bt.description, bt.prompt, bt.status, bt.column, bt.createdAt, bt.archivedAt) == ("", "", "", nil, nil, nil))
    #expect((bt.tags.isEmpty, bt.schedule == nil, bt.executions.isEmpty, bt.permission == nil, bt.skipVerification == nil, bt.isOnBoard && !bt.hasOpenExecution) == (true, true, true, true, true, true))
    let unk = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 1, tasks: [.object(["id": .string("t1"), "status": .string("paused")])])))
    #expect((unk.task(id: "t1")?.status, unk.task(id: "t1")?.column, unk.onBoardTasks.count, unk.groups().map(\.isEmpty)) == ("paused", nil, 1, [true, true, true, true, true]))
    #expect(try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 3, tasks: [.object(["title": .string("x")]), .object(["id": .string("")])]))).tasks.isEmpty)
    var noRev = try #require(F.snapshotObject(revision: 21, tasks: []).objectValue); noRev.removeValue(forKey: "revision")
    #expect(try #require(BoardSnapshot.parseResponse(.object(["revision": .int(21), "snapshot": .object(noRev)]))).revision == 21)
    #expect((BoardSnapshot.parseResponse(.object(["snapshot": .object(["tasks": .array([])])])), BoardSnapshot.parseResponse(.object(["tasks": .array([])])), BoardSnapshot.parseResponse(.string("nope"))) == (nil, nil, nil))
    let gSnap = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 2, tasks: [F.task(id: "a", status: "todo"), F.task(id: "b", status: "backlog"), F.task(id: "c", status: "todo")]))), gs = gSnap.groups()
    #expect((gs.map(\.column), gs.map(\.title), gs[0].tasks.map(\.id), gs[1].tasks.map(\.id), gs[2].isEmpty) == (BoardColumn.displayOrder, ["Backlog", "Todo", "Running", "Done", "Failed"], ["b"], ["a", "c"], true))
    let hSnap = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 2, tasks: [F.task(id: "live", status: "todo"), F.task(id: "gone", status: "todo", archivedAt: 1_757_000_000_000), F.task(id: "inv", status: "todo", hidden: true)])))
    var incArch = BoardQuery(); incArch.includeArchived = true
    #expect((hSnap.onBoardTasks.map(\.id), hSnap.archivedTasks.map(\.id), hSnap.groups()[1].tasks.map(\.id), hSnap.groups(incArch)[1].tasks.map(\.id)) == (["live"], ["gone"], ["live"], ["live", "gone"]))
    let qSnap = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 2, tasks: [F.task(id: "tagged", status: "todo", tags: [.init(name: "ios")]), F.task(id: "other", status: "todo", tags: [.init(name: "web")]), F.task(id: "text", status: "done", description: "Ship the BOARD")])))
    var qTag = BoardQuery(); qTag.tag = "ios"; var qNdl = BoardQuery(); qNdl.needle = "board"; var qWeb = BoardQuery(); qWeb.needle = "WEB"; var qBlk = BoardQuery(); qBlk.needle = "   "
    #expect((qSnap.groups(qTag)[1].tasks.map(\.id), qSnap.groups(qNdl)[3].tasks.map(\.id), qSnap.groups(qWeb)[1].tasks.map(\.id), qBlk.isDefault, qSnap.groups(qBlk)[1].tasks.count) == (["tagged"], ["text"], ["other"], true, 2))
    let held = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 8, tasks: []))), rep = try #require(BoardSnapshot.parseResponse(.object(["revision": .int(9), "snapshot": .object(["revision": .int(9), "tasks": .array([])])]))), mrg = held.merging(rep)
    let upd = try #require(BoardSnapshot.parseResponse(.object(["revision": .int(10), "snapshot": .object(["revision": .int(10), "sessionDefaultPermission": .string("read-only")])])))
    #expect((mrg.revision, mrg.sessionDefaultPermission, mrg.maxSubtaskDepth, mrg.teamRunAvailable, mrg.goalRunEnabled, held.merging(upd).sessionDefaultPermission) == (9, "workspace-write", 2, true, true, "read-only"))
    let schSnap = try #require(BoardSnapshot.parseResponse(F.snapshot(revision: 1, tasks: [.object(["id": .string("once"), "status": .string("todo"), "schedule": .object(["enabled": .bool(true), "mode": .string("once"), "at": .int(1_757_100_000_000), "runCount": .int(1)])]), .object(["id": .string("spent"), "status": .string("todo"), "schedule": .object(["enabled": .bool(false), "mode": .string("cron"), "cron": .string("0 9 * * *"), "runCount": .int(3), "maxRuns": .int(3), "endedReason": .string("limit")])]), .object(["id": .string("legacy"), "status": .string("todo"), "schedule": .object(["enabled": .bool(true), "cron": .string("0 9 * * *")])])])))
    let sOnce = try #require(schSnap.task(id: "once")?.schedule), sSpent = try #require(schSnap.task(id: "spent")?.schedule), sLeg = try #require(schSnap.task(id: "legacy")?.schedule)
    #expect((sOnce.isOnce, sOnce.plannedAt, sOnce.runBudget, sOnce.isExhausted, sSpent.endedReason, sSpent.isExhausted) == (true, 1_757_100_000_000, 1, true, "limit", true))
    #expect((sLeg.mode, sLeg.cron, sLeg.runBudget, sLeg.isExhausted) == ("cron", "0 9 * * *", nil, false))
    let opts = try #require(BoardOptions.parse(F.options)), acc = try #require(opts.acceptance), cat = try #require(opts.catalog)
    #expect((opts.sessionDefaultPermission, opts.maxSubtaskDepth, opts.teamRunAvailable, opts.goalRunEnabled, opts.cardDefaults?.model) == ("read-only", 1, false, true, "acme/coder"))
    #expect((acc.settings, acc.contract?.route, acc.contract?.preset, cat.defaultRoute, cat.groups.map(\.id), cat.groups[0].models.map(\.id)) == (BoardVerificationSettings(enabled: true, model: "acme/judge", reasoningEffort: "high"), BoardModelRoute(provider: "acme", model: "judge", reasoningEffort: "high"), "coding", BoardModelRoute(provider: "acme", model: "coder"), ["acme"], ["coder", "writer"]))
    #expect((cat.efforts(provider: "acme", model: "coder").map(\.id), cat.defaultEffort(provider: "acme", model: "coder"), cat.efforts(provider: "acme", model: "writer").isEmpty, cat.model(provider: "acme", model: "ghost") == nil, cat.model(provider: "ghost", model: "coder") == nil) == (["low", "high"], "high", true, true, true))
    let emptyO = try #require(BoardOptions.parse(.object([:])))
    #expect((emptyO.acceptance == nil, emptyO.catalog == nil, emptyO.sessionDefaultPermission == nil, BoardOptions.parse(.array([])) == nil, BoardSnapshot.revision(in: .object(["revision": .int(42)])), BoardSnapshot.revision(in: .object(["revision": .double(42)]))) == (true, true, true, true, 42, nil))
  }
  @Test func actionEncodingVocabularyCommandsAndSchedulePresets() throws {
    let full = BoardNewTaskInput(title: "Ship it", description: "the whole thing", prompt: "run the tests", parentID: "t0", workspaceID: "w1", mode: "coding", permission: "workspace-write", model: "acme/coder", reasoningEffort: "high", reuseSession: true, teamRun: false, goalRun: true, skipVerification: true, tags: [.init(name: "ios", promptPrefix: "Prefer Swift."), .init(name: "ui")], schedule: .init(enabled: true, mode: "cron", cron: "30 9 * * 1", maxRuns: 4))
    #expect(try Envelope.encode(BoardAction.create(id: "t9", input: full).json) == #"{"id":"t9","input":{"description":"the whole thing","goalRun":true,"mode":"coding","model":"acme/coder","parentId":"t0","permission":"workspace-write","prompt":"run the tests","reasoningEffort":"high","reuseSession":true,"schedule":{"cron":"30 9 * * 1","enabled":true,"maxRuns":4,"mode":"cron"},"skipVerification":true,"tags":[{"name":"ios","promptPrefix":"Prefer Swift."},{"name":"ui"}],"teamRun":false,"title":"Ship it","workspaceId":"w1"},"kind":"create"}"#)
    #expect(try Envelope.encode(BoardAction.create(id: "t1", input: .init(title: "Only text", description: "", prompt: "", tags: [])).json) == #"{"id":"t1","input":{"description":"","prompt":"","title":"Only text"},"kind":"create"}"#)
    let minted = BoardAction.createTask(input: .init(title: "x"))
    if case .create(let id, _) = minted { #expect((id.count, BoardAction.createTask(input: .init(title: "x")) != minted) == (36, true)) } else { Issue.record("expected create") }
    #expect(try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init(title: "Renamed", permission: "read-only")).json) == #"{"kind":"update","patch":{"permission":"read-only","title":"Renamed"},"taskId":"t1"}"#)
    #expect(try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init(workspaceID: "", model: "", reasoningEffort: "")).json) == #"{"kind":"update","patch":{"model":"","reasoningEffort":"","workspaceId":""},"taskId":"t1"}"#)
    #expect(try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init(reuseSession: false, teamRun: true, goalRun: false, skipVerification: true)).json) == #"{"kind":"update","patch":{"goalRun":false,"reuseSession":false,"skipVerification":true,"teamRun":true},"taskId":"t1"}"#)
    #expect(try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init()).json) == #"{"kind":"update","patch":{},"taskId":"t1"}"#)
    let cleared = try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init(tags: .clear)).json)
    #expect((cleared, try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init(tags: .set([]))).json), try Envelope.encode(BoardAction.update(taskID: "t1", patch: .init(tags: .set([.init(name: "ios"), .init(name: "ui", promptPrefix: "Be brief.")]))).json)) == (#"{"kind":"update","patch":{"tags":null},"taskId":"t1"}"#, cleared, #"{"kind":"update","patch":{"tags":[{"name":"ios"},{"name":"ui","promptPrefix":"Be brief."}]},"taskId":"t1"}"#))
    for (act, exp) in [(BoardAction.move(taskID: "t1", status: .done), #"{"kind":"move","status":"done","taskId":"t1"}"#), (.archive(taskID: "t1"), #"{"kind":"archive","taskId":"t1"}"#), (.restore(taskID: "t1"), #"{"kind":"restore","taskId":"t1"}"#), (.delete(taskID: "t1"), #"{"kind":"delete","taskId":"t1"}"#), (.settle(taskID: "t1"), #"{"kind":"settle","taskId":"t1"}"#), (.run(taskID: "t1"), #"{"kind":"run","taskId":"t1"}"#), (.rerun(taskID: "t1"), #"{"kind":"rerun","taskId":"t1"}"#), (.resetVerification(taskID: "t1"), #"{"kind":"reset-verification","taskId":"t1"}"#), (.setSchedule(taskID: "t1", patch: .enabled(false)), #"{"kind":"set-schedule","patch":{"enabled":false},"taskId":"t1"}"#)] {
      #expect(try Envelope.encode(act.json) == exp)
    }
    #expect((BoardColumn.allCases.map(\.rawValue), BoardColumn.displayOrder) == (["backlog", "todo", "running", "done", "failed"], [.backlog, .todo, .running, .done, .failed]))
    for col in BoardColumn.allCases { #expect(try Envelope.encode(BoardAction.move(taskID: "t1", status: col).json) == "{\"kind\":\"move\",\"status\":\"\(col.rawValue)\",\"taskId\":\"t1\"}") }
    #expect(try Envelope.encode(BoardAction.recordExternalOutcome(taskID: "t1", result: .succeeded, initiatedBy: "claude", summary: "landed on main").json) == #"{"initiatedBy":"claude","kind":"record-external-outcome","result":"succeeded","summary":"landed on main","taskId":"t1"}"#)
    #expect(try Envelope.encode(BoardAction.recordExternalOutcome(taskID: "t1", result: .failed, initiatedBy: "  claude  ", summary: "   ").json) == #"{"initiatedBy":"  claude  ","kind":"record-external-outcome","result":"failed","taskId":"t1"}"#)
    let vocab: [BoardAction] = [.create(id: "t1", input: .init(title: "x")), .update(taskID: "t1", patch: .init()), .move(taskID: "t1", status: .todo), .archive(taskID: "t1"), .restore(taskID: "t1"), .delete(taskID: "t1"), .settle(taskID: "t1"), .run(taskID: "t1"), .rerun(taskID: "t1"), .recordExternalOutcome(taskID: "t1", result: .failed, initiatedBy: "claude", summary: nil), .resetVerification(taskID: "t1"), .setSchedule(taskID: "t1", patch: .enabled(false))]
    #expect(vocab.map(\.kind) == ["create", "update", "move", "archive", "restore", "delete", "settle", "run", "rerun", "record-external-outcome", "reset-verification", "set-schedule"])
    #expect((BoardTaskPatch().isEmpty, BoardTaskPatch(title: "x").isEmpty, BoardTaskPatch(tags: .clear).isEmpty, BoardSchedulePatch().isEmpty, BoardSchedulePatch.enabled(true).isEmpty) == (true, false, false, true, false))
    #expect(try Envelope.encode(BoardCommand(action: .archive(taskID: "t1"), requestID: "r-1").payload) == #"{"action":{"kind":"archive","taskId":"t1"},"requestId":"r-1"}"#)
    let c1 = BoardCommand(action: .settle(taskID: "t1")), c2 = BoardCommand(action: .settle(taskID: "t1")), cRetry = BoardCommand(action: c1.action, requestID: c1.requestID)
    #expect((c1.requestID != c2.requestID, c1.payload != c2.payload, cRetry == c1, c1.requestID == c1.requestID.lowercased(), c1.requestID.count <= 256, Set((0..<32).map { _ in BoardCommand.makeRequestID() }).count) == (true, true, true, true, true, 32))
    let daily = try #require(BoardSchedulePreset.daily(hour: 9, minute: 30)), weekly = try #require(BoardSchedulePreset.weekly(.monday, hour: 7, minute: 5)), sun = try #require(BoardSchedulePreset.weekly(.sunday, hour: 0, minute: 0))
    #expect((daily.mode, daily.cron, daily.isOnce, weekly.cron, sun.cron, weekly.patch()) == ("cron", "30 9 * * *", false, "5 7 * * 1", "0 0 * * 0", BoardSchedulePatch(enabled: true, mode: "cron", cron: "5 7 * * 1")))
    #expect(try Envelope.encode(BoardAction.setSchedule(taskID: "t1", patch: weekly.patch(enabled: false, maxRuns: 3)).json) == #"{"kind":"set-schedule","patch":{"cron":"5 7 * * 1","enabled":false,"maxRuns":3,"mode":"cron"},"taskId":"t1"}"#)
    let once = BoardSchedulePreset.once(atMilliseconds: 1_757_100_000_000), rule = once.rule(maxRuns: 5)
    #expect((once.isOnce, once.mode, once.cron == nil, rule.maxRuns == nil, rule.json) == (true, "once", true, true, .object(["enabled": .bool(true), "mode": .string("once"), "at": .int(1_757_100_000_000)])))
    #expect((BoardSchedulePreset.daily(hour: 24, minute: 0), BoardSchedulePreset.daily(hour: -1, minute: 0), BoardSchedulePreset.daily(hour: 9, minute: 60), BoardSchedulePreset.weekly(.friday, hour: 23, minute: 59) != nil) == (nil, nil, nil, true))
    let d8 = try #require(BoardSchedulePreset.daily(hour: 8, minute: 0))
    #expect(try Envelope.encode(BoardAction.create(id: "t1", input: .init(title: "x", schedule: d8.rule())).json) == #"{"id":"t1","input":{"description":"","prompt":"","schedule":{"cron":"0 8 * * *","enabled":true,"mode":"cron"},"title":"x"},"kind":"create"}"#)
  }
}

@Suite("board model catalog & serial write queue") @MainActor struct BoardModelAndQueueTests {
  @Test func realHostOptionsBodyParsesCatalogWithoutVerificationBlock() async throws {
    let realBody = decodeJSON(#"{"catalog":{"default":{"provider":"acme","model":"coder","reasoningEffort":"high"},"groups":[{"id":"acme","name":"Acme","models":[{"id":"coder","name":"Coder","reasoning":{"efforts":[{"id":"low"},{"id":"high"}],"defaultEffort":"high"}},{"id":"writer","name":"Writer"}]}]},"meta":{"sessionDefaultPermission":"workspace-write","cardDefaults":{"model":"acme/coder"},"maxSubtaskDepth":2}}"#)
    let opts = try #require(BoardOptions.parse(realBody))
    #expect(opts.acceptance == nil)
    let cat = try #require(opts.catalog)
    #expect(cat.defaultRoute == BoardModelRoute(provider: "acme", model: "coder", reasoningEffort: "high"))
    #expect(cat.efforts(provider: "acme", model: "coder").map { $0.id } == ["low", "high"])
    #expect(cat.defaultEffort(provider: "acme", model: "coder") == "high")
    #expect(opts.sessionDefaultPermission == "workspace-write" && opts.maxSubtaskDepth == 2)
    let store = BoardStore(transport: FakeBoardTransport(options: .body(realBody)))
    await store.loadOptions()
    #expect(store.catalog != nil)
    #expect(store.modelOptions.map { $0.id } == ["acme/coder", "acme/writer"])
    #expect(store.effortOptions(provider: "acme", model: "coder").map { $0.id } == ["low", "high"])
    let legacy = try #require(BoardOptions.parse(BoardFixtures.options))
    #expect(legacy.catalog?.defaultRoute == BoardModelRoute(provider: "acme", model: "coder"))
  }
  @Test func modelSelectionPatchOnlySendsModelAndNeverClearsEffort() throws {
    let realBody = decodeJSON(#"{"catalog":{"groups":[{"id":"acme","models":[{"id":"coder","reasoning":{"efforts":[{"id":"low"},{"id":"high"}],"defaultEffort":"high"}},{"id":"writer"}]}]}}"#)
    let catalog = try #require(BoardOptions.parse(realBody)?.catalog)
    let switchModel = BoardRules.modelPatch(provider: "acme", model: "writer")
    #expect(switchModel.model == "acme/writer" && switchModel.reasoningEffort == nil)
    #expect(switchModel.json["model"]?.stringValue == "acme/writer" && switchModel.json["reasoningEffort"] == nil)
    let keepBase = BoardSnapshot(revision: 1, tasks: [BoardTask(id: "t1", title: "T", status: "todo", model: "acme/coder", reasoningEffort: "high")])
    let projected = try #require(keepBase.projecting(.update(taskID: "t1", patch: switchModel)))
    #expect(projected.task(id: "t1")?.model == "acme/writer" && projected.task(id: "t1")?.reasoningEffort == "high")
    #expect(BoardRules.supportsEffort("high", provider: "acme", model: "coder", catalog: catalog))
    #expect(!BoardRules.supportsEffort("turbo", provider: "acme", model: "coder", catalog: catalog))
    let explicitClear = BoardTaskPatch(reasoningEffort: "")
    #expect(explicitClear.json["reasoningEffort"]?.stringValue == "")
    let input = BoardNewTaskInput(title: "New", prompt: "Do", model: "acme/coder", reasoningEffort: "high")
    #expect(input.json["model"]?.stringValue == "acme/coder" && input.json["reasoningEffort"]?.stringValue == "high")
    let defaultInput = BoardNewTaskInput(title: "New", prompt: "Do")
    #expect(defaultInput.json["model"] == nil && defaultInput.json["reasoningEffort"] == nil)
  }
  @Test func refusedUpdateRollsBackOptimisticFields() async throws {
    let taskJSON = decodeJSON(#"{"id":"t1","title":"Title","prompt":"old prompt","status":"todo","model":"acme/coder","reasoningEffort":"high"}"#)
    let transport = FakeBoardTransport(
      snapshots: [.body(BoardFixtures.snapshot(revision: 10, tasks: [taskJSON]))],
      applies: [.failure(.init(code: ProtocolV1.Code.boardRefused, message: "nope"))]
    )
    let store = BoardStore(transport: transport)
    await store.load()
    let refusedResult = await store.apply(.update(taskID: "t1", patch: BoardTaskPatch(prompt: "will fail", reasoningEffort: "low")))
    #expect(!refusedResult)
    #expect(store.task(id: "t1")?.prompt == "old prompt")
    #expect(store.task(id: "t1")?.reasoningEffort == "high")
    #expect(store.errorMessage?.contains("board-refused") == true)
    #expect(store.applying == false)
  }
  @Test func updateProjectsOptimisticallyAndRollsBackOnRefusal() throws {
    let taskJSON = decodeJSON(#"{"id":"t1","title":"Title","prompt":"old prompt","status":"todo","model":"acme/coder","reasoningEffort":"high","tags":[{"name":"ios"}]}"#)
    let base = try #require(BoardSnapshot.parseResponse(BoardFixtures.snapshot(revision: 10, tasks: [taskJSON])))
    let patch = BoardTaskPatch(prompt: "  updated prompt  ", model: "acme/coder", reasoningEffort: "low", tags: .set([BoardTag(name: "ui")]))
    let projected = try #require(base.projecting(.update(taskID: "t1", patch: patch)))
    #expect(projected.task(id: "t1")?.prompt == "updated prompt")
    #expect(projected.task(id: "t1")?.model == "acme/coder" && projected.task(id: "t1")?.reasoningEffort == "low")
    #expect(projected.task(id: "t1")?.tags == [BoardTag(name: "ui")])
    #expect(projected.task(id: "t1")?.title == "Title" && projected.revision == 10)
    let cleared = try #require(base.projecting(.update(taskID: "t1", patch: BoardTaskPatch(reasoningEffort: ""))))
    #expect(cleared.task(id: "t1")?.reasoningEffort == nil && cleared.task(id: "t1")?.model == "acme/coder")
    #expect(base.projecting(.update(taskID: "missing", patch: patch)) == nil)
  }
  @Test func concurrentUpdatesQueueSeriallyInsteadOfBeingSwallowedByApplying() async throws {
    let t1 = decodeJSON(#"{"id":"t1","title":"Title","prompt":"v0","status":"todo"}"#)
    let transport = SerialQueueProbeTransport(initialPrompt: "v0", baseTask: t1)
    let store = BoardStore(transport: transport)
    await store.load()
    let w1 = Task { await store.apply(.update(taskID: "t1", patch: BoardTaskPatch(prompt: "v1"))) }
    await transport.waitForCalls(1)
    #expect(store.task(id: "t1")?.prompt == "v1")
    let w2 = Task { await store.apply(.update(taskID: "t1", patch: BoardTaskPatch(prompt: "v2", reasoningEffort: "high"))) }
    let w3 = Task { await store.apply(.update(taskID: "t1", patch: BoardTaskPatch(prompt: "v3", model: "acme/coder"))) }
    for _ in 0..<20 { await Task.yield() }
    #expect(await transport.maxConcurrent == 1)
    #expect(await transport.calls.count == 1)
    #expect(store.applying == true)
    await transport.releaseAll()
    let results = await [w1.value, w2.value, w3.value]
    #expect(results == [true, true, true])
    #expect(await transport.calls.count == 3)
    #expect(await transport.maxConcurrent == 1)
    #expect(store.applying == false)
    #expect(store.errorMessage == nil)
    #expect(store.revision == 4)
    #expect(store.task(id: "t1")?.prompt == "v3" && store.task(id: "t1")?.reasoningEffort == "high" && store.task(id: "t1")?.model == "acme/coder")
  }


}

private actor SerialQueueProbeTransport: BoardTransport {
  private var currentPrompt: String
  private let baseTask: JSONValue
  private var held: [CheckedContinuation<Void, Never>] = []
  private(set) var calls: [String] = []
  private(set) var maxConcurrent = 0
  private var concurrent = 0
  private var revision = 1
  private var released = false
  init(initialPrompt: String, baseTask: JSONValue) { self.currentPrompt = initialPrompt; self.baseTask = baseTask }
  func boardSnapshot() async throws -> JSONValue {
    .object(["snapshot": .object(["revision": .int(revision), "tasks": .array([taskRow(currentPrompt)])])])
  }
  func boardOptions() async throws -> JSONValue { .object([:]) }
  func applyBoard(_ command: BoardCommand) async throws -> JSONValue {
    calls.append(command.action.kind)
    concurrent += 1
    maxConcurrent = max(maxConcurrent, concurrent)
    if !released {
      await withCheckedContinuation { held.append($0) }
    }
    revision += 1
    if let patch = command.action.json["patch"] {
      if let p = patch["prompt"]?.stringValue { currentPrompt = p }
    }
    concurrent -= 1
    return .object(["snapshot": .object(["revision": .int(revision), "tasks": .array([taskRow(currentPrompt)])])])
  }
  private func taskRow(_ prompt: String) -> JSONValue {
    guard var obj = baseTask.objectValue else { return baseTask }
    obj["prompt"] = .string(prompt)
    if prompt == "v2" { obj["reasoningEffort"] = .string("high") }
    if prompt == "v3" { obj["reasoningEffort"] = .string("high"); obj["model"] = .string("acme/coder") }
    return .object(obj)
  }
  func waitForCalls(_ count: Int) async {
    for _ in 0..<2_000 {
      if calls.count >= count { return }
      await Task.yield()
    }
    Issue.record("SerialQueueProbeTransport timed out waiting for calls")
  }
  func releaseAll() {
    released = true
    let pending = held
    held.removeAll()
    for c in pending { c.resume() }
  }
}

actor FakeBoardTransport: BoardTransport {
  enum Reply: Sendable { case body(JSONValue); case failure(BridgeFailure) }
  private var snapshots: [Reply], options: [Reply], applies: [Reply], holding = false, hold: CheckedContinuation<Void, Never>?
  private(set) var snapshotCalls = 0, optionCalls = 0, applyCalls = 0, applied: [BoardCommand] = []
  init(snapshots: [Reply] = [], options: Reply = .body(.object([:])), applies: [Reply] = []) { self.snapshots = snapshots; self.options = [options]; self.applies = applies }
  func holdNextReplies() { holding = true }
  func release() { holding = false; hold?.resume(); hold = nil }
  func boardSnapshot() async throws -> JSONValue { snapshotCalls += 1; await gate(); return try Self.pop(&snapshots, ProtocolV1.Method.boardSnapshot) }
  func boardOptions() async throws -> JSONValue { optionCalls += 1; await gate(); return try Self.pop(&options, ProtocolV1.Method.boardOptions) }
  func applyBoard(_ command: BoardCommand) async throws -> JSONValue { applyCalls += 1; applied.append(command); await gate(); return try Self.pop(&applies, ProtocolV1.Method.boardApply) }
  private func gate() async { if holding { await withCheckedContinuation { hold = $0 } } }
  private static func pop(_ q: inout [Reply], _ m: String) throws -> JSONValue {
    guard let r = q.first else { throw BridgeRequestFailure.refused(.init(code: ProtocolV1.Code.internalError, message: "no reply for " + m)) }
    if q.count > 1 { q.removeFirst() }
    switch r { case .body(let v): return v; case .failure(let f): throw BridgeRequestFailure.refused(f) }
  }
}
enum BoardFixtures {
  static func task(id: String, status: String, description: String = "", tags: [BoardTag] = [], archivedAt: Int? = nil, hidden: Bool = false) -> JSONValue {
    var o: [String: JSONValue] = ["id": .string(id), "title": .string(id), "status": .string(status), "description": .string(description)]
    if !tags.isEmpty { o["tags"] = .array(tags.map(\.json)) }; if let archivedAt { o["archivedAt"] = .int(archivedAt) }; if hidden { o["hidden"] = .bool(true) }
    return .object(o)
  }
  static func snapshot(revision: Int, tasks: [JSONValue]) -> JSONValue { .object(["snapshot": snapshotObject(revision: revision, tasks: tasks)]) }
  static func bareSnapshot(revision: Int, tasks: [JSONValue]) -> JSONValue { .object(["snapshot": .object(["revision": .int(revision), "tasks": .array(tasks)])]) }
  static func snapshotObject(revision: Int, tasks: [JSONValue]) -> JSONValue {
    .object(["schemaVersion": .int(6), "revision": .int(revision), "tasks": .array(tasks), "scheduler": .object(["timeZone": .string("Europe/Berlin"), "lastTickAt": .int(1_757_000_000_000)]), "power": .object(["platform": .string("darwin"), "phase": .string("active"), "enabled": .bool(true), "runningSessions": .int(1), "armedSchedules": .int(2), "sessionStateKnown": .bool(true)]), "sessionDefaultPermission": .string("workspace-write"), "maxSubtaskDepth": .int(2), "teamRunAvailable": .bool(true), "goalRunEnabled": .bool(true), "cardDefaults": .object(["mode": .string("coding"), "permission": .string("read-only")]), "extensions": .object([:])])
  }
  static let fullTask = decodeJSON(#"{"id":"t1","title":"Ship the board","description":"protocol 12","prompt":"do the thing","status":"running","createdAt":1757000000000,"updatedAt":1757000100000,"parentId":"t0","tags":[{"name":"ios","promptPrefix":"Prefer Swift."},{"name":"ui"}],"schedule":{"enabled":true,"mode":"cron","cron":"30 9 * * 1","timeZone":"Europe/Berlin","nextRunAt":1757060000000,"lastTriggeredAt":1757000000000,"runCount":2,"maxRuns":5},"executions":[{"id":"e1","sessionId":"s1","startedAt":1757000050000,"endedAt":1757000060000,"result":"succeeded","error":null,"initiatedBy":"agent","verification":{"contract":{"enabled":true,"modelSource":"explicit","route":{"provider":"acme","model":"judge","reasoningEffort":"high"},"preset":"coding","threshold":0.7},"attempts":[{"index":1,"at":1757000055000,"stage":"exception","passed":false,"error":"timeout"},{"index":1,"at":1757000056000,"stage":"quality","passed":true,"score":0.9,"baseline":0.2}],"applicability":"enforced"}},{"id":"e2","startedAt":1757000070000}],"workspaceId":"w1","mode":"coding","permission":"workspace-write","model":"acme/coder","reasoningEffort":"high","reuseSession":true,"teamRun":false,"goalRun":true,"skipVerification":false,"archivedAt":1757000200000,"hidden":false}"#)
  static let options = decodeJSON(#"{"verification":{"settings":{"enabled":true,"model":"acme/judge","reasoningEffort":"high"},"contract":{"enabled":true,"modelSource":"explicit","route":{"provider":"acme","model":"judge","reasoningEffort":"high"},"preset":"coding","threshold":0.7},"catalog":{"default":{"provider":"acme","model":"coder"},"groups":[{"id":"acme","name":"Acme","models":[{"id":"coder","name":"Coder","reasoning":{"efforts":[{"id":"low","name":"Low"},{"id":"high","name":"High"}],"defaultEffort":"high"}},{"id":"writer","name":"Writer"}]}]}},"meta":{"sessionDefaultPermission":"read-only","maxSubtaskDepth":1,"teamRunAvailable":false,"goalRunEnabled":true,"cardDefaults":{"model":"acme/coder"}}}"#)
}
