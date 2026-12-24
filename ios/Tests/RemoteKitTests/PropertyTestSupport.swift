import Foundation
import Testing

struct SplitMix64: RandomNumberGenerator, Sendable {
  private var state: UInt64
  init(seed: UInt64) { self.state = seed }

  mutating func next() -> UInt64 {
    state &+= 0x9e37_79b9_7f4a_7c15
    var z = state
    z = (z ^ (z >> 30)) &* 0xbf58_476d_1ce4_e5b9
    z = (z ^ (z >> 27)) &* 0x94d0_49bb_1331_11eb
    return z ^ (z >> 31)
  }

  mutating func nextBool() -> Bool { (next() & 1) == 1 }
  mutating func nextInt(in range: ClosedRange<Int>) -> Int {
    let span = UInt64(bitPattern: Int64(range.upperBound) &- Int64(range.lowerBound))
    return span == UInt64.max ? Int(truncatingIfNeeded: next()) : range.lowerBound + Int(next() % (span &+ 1))
  }
  mutating func nextDouble(in range: ClosedRange<Double>) -> Double {
    range.lowerBound + (Double(next() >> 11) / Double(1 << 53)) * (range.upperBound - range.lowerBound)
  }
  mutating func pick<T>(_ items: [T]) -> T { items[nextInt(in: 0...(items.count - 1))] }
  mutating func nextASCII(length: ClosedRange<Int>, alphabet: [Character] = Self.alnum) -> String {
    String((0..<nextInt(in: length)).map { _ in pick(alphabet) })
  }
  mutating func nextUnicode(length: ClosedRange<Int>) -> String {
    (0..<nextInt(in: length)).map { _ in pick(Self.unicodePool) }.joined()
  }

  static let alnum: [Character] = Array("abcdefghijklmnopqrstuvwxyz0123456789-_")
  static let hex: [Character] = Array("0123456789abcdefABCDEF")
  static let unicodePool: [String] = [
    "a", "Z", "0", " ", "\t", "/", "(", ")", "（", "）", "\u{4e2d}", "\u{6587}",
    "e\u{0301}", "\u{1F468}\u{200D}\u{1F469}\u{200D}\u{1F467}\u{200D}\u{1F466}", "\u{1F40B}",
    "\r\n", "\n", "@", ":", "|", "~~~"
  ]
}

func shrinkInt(_ value: Int, toward target: Int = 0, failing: (Int) -> Bool) -> Int {
  var best = value
  if best == target || failing(target) { return target }
  var lo = target, hi = best
  while abs(hi - lo) > 1 {
    let mid = lo + (hi - lo) / 2
    if failing(mid) { hi = mid; best = mid } else { lo = mid }
  }
  return best
}

func shrinkArray<T>(_ items: [T], failing: ([T]) -> Bool) -> [T] {
  var best = items
  if best.isEmpty || failing([]) { return [] }
  var n = 2
  while best.count >= 2 {
    var reduced = false
    let chunk = max(1, (best.count + n - 1) / n)
    var i = 0
    while i < best.count {
      let end = min(best.count, i + chunk)
      var cand = best; cand.removeSubrange(i..<end)
      if !cand.isEmpty && failing(cand) { best = cand; n = max(2, n - 1); reduced = true; break }
      i = end
    }
    if !reduced { if n >= best.count { break }; n = min(best.count, n * 2) }
  }
  return best
}

func checkProperty<T>(
  _ name: String, seed: UInt64 = 0x5EED_C0DE_2026_01, iterations: Int = 80,
  generate: (inout SplitMix64) -> T, shrink: ((T, (T) -> Bool) -> T)? = nil,
  sourceLocation: SourceLocation = #_sourceLocation, predicate: (T) -> String?
) {
  var rng = SplitMix64(seed: seed)
  for trial in 0..<iterations {
    let sample = generate(&rng)
    if let reason = predicate(sample) {
      let minimal = shrink?(sample, { predicate($0) != nil }) ?? sample
      Issue.record(Comment(rawValue: "[\(name)] seed=0x\(String(seed, radix: 16)) trial=\(trial): \(predicate(minimal) ?? reason) | minimal=\(minimal)"), sourceLocation: sourceLocation)
      return
    }
  }
}

func checkAsyncProperty<T>(
  _ name: String, seed: UInt64 = 0x5EED_C0DE_2026_02, iterations: Int = 32,
  generate: (inout SplitMix64) -> T, shrink: ((T, @escaping (T) async -> Bool) async -> T)? = nil,
  sourceLocation: SourceLocation = #_sourceLocation, predicate: @escaping (T) async -> String?
) async {
  var rng = SplitMix64(seed: seed)
  for trial in 0..<iterations {
    let sample = generate(&rng)
    if let reason = await predicate(sample) {
      let minimal = await shrink?(sample, { await predicate($0) != nil }) ?? sample
      Issue.record(Comment(rawValue: "[\(name)] seed=0x\(String(seed, radix: 16)) trial=\(trial): \(await predicate(minimal) ?? reason) | minimal=\(minimal)"), sourceLocation: sourceLocation)
      return
    }
  }
}
