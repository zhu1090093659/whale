import Foundation
import Testing
@testable import RemoteKit
@Suite("Stale empty baseline") struct StaleEmptyBaselineTests {
  private func row(_ text: String, seq: Int?) -> TranscriptItem {
    var item = TranscriptItem(kind: .user, text: text)
    item.seq = seq
    return item
  }
  private func land(baseline: [TranscriptItem], baselineSeq: Int, cached: [TranscriptItem], localSeq: Int) -> CachedPrefix.Landing { CachedPrefix.landing(baseline: baseline, baselineSeq: baselineSeq, cached: cached, localSeq: localSeq) }
  @Test("a stale empty baseline keeps the rows this phone already holds") func staleEmptyBaselineKeepsLocalRows() {
    let cached = [row("a", seq: 400), row("b", seq: 467)]
    let landing = land(baseline: [], baselineSeq: 3, cached: cached, localSeq: 467)
    #expect(landing.rows.map(\.text) == ["a", "b"])
    #expect(landing.seq == 467)
    #expect(landing.keptOverEmptyBaseline)
  }
  @Test("an empty baseline over an empty cache stays empty") func emptyBaselineOverEmptyCache() {
    let landing = land(baseline: [], baselineSeq: 3, cached: [], localSeq: 3)
    #expect(landing.rows.isEmpty)
    #expect(landing.seq == 3)
    #expect(!landing.keptOverEmptyBaseline)
  }
  @Test("an empty baseline at or past the local watermark is the host's word") func emptyBaselineNotBehindLocal() {
    let cached = [row("a", seq: 400), row("b", seq: 467)]
    let equal = land(baseline: [], baselineSeq: 467, cached: cached, localSeq: 467)
    #expect(equal.rows.isEmpty)
    #expect(equal.seq == 467)
    #expect(!equal.keptOverEmptyBaseline)
    let ahead = land(baseline: [], baselineSeq: 468, cached: cached, localSeq: 467)
    #expect(ahead.rows.isEmpty)
    #expect(!ahead.keptOverEmptyBaseline)
  }
  @Test("a baseline with rows lands exactly as it did before") func baselineWithRowsIsUnchanged() {
    let cached = [row("a", seq: 1), row("b", seq: 2), row("c", seq: 10)]
    let baseline = [row("x", seq: 10), row("y", seq: 11)]
    let landing = land(baseline: baseline, baselineSeq: 11, cached: cached, localSeq: 467)
    #expect(landing.rows.map(\.text) == ["a", "b", "x", "y"])
    #expect(landing.prefix.map(\.text) == ["a", "b"])
    #expect(landing.seq == 11)
    #expect(!landing.keptOverEmptyBaseline)
  }
}
