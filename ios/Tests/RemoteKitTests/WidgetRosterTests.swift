import CoreGraphics
import Foundation
import Testing
@testable import RemoteKit
@Suite("widget roster, metrics, copy & faces") struct WidgetRosterTests {
  private func ws(_ id: String, name: String = "session", workspace: String? = nil, running: Bool = false) -> SharedSnapshot.Session { .init(id: id, name: name, workspaceShort: workspace, agentRunning: running, updatedAt: 0) }
  private func wq(_ id: String) -> SharedSnapshot.PendingQuestion { .init(key: "\(id)/call-1", sessionID: id, header: nil, questionCount: 1) }
  private func snap(_ sessions: [SharedSnapshot.Session], questions: [SharedSnapshot.PendingQuestion] = [], writtenAt: Double = 1_700_000_000_000) -> SharedSnapshot { .init(writtenAt: writtenAt, sessions: sessions, questions: questions, connection: .init(state: .live)) }
  private func counts(_ r: Int, _ w: Int) -> WidgetRoster.Counts {
    WidgetRoster.Counts((0..<r).map { WidgetRow(id: "r\($0)", name: "r\($0)", status: .running, url: URL(string: "whale://session/r\($0)")!) } + (0..<w).map { WidgetRow(id: "w\($0)", name: "w\($0)", status: .waiting, url: URL(string: "whale://session/w\($0)")!) })
  }
  @Test func rosterOrderingTopWorkspaceAndReader() async throws {
    let rows = WidgetRoster.rows(snap([ws("idle-1"), ws("run-1", running: true), ws("wait-1"), ws("idle-2"), ws("run-2", running: true)], questions: [wq("wait-1")]))
    #expect((rows.map(\.id), rows.map(\.status)) == (["run-1", "run-2", "wait-1", "idle-1", "idle-2"], [.running, .running, .waiting, .idle, .idle]))
    let both = WidgetRoster.rows(snap([ws("both", running: true)], questions: [wq("both")]))
    #expect((both.map(\.id), both.map(\.status)) == (["both"], [.running]))
    let okRows = WidgetRoster.rows(snap([ws("a b", running: true), ws("ok", running: true)])), c = WidgetRoster.Counts(okRows)
    #expect((okRows.map(\.id), c.running, c.waiting, c.isQuiet) == (["ok"], 1, 0, false))
    let four = WidgetRoster.rows(snap([ws("s1", running: true), ws("s2", running: true), ws("s3"), ws("s4")]))
    #expect((WidgetRoster.top(four, limit: 2).map(\.id), WidgetRoster.top(four, limit: 3).map(\.id), WidgetRoster.top(four, limit: 9).map(\.id), WidgetRoster.top(four, limit: 0).isEmpty, WidgetRoster.top(four, limit: -1).isEmpty) == (["s1", "s2"], ["s1", "s2", "s3"], ["s1", "s2", "s3", "s4"], true, true))
    let w1 = WidgetRoster.rows(snap([ws("s1", name: "Fix the login", workspace: "iphone_remote_use_dsh")])), w2 = WidgetRoster.rows(snap([ws("s1", name: "Fix the login")])), w3 = WidgetRoster.rows(snap([ws("s1", name: "Fix the login", workspace: "")]))
    #expect((w1 == w2, w3 == w2, w1.map(\.name), w1.map(\.status.word), w1[0].url) == (true, true, ["Fix the login"], ["idle"], ShortcutLink.session("s1")))
    #expect((WidgetRow.Status.running.word, WidgetRow.Status.waiting.word, WidgetRow.Status.idle.word) == ("running", "waiting", "idle"))
    let ready = WidgetSnapshotState.ready(snap([], writtenAt: 1_700_000_000_123))
    #expect((ready.writtenAt, WidgetSnapshotState.neverWritten.writtenAt, WidgetSnapshotState.unreadable.writtenAt, WidgetSnapshotState.outdated.writtenAt) == (Date(timeIntervalSince1970: 1_700_000_000.123), nil, nil, nil))
    #expect((WidgetSnapshotState.neverWritten.isFault, ready.isFault, WidgetSnapshotState.unreadable.isFault, WidgetSnapshotState.outdated.isFault) == (false, false, true, true))
    #expect(WidgetSnapshotReader.read(SharedSnapshotStore(groupID: "group.dev.dsh.Whale", container: { nil })) == .unreadable)
    try await withTempDir("whale-widget") { dir in
      let st = SharedSnapshotStore(directory: dir), file = dir.appendingPathComponent(SharedSnapshot.fileName)
      #expect(WidgetSnapshotReader.read(st) == .neverWritten)
      try Data("not a snapshot".utf8).write(to: file); #expect(WidgetSnapshotReader.read(st) == .unreadable)
      try Data(#"{"connection":{"state":"live"},"questions":[],"sessions":[],"version":2,"writtenAt":1700000000000}"#.utf8).write(to: file)
      #expect(WidgetSnapshotReader.read(st) == .outdated)
      let written = snap([ws("s1", name: "Fix it", running: true)])
      try st.write(written)
      let read = WidgetSnapshotReader.read(st)
      #expect((read, read.snapshot) == (.ready(written), written))
    }
  }
  @Test func metricsBudgetsAndLimits() throws {
    let m = WidgetRosterMetrics.self, lm = SessionActivityLockMetrics.self
    #expect((m.summary, m.name, m.status, m.summary > m.name && m.name > m.status, m.dotSpacing) == (lm.rowName, lm.brand, lm.count, true, lm.markSpacing))
    #expect((m.rowHeight, m.lineBox(15), m.lineBox(13), m.lineBox(11), m.lineBox(m.status) < m.rowHeight, m.dot < m.rowHeight) == (m.lineBox(m.name), 18, 16, 14, true, true))
    #expect((m.lineSpacing < m.rowSpacing, m.rowSpacing < m.footerSpacing, m.lineSpacing < m.headerSpacing) == (true, true, true))
    let content = try #require(m.contentHeight(for: .medium)), b2 = try #require(m.budget(2, for: .medium)), b4 = try #require(m.budget(4, for: .medium)), b5 = try #require(m.budget(5, for: .medium)), sb2 = try #require(m.budget(2, for: .small))
    #expect((content, m.contentHeight(for: .small), content > b2.footer + m.rowHeight) == (m.cardHeight - 2 * m.cardInset, content, true))
    #expect((b4.fits, b4.needed, b4.slack > 0, WidgetRoster.rowLimit(for: .medium), m.largestFittingRows(for: .medium)) == (true, 125, true, 4, 4))
    #expect((b5.fits, b5.rows > b5.content - b5.header - b5.footer) == (false, true))
    #expect((sb2.fits, sb2.needed, WidgetRoster.rowLimit(for: .small), m.largestFittingRows(for: .small), m.headerHeight(for: .small) > m.headerHeight(for: .medium)) == (true, 101, 2, 3, true))
    #expect((WidgetRoster.rowLimit(for: .lockRectangle), m.contentHeight(for: .lockRectangle) == nil, m.budget(2, for: .lockRectangle) == nil, m.largestFittingRows(for: .lockRectangle) == nil) == (2, true, true, true))
  }
  @Test func widgetCopyFormattingAndSources() throws {
    let now = Date(), s = snap([], writtenAt: now.addingTimeInterval(-200).timeIntervalSince1970 * 1000)
    let empties = [WidgetCopy.empty(.neverWritten), WidgetCopy.empty(.unreadable), WidgetCopy.empty(.outdated)]
    #expect((empties, Set(empties).count, WidgetCopy.empty(.ready(s))) == (["Open Whale once to fill this in.", "Whale can't read its snapshot. Open Whale to write a new one.", "Whale's snapshot came from a newer build. Open Whale to rewrite it."], 3, "No sessions yet."))
    #expect((WidgetCopy.asOf(now.addingTimeInterval(-30)), WidgetCopy.asOf(now.addingTimeInterval(-200)), WidgetCopy.asOf(now.addingTimeInterval(-7200)), WidgetCopy.asOf(now.addingTimeInterval(-(86_400 + 60)))) == ("As of 30 seconds ago", "As of 3 minutes ago", "As of 2 hours ago", "As of yesterday"))
    #expect((WidgetCopy.stamp(now.addingTimeInterval(-30)), WidgetCopy.stamp(now.addingTimeInterval(-200)), WidgetCopy.stamp(now.addingTimeInterval(-7200)), WidgetCopy.locale.identifier, WidgetCopy.spelled.locale.identifier, WidgetCopy.terse.locale.identifier) == ("30 sec. ago", "3 min. ago", "2 hr. ago", "en_US", "en_US", "en_US"))
    #expect((WidgetCopy.counts(counts(0, 0)), WidgetCopy.counts(counts(1, 0)), WidgetCopy.counts(counts(0, 1)), WidgetCopy.counts(counts(2, 1))) == ("Nothing running", "1 running", "1 waiting on you", "2 running · 1 waiting"))
    #expect((WidgetCopy.compactCounts(counts(2, 1)), WidgetCopy.compactCounts(counts(0, 3)), WidgetCopy.compactCounts(counts(12, 7)), WidgetCopy.compactCounts(counts(0, 0)), WidgetCopy.compactCounts(counts(1, 0)), WidgetCopy.compactCounts(counts(3, 0))) == ("1 waiting", "3 waiting", "7 waiting", "Nothing running", "1 running", "3 running"))
    for r in 0...13 { for w in 0...4 { #expect(WidgetCopy.counts(counts(r, w)).contains(WidgetCopy.compactCounts(counts(r, w)))) } }
    let copySrc = try remoteSource("Sources/RemoteKit/WidgetCopy.swift")
    let sig = try #require(copySrc.range(of: "func compactCounts(")), open = try #require(copySrc.range(of: "{", range: sig.upperBound..<copySrc.endIndex))
    var depth = 1, cur = open.upperBound, body = ""
    while cur < copySrc.endIndex { if copySrc[cur] == "{" { depth += 1 } else if copySrc[cur] == "}" { depth -= 1; if depth == 0 { body = String(copySrc[open.upperBound..<cur]); break } }; cur = copySrc.index(after: cur) }
    #expect((body.contains("runningClause("), body.contains("waitingClause("), !body.contains("\"")) == (true, true, true))
    let t200 = now.addingTimeInterval(-200)
    #expect((WidgetCopy.inline(counts(0, 0), writtenAt: t200), WidgetCopy.inline(counts(1, 0), writtenAt: t200), WidgetCopy.inline(counts(0, 1), writtenAt: t200), WidgetCopy.inline(counts(2, 1), writtenAt: t200)) == ("Nothing running · as of 3 min. ago", "1 running · as of 3 min. ago", "1 waiting · as of 3 min. ago", "2 running · 1 waiting · as of 3 min. ago"))
    #expect((WidgetCopy.spoken(.neverWritten, counts: counts(0, 0), now: now), WidgetCopy.spoken(.unreadable, counts: counts(0, 0), now: now), WidgetCopy.spoken(.outdated, counts: counts(0, 0), now: now)) == ("Whale. Open Whale once to fill this in.", "Whale. Whale can't read its snapshot. Open Whale to write a new one.", "Whale. Whale's snapshot came from a newer build. Open Whale to rewrite it."))
    #expect((WidgetCopy.spoken(.ready(s), counts: counts(2, 1), now: now), WidgetCopy.spoken(.ready(s), counts: counts(1, 1), now: now), WidgetCopy.spoken(.ready(s), counts: counts(0, 0), now: now)) == ("Whale. 2 sessions running, 1 waiting on you. As of 3 minutes ago.", "Whale. 1 session running, 1 waiting on you. As of 3 minutes ago.", "Whale. Nothing running and nothing waiting. As of 3 minutes ago."))
  }
  @Test func widgetRosterFaceSourceInvariants() throws {
    let src = try remoteSource("Widgets/WhaleRosterWidget.swift"), code = commentFree(src)
    let fonts = callArguments(".font(", in: src)
    #expect((fonts.count >= 6, fonts.allSatisfy { $0.hasPrefix(".system(size: WidgetRosterMetrics.") }) == (true, true))
    for gone in [".caption2", ".caption", ".system(.title", ".system(.headline", ".system(.body", "design: .rounded", "minimumScaleFactor", "limit: 4", "limit: 3", "limit: 2", "limit: 1", "WidgetRoster.rowLimit(for: family)", "workspaceShort", "row.title", "cwd", "Text(row.status.word)", "WhaleBadgeIcon(points: 1", "WhaleBadgeIcon(points: 2", "WidgetCopy.spoken(", "accessibilityElement(children: .ignore)"] { #expect(!code.contains(gone)) }
    let topCalls = callArguments("WidgetRoster.top(", in: src)
    #expect((topCalls.count, topCalls.first?.contains("limit: WidgetRoster.rowLimit(for: rosterFamily)") == true) == (1, true))
    for req in ["Text(row.name)", "WhaleCopy.status(row.status)", "isWide ? WhaleCopy.counts(counts)", ": WhaleCopy.compact(counts)", ".frame(width: WidgetRosterMetrics.dot, height: WidgetRosterMetrics.dot)", "Color.clear", "status == .running ?", "HStack(spacing: WidgetRosterMetrics.dotSpacing)", ".frame(height: WidgetRosterMetrics.rowHeight)", "VStack(alignment: .leading, spacing: WidgetRosterMetrics.rowSpacing)", ".padding(.bottom, WidgetRosterMetrics.headerSpacing)", "Spacer(minLength: WidgetRosterMetrics.footerSpacing)", "VStack(alignment: .leading, spacing: WidgetRosterMetrics.lineSpacing)", "HStack(spacing: SessionActivityLockMetrics.markSpacing)", "WhaleBadgeIcon(points: WidgetRosterMetrics.", "SessionActivityLockTint.brandRed", "SessionActivityLockTint.brandGreen", "SessionActivityLockTint.brandBlue", ".accessibilityElement(children: .contain)", "WhaleCopy.spoken(entry.state, counts: counts)", "Link(destination: row.url)"] { #expect(code.contains(req)) }
    #expect((code.components(separatedBy: "WhaleCopy.counts(counts)").count - 1, code.components(separatedBy: "WhaleCopy.compact(counts)").count - 1, WidgetRosterMetrics.rowHeight <= WidgetRosterMetrics.lineBox(WidgetRosterMetrics.name)) == (1, 1, true))
    for (needle, prefix) in [("WhaleCopy.counts(counts)", ".system(size: WidgetRosterMetrics.summary)"), ("Text(\"Whale\")", ".system(size: WidgetRosterMetrics.name, weight: .semibold)"), ("Text(row.name)", ".system(size: WidgetRosterMetrics.name, weight: .semibold)"), ("WhaleCopy.status(row.status)", ".system(size: WidgetRosterMetrics.status)"), ("WhaleCopy.asOf(writtenAt)", ".system(size: WidgetRosterMetrics.status)"), ("WhaleCopy.empty(entry.state)", ".system(size: WidgetRosterMetrics.name)")] {
      let r = try #require(code.range(of: needle))
      #expect(try #require(callArguments(".font(", in: String(code[r.upperBound...])).first).hasPrefix(prefix))
    }
  }
}
