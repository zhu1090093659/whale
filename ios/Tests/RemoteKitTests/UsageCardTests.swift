import Foundation
import Testing
@testable import RemoteKit
@Suite("usage card, trend, model window, heatmap & store (§31/§33)") struct UsageCardTests {
  private func totals(_ prompt: Int, _ output: Int?, turn: Int = 1) -> UsageTotals {
    var t = UsageTotals(); t.fold(UsageUpdate(usage: TokenUsage(inputTokens: prompt, outputTokens: output), turn: turn, step: turn)); return t
  }
  private func bucket(input: Int = 0, output: Int = 0, cacheRead: Int = 0, cacheWrite: Int = 0, reasoning: Int = 0) -> JSONValue {
    .object(["input": .int(input), "output": .int(output), "cacheRead": .int(cacheRead), "cacheWrite": .int(cacheWrite), "reasoning": .int(reasoning)])
  }
  private func day(_ d: String, input: Int, output: Int = 0) -> JSONValue {
    .object(["day": .string(d), "input": .int(input), "output": .int(output), "cacheRead": .int(0), "cacheWrite": .int(0), "reasoning": .int(0)])
  }
  private func ledger(days: [JSONValue], today: JSONValue? = nil, month: JSONValue? = nil, spend: JSONValue? = nil) -> UsageStats? {
    var b: [String: JSONValue] = ["today": today ?? bucket(), "month": month ?? bucket(), "days": .array(days)]
    if let spend { b["observedSpend"] = spend }
    if case .stats(let s)? = UsageStatsAnswer.parse(.object(b)) { return s }; return nil
  }
  private func trend(_ s: UsageStats) -> UsageCard.Trend? { UsageCard(totals: UsageTotals(), context: nil, balance: nil, threshold: 5, stats: s).trend }
  private func hmDay(_ text: String, _ total: Int) -> UsageStats.Day { .init(day: text, buckets: .init(input: total, output: 0, cacheRead: 0, cacheWrite: 0, reasoning: 0)) }
  @Test func capabilityWireCardBlocksThresholdAndModelWindow() {
    #expect((ProtocolV1.usageCapability, ProtocolV1.clientCapabilities.dropLast(18).last, ProtocolV1.clientCapabilities.filter { $0 == ProtocolV1.usageCapability }.count, ProtocolV1.Method.usageSession, ProtocolV1.Method.usageBalance) == ("usage.v1", ProtocolV1.usageCapability, 1, "usage.session", "usage.balance"))
    #expect((ProtocolV1.usageStatsCapability, ProtocolV1.clientCapabilities.dropFirst(20).prefix(4), ProtocolV1.clientCapabilities.filter { $0 == ProtocolV1.usageStatsCapability }.count, ProtocolV1.Method.usageStats) == ("usage.stats.v1", [ProtocolV1.usageCapability, ProtocolV1.usageStatsCapability, ProtocolV1.uiCapability, ProtocolV1.uiListCapability], 1, "usage.stats"))
    #expect((UsageRequest.session("s1"), UsageRequest.balance(provider: "deepseek"), UsageRequest.stats(), UsageRequest.stats(days: 7), UsageRequest.stats(days: 400), UsageRequest.stats(days: 0)) == (.object(["sessionId": .string("s1")]), .object(["provider": .string("deepseek")]), .object([:]), .object(["days": .int(7)]), .object(["days": .int(60)]), .object(["days": .int(1)])))
    var sum = UsageTotals()
    sum.fold(UsageUpdate(usage: TokenUsage(inputTokens: 100, outputTokens: 40, cacheReadTokens: 900), turn: 1, step: 1))
    sum.fold(UsageUpdate(usage: TokenUsage(inputTokens: 100, outputTokens: 60, cacheReadTokens: 900), turn: 2, step: 2))
    #expect((sum.outputTokens, sum.promptTokens, sum.cacheShare) == (100, 2_000, 0.9))
    let miss = totals(500, nil), cMiss = UsageCard(totals: miss, context: nil, balance: nil, threshold: 5)
    #expect((miss.outputTokens, miss.promptTokens, cMiss.conversation?.inputText, cMiss.conversation?.outputText) == (nil, 500, "500", nil))
    let noWin = UsageCard(totals: totals(28_000, 300), context: UsageContext(), balance: nil, threshold: 5)
    #expect((noWin.context?.headline, noWin.context?.percentText, noWin.context?.fraction, noWin.context?.compositionText, noWin.context?.modelWindow) == ("28.0k tokens", nil, nil, nil, nil))
    let withWin = UsageCard(totals: totals(28_000, 300), context: UsageContext(contextWindow: 128_000, composition: UsageComposition(system: 2_148, tools: 6_872, messages: 18_430)), balance: nil, threshold: 5)
    #expect((withWin.context?.percentText, withWin.context?.fraction, withWin.context?.compositionText) == ("22% of 128.0k", 0.21875, "System 2.1k · Tools 6.9k · Messages 18.4k · estimated"))
    #expect((UsageComposition.parse(.object(["system": .int(1), "tools": .int(2), "messages": .int(3)])) == nil, UsageComposition.parse(.object(["system": .int(1), "tools": .int(2), "messages": .int(3), "estimated": .bool(true)]))?.total) == (true, 6))
    let emptyCtx = UsageContext.parse(.object([:]))
    #expect((emptyCtx.contextWindow == nil, emptyCtx.composition == nil, emptyCtx.isEmpty) == (true, true, true))
    let conv = UsageCard(totals: totals(1_000, 250, turn: 3), context: nil, balance: nil, threshold: 5)
    #expect((conv.conversation?.inputText, conv.conversation?.outputText, conv.conversation?.cacheHitText, conv.conversation?.footnote) == ("1.0k", "250", nil, "1 turn · input includes cache hits"))
    let bal = UsageCard(totals: totals(1_000, 100), context: nil, balance: .amounts(.init(provider: "deepseek", currency: "CNY", total: 42.8, toppedUp: 50, granted: 0)), threshold: 5)
    #expect((bal.balance?.totalText, bal.balance?.toppedUpText, bal.balance?.grantedText, bal.balance?.isLow) == ("¥42.80", "¥50.00", "¥0.00", false))
    let ref = UsageCard(totals: totals(1_000, 100), context: nil, balance: .unsupported(.init(provider: "deepseek", code: UsageBalanceRefusalCode.noCredential)), threshold: 5)
    #expect((ref.balance == nil, ref.context != nil, ref.conversation != nil, UsageBalance.parse(.object(["provider": .string("deepseek")])) == nil) == (true, true, true, true))
    let lowAmt = UsageBalanceAmounts(provider: "deepseek", currency: "CNY", total: 3.5, toppedUp: 0, granted: 5)
    #expect((UsageCard(totals: totals(10, 1), context: nil, balance: .amounts(lowAmt), threshold: 5).balance?.isLow, UsageCard(totals: totals(10, 1), context: nil, balance: .amounts(lowAmt), threshold: 1).balance?.isLow) == (true, false))
    let leg = UsageCard(totals: totals(28_000, 300), context: nil, balance: nil, threshold: 5)
    #expect((leg.context?.headline, leg.conversation != nil, leg.balance == nil, leg.isEmpty, UsageCard(totals: UsageTotals(), context: nil, balance: nil, threshold: 5).isEmpty) == ("28.0k tokens", true, true, false, true))
    let d = scratchDefaults("usage.threshold")
    #expect((UsageReminderThreshold.load(from: d), UsageReminderThreshold.choices.contains(UsageReminderThreshold.fallback), UsageReminderThreshold.label(5)) == (5, true, "¥5"))
    UsageReminderThreshold.save(10, to: d); #expect(UsageReminderThreshold.load(from: d) == 10)
    UsageReminderThreshold.save(-3, to: d); #expect(UsageReminderThreshold.load(from: d) == 0)
    let hw = UsageCard(totals: totals(28_000, 10), context: UsageContext(contextWindow: 128_000, modelContextWindow: 1_000_000), balance: nil, threshold: 5)
    let mw = UsageCard(totals: totals(28_000, 10), context: UsageContext(modelContextWindow: 1_000_000), balance: nil, threshold: 5)
    #expect((hw.context?.percentText, hw.context?.windowIsDeclared, hw.context?.denominator, mw.context?.percentText, mw.context?.fraction, mw.context?.windowIsDeclared) == ("22% of 128.0k", false, 128_000, "3% of 1.0M (model)", 0.028, true))
    let pBoth = UsageContext.parse(.object(["contextWindow": .int(128_000), "modelContextWindow": .int(1_000_000)])), pDecl = UsageContext.parse(.object(["modelContextWindow": .int(1_000_000)]))
    #expect((mw.context?.window == nil, pBoth.contextWindow, pBoth.modelContextWindow, pBoth.isEmpty, pDecl.contextWindow, pDecl.modelContextWindow) == (true, 128_000, 1_000_000, false, nil, 1_000_000))
    #expect(UsageContext.parse(.object(["modelContextWindow": .int(0)])).modelContextWindow == nil)
  }
  @Test func trendLedgerAndHeatmap() throws {
    let s1 = try #require(ledger(days: [day("2026-10-24", input: 100), day("2026-10-25", input: 400), day("2026-10-26", input: 40)], today: bucket(input: 12_400, output: 1_180, cacheRead: 96_000, reasoning: 620), month: bucket(input: 310_000, output: 24_900, cacheRead: 2_400_000)))
    let t1 = try #require(trend(s1))
    #expect((t1.todayText, t1.monthText, t1.days.count, t1.caption, t1.spendText) == ("Input 12.4k · Output 1.2k · Cache read 96.0k · Cache write 0 · Reasoning 620", "Input 310.0k · Output 24.9k · Cache read 2.4M · Cache write 0 · Reasoning 0", 3, "Last 3 days", nil))
    #expect((UsageCard.Trend.line(.init(input: 0, output: 0, cacheRead: 0, cacheWrite: 0, reasoning: 0)), UsageStats.Buckets.parse(.object(["input": .int(1), "output": .int(2), "cacheRead": .int(3), "reasoning": .int(4)])) == nil, ledger(days: [day("2026-10-25", input: 100), .object(["day": .string("2026-10-26"), "input": .int(1)])]) == nil) == ("Input 0 · Output 0 · Cache read 0 · Cache write 0 · Reasoning 0", true, true))
    for code in [UsageStatsRefusalCode.noPlugin, UsageStatsRefusalCode.probeFailed] {
      if case .unsupported(let r)? = UsageStatsAnswer.parse(.object(["unsupported": .string(code), "reason": .string("r")])) { #expect((r.code, r.isKnownCode) == (code, true)) } else { Issue.record("expected refusal") }
    }
    let since = Date(timeIntervalSince1970: 1_792_929_600)
    let tSpend = try #require(ledger(days: [day("2026-10-25", input: 10)], spend: .object(["cny": .double(1.86), "since": .double(since.timeIntervalSince1970 * 1000)])).flatMap(trend))
    let tNoSpend = try #require(ledger(days: [day("2026-10-25", input: 10)]).flatMap(trend))
    #expect((tSpend.spendText, tSpend.observedSpend?.cny, tNoSpend.spendText) == ("Observed spend ¥1.86 · since 2026-10-25", 1.86, nil))
    let tFlat = try #require(ledger(days: [day("2026-10-24", input: 0)]).flatMap(trend)), tEmpty = try #require(ledger(days: []).flatMap(trend))
    #expect((UsageHeatmap(days: tFlat.days).peak, UsageHeatmap(days: tFlat.days).cells.allSatisfy { $0.level == 0 }, tFlat.caption, tEmpty.days.isEmpty, tEmpty.caption) == (0, true, "Last 1 day", true, nil))
    let hmEpoch = UsageHeatmap(days: [hmDay("1970-01-01", 5)])
    #expect((UsageHeatmap.ordinal(of: "1970-01-01"), hmEpoch.cells.first?.column, hmEpoch.cells.first?.row, hmEpoch.rows) == (0, 3, 0, 1))
    let feb = try #require(UsageHeatmap.ordinal(of: "2024-02-29")), bef = try #require(UsageHeatmap.ordinal(of: "2024-02-28")), aft = try #require(UsageHeatmap.ordinal(of: "2024-03-01"))
    #expect((feb - bef, aft - feb, UsageHeatmap.ordinal(of: "2026-13-01"), UsageHeatmap.ordinal(of: "yesterday"), UsageHeatmap.ordinal(of: "2026-10")) == (1, 1, nil, nil, nil))
    let hm30 = UsageHeatmap(days: (1...30).map { hmDay(String(format: "2026-09-%02d", $0), $0) })
    #expect((hm30.cells.count, hm30.rows) == (30, (hm30.cells[0].column + 29) / 7 + 1))
    for (p, n) in zip(hm30.cells, hm30.cells.dropFirst()) { #expect((n.column, n.row) == ((p.column + 1) % 7, p.row + (n.column == 0 ? 1 : 0))) }
    let hmGap = UsageHeatmap(days: [hmDay("2026-09-01", 1), hmDay("2026-09-03", 2)]), hmNil = UsageHeatmap(days: [])
    #expect((hmGap.cells.count, hmGap.cells[1].column, hmNil.cells.isEmpty, hmNil.rows, hmNil.columns) == (2, (hmGap.cells[0].column + 2) % 7, true, 0, 7))
    #expect([(0, 100), (25, 100), (26, 100), (50, 100), (51, 100), (76, 100), (100, 100), (0, 0)].map { UsageHeatmap.level(total: $0.0, peak: $0.1) } == [0, 1, 2, 2, 3, 4, 4, 0])
  }
  @MainActor @Test func storeUsageAndStatsReads() async {
    let mk: (Set<String>, FakeUsageTransport) async -> SessionStore = { caps, t in let s = makeTestStore(usageTransport: t); s.hostCapabilitiesFixture = caps; await s.adoptLink(.live(paired: true)); return s }
    let amts: (Double, Double, Double) -> JSONValue = { .object(["provider": .string("deepseek"), "currency": .string("CNY"), "total": .double($0), "toppedUp": .double($1), "granted": .double($2), "updatedAt": .int(1_792_740_000_000)]) }
    let t0 = FakeUsageTransport(session: .success(.object([:])), balance: .success(.object([:]))), s0 = await mk([], t0)
    await s0.loadUsageDetail(sessionID: "s1", provider: "deepseek")
    #expect((await t0.sessionCalls.isEmpty, await t0.balanceCalls.isEmpty, await t0.statsCalls.isEmpty, s0.usageContext == nil, s0.usageBalance == nil, s0.usageStats == nil) == (true, true, true, true, true, true))
    let statsBody: JSONValue = .object(["updatedAt": .int(1_792_929_600_000), "today": bucket(input: 10, output: 2), "month": bucket(input: 100, output: 20), "days": .array([day("2026-10-24", input: 30), day("2026-10-25", input: 40), day("2026-10-26", input: 30)])])
    let t1 = FakeUsageTransport(session: .success(.object(["contextWindow": .int(128_000), "composition": .object(["system": .int(1_000), "tools": .int(2_000), "messages": .int(3_000), "estimated": .bool(true)])])), balance: .success(amts(42.8, 50, 0)), stats: .success(statsBody))
    let s1 = await mk([ProtocolV1.usageCapability, ProtocolV1.usageStatsCapability], t1)
    await s1.loadUsageDetail(sessionID: "s1", provider: "deepseek")
    #expect((await t1.sessionCalls, await t1.balanceCalls, await t1.statsCalls, s1.usageContext?.contextWindow, s1.usageContext?.composition?.total, s1.usageStats?.days.count) == (["s1"], ["deepseek"], [30], 128_000, 6_000, 3))
    if case .amounts(let a)? = s1.usageBalance { #expect(a.total == 42.8) } else { Issue.record("expected amounts") }
    #expect(UsageCard(totals: UsageTotals(), context: s1.usageContext, balance: s1.usageBalance, threshold: 5, stats: s1.usageStats).trend?.todayText == "Input 10 · Output 2 · Cache read 0 · Cache write 0 · Reasoning 0")
    let t2 = FakeUsageTransport(session: .success(.object([:])), balance: .success(.object([:]))), s2 = await mk([ProtocolV1.usageCapability], t2)
    await s2.loadUsageDetail(sessionID: "s1"); await s2.adoptModelCatalog(ModelCatalog(current: ModelSelection(provider: "", model: "deepseek-chat")), sessionID: "s1")
    #expect((await t2.sessionCalls, await t2.balanceCalls.isEmpty, s2.usageBalance == nil) == (["s1"], true, true))
    let t3 = FakeUsageTransport(session: .success(.object(["contextWindow": .int(1_000_000)])), balance: .success(amts(1_882.48, 48.52, 1_833.95))), s3 = await mk([ProtocolV1.usageCapability], t3)
    await s3.loadUsageDetail(sessionID: "s1"); #expect(await t3.balanceCalls.isEmpty)
    await s3.adoptModelCatalog(ModelCatalog(current: ModelSelection(provider: "deepseek", model: "deepseek-chat")), sessionID: "s1")
    #expect(await t3.balanceCalls == ["deepseek"])
    if case .amounts(let a)? = s3.usageBalance { #expect((a.currency, a.total) == ("CNY", 1_882.48)) } else { Issue.record("late catalog balance missing") }
    let c3 = UsageCard(totals: UsageTotals(), context: s3.usageContext, balance: s3.usageBalance, threshold: 5)
    #expect((c3.balance?.totalText, c3.balance?.isLow) == ("¥1882.48", false))
    let t4 = FakeUsageTransport(session: .success(.object([:])), balance: .success(.object(["provider": .string("deepseek"), "unsupported": .string(UsageBalanceRefusalCode.notDeepSeekRoute), "reason": .string("r")]))), s4 = await mk([ProtocolV1.usageCapability], t4)
    await s4.loadUsageDetail(sessionID: "s1"); await s4.adoptModelCatalog(ModelCatalog(current: ModelSelection(provider: "deepseek", model: "deepseek-chat")), sessionID: "s1")
    #expect((await t4.balanceCalls, UsageCard(totals: UsageTotals(), context: nil, balance: s4.usageBalance, threshold: 5).balance == nil) == (["deepseek"], true))
    #if DEBUG
    let t5 = FakeUsageTransport(session: .success(.object([:])), balance: .success(amts(1_882.35, 48.52, 1_833.83))), s5 = await mk([ProtocolV1.usageCapability], t5)
    s5.usageRouteOverride = "deepseek"; await s5.adoptModelCatalog(ModelCatalog(current: ModelSelection(provider: "magpie", model: "deepseek-v4-flash")), sessionID: "s1"); await s5.loadUsageDetail(sessionID: "s1")
    #expect((await t5.balanceCalls, s5.usageBalance != nil) == (["deepseek"], true))
    #endif
    let s6 = await mk([ProtocolV1.usageCapability], FakeUsageTransport(session: .success(.object(["contextWindow": .int(64_000)])), balance: .failure(UsageBalanceRefusalCode.probeFailed)))
    await s6.loadUsageDetail(sessionID: "s1", provider: "deepseek"); #expect((s6.usageContext?.contextWindow, s6.usageBalance == nil) == (64_000, true))
    let t7 = FakeUsageTransport(session: .success(.object([:])), balance: .success(.object([:])), stats: .success(.object(["unsupported": .string(UsageStatsRefusalCode.noPlugin), "reason": .string("no")]))), s7 = await mk([ProtocolV1.usageStatsCapability], t7)
    await s7.loadUsageDetail(sessionID: "s1", provider: "deepseek")
    #expect((await t7.statsCalls, await t7.sessionCalls.isEmpty, s7.usageStats == nil) == ([30], true, true))
    let s8 = await mk([ProtocolV1.usageCapability, ProtocolV1.usageStatsCapability], FakeUsageTransport(session: .success(.object(["contextWindow": .int(64_000)])), balance: .success(amts(42.8, 50, 0)), stats: .failure(UsageStatsRefusalCode.probeFailed)))
    await s8.loadUsageDetail(sessionID: "s1", provider: "deepseek")
    #expect((s8.usageStats == nil, s8.usageContext?.contextWindow, s8.usageBalance != nil) == (true, 64_000, true))
    let s9 = await mk([ProtocolV1.usageCapability, ProtocolV1.usageStatsCapability], FakeUsageTransport(session: .success(.object([:])), balance: .success(.object([:])), stats: .success(.object(["unsupported": .string(UsageStatsRefusalCode.probeFailed), "reason": .string("to")]))))
    await s9.loadUsageDetail(sessionID: "s1", provider: "deepseek"); #expect(s9.usageStats == nil)
  }
}
private actor FakeUsageTransport: UsageTransport {
  enum Answer: Sendable { case success(JSONValue); case failure(String) }
  private let s: Answer, b: Answer, st: Answer
  private(set) var sessionCalls: [String] = [], balanceCalls: [String] = [], statsCalls: [Int?] = []
  init(session: Answer, balance: Answer, stats: Answer = .failure(ProtocolV1.Code.unknownMethod)) { s = session; b = balance; st = stats }
  func usageSession(sessionID: String) async throws -> JSONValue { sessionCalls.append(sessionID); return try resolve(s, ProtocolV1.Method.usageSession) }
  func usageBalance(provider: String) async throws -> JSONValue { balanceCalls.append(provider); return try resolve(b, ProtocolV1.Method.usageBalance) }
  func usageStats(days: Int?) async throws -> JSONValue { statsCalls.append(days); return try resolve(st, ProtocolV1.Method.usageStats) }
  private func resolve(_ a: Answer, _ m: String) throws -> JSONValue { switch a { case .success(let v): return v; case .failure(let c): throw BridgeRequestFailure.refused(.init(code: c, message: "\(m) refused")) } }
}
