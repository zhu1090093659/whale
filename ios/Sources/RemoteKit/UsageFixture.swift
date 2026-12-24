#if DEBUG
import Foundation

public struct UsageFixture: UsageTransport {
  public enum Shape: String, Sendable {
    case full, nowindow, nobalance, legacy
  }
  public enum StatsShape: String, Sendable {
    case full, nostats
  }
  public let shape: Shape
  public let statsShape: StatsShape?
  public init(shape: Shape, statsShape: StatsShape? = nil) { self.shape = shape; self.statsShape = statsShape }
  public var declaresCapability: Bool { shape != .legacy }
  public var declaresStatsCapability: Bool { shape != .legacy && statsShape != nil }
  public static var armedShape: Shape? {
    UserDefaults.standard.string(forKey: "WhaleUsageFixture").flatMap(Shape.init(rawValue:))
  }
  public static var armedStatsShape: StatsShape? {
    UserDefaults.standard.string(forKey: "WhaleUsageStatsFixture")
      .flatMap(StatsShape.init(rawValue:))
  }
  public static func armedTransport(log: EventLog) -> UsageFixture? {
    guard let shape = armedShape else { return nil }
    let stats = armedStatsShape
    log.write(
      "AUTO", "usage fixture armed: shape=\(shape.rawValue) stats=\(stats?.rawValue ?? "none")")
    return UsageFixture(shape: shape, statsShape: stats)
  }
  public func usageStats(days: Int?) async throws -> JSONValue {
    guard shape != .legacy, let statsShape else { throw Self.refused("usage.stats") }
    switch statsShape {
    case .full: return Self.statsBox(days: days ?? 14)
    case .nostats:
      return .object([
        "unsupported": .string(UsageStatsRefusalCode.noPlugin), "reason": .string("this Mac mounts no dsh-usage plugin"),
      ])
    }
  }
  public func usageSession(sessionID: String) async throws -> JSONValue {
    if shape == .legacy { throw Self.refused("usage.session") }
    return Self.sessionBox(shape: shape)
  }
  public func usageBalance(provider: String) async throws -> JSONValue {
    if shape == .legacy { throw Self.refused("usage.balance") }
    if shape == .nobalance {
      return .object([
        "provider": .string(provider), "unsupported": .string(UsageBalanceRefusalCode.noCredential),
        "reason": .string("this Mac holds no DeepSeek credential"),
      ])
    }
    return .object([
      "provider": .string(provider), "currency": .string("CNY"), "total": .double(42.8), "toppedUp": .double(50),
      "granted": .double(0), "updatedAt": .int(Int(Date().timeIntervalSince1970 * 1000)),
    ])
  }
  public static func sessionBox(shape: Shape) -> JSONValue {
    let composition: JSONValue = .object([
      "system": .int(2_148), "tools": .int(6_872), "messages": .int(18_430), "estimated": .bool(true),
    ])
    switch shape {
    case .nowindow: return .object(["composition": composition])
    case .full, .nobalance: return .object(["contextWindow": .int(1_000_000), "composition": composition])
    case .legacy: return .object([:])
    }
  }
  public static func statsBox(days: Int) -> JSONValue {
    let count = min(60, max(1, days))
    let shape: [(input: Int, output: Int, cacheRead: Int, cacheWrite: Int, reasoning: Int)] = [
      (12_400, 1_180, 96_000, 0, 620), (31_800, 2_940, 248_000, 4_100, 1_450), (8_200, 760, 52_000, 0, 310),
      (0, 0, 0, 0, 0), (44_600, 3_820, 402_000, 12_000, 2_240), (19_300, 1_640, 128_000, 0, 880), (0, 0, 0, 0, 0),
      (27_100, 2_260, 214_000, 6_800, 1_120), (9_800, 910, 64_000, 0, 420), (52_300, 4_480, 486_000, 18_600, 2_760),
      (15_600, 1_320, 88_000, 0, 640), (22_400, 1_980, 176_000, 3_500, 940), (6_100, 520, 32_000, 0, 260),
      (34_900, 3_160, 296_000, 9_200, 1_680),
    ]
    let calendar = Calendar.current
    let today = calendar.startOfDay(for: Date())
    var rows: [JSONValue] = []
    var sum = (input: 0, output: 0, cacheRead: 0, cacheWrite: 0, reasoning: 0)
    for offset in 0..<count {
      let entry = shape[(offset - count + shape.count) % shape.count]
      guard let day = calendar.date(byAdding: .day, value: offset - count + 1, to: today) else { continue }
      rows.append(
        .object([
          "day": .string(dayString(day)), "input": .int(entry.input), "output": .int(entry.output),
          "cacheRead": .int(entry.cacheRead), "cacheWrite": .int(entry.cacheWrite), "reasoning": .int(entry.reasoning),
        ]))
      sum.input += entry.input
      sum.output += entry.output
      sum.cacheRead += entry.cacheRead
      sum.cacheWrite += entry.cacheWrite
      sum.reasoning += entry.reasoning
    }
    let last = shape[(count - 1) % shape.count]
    let observedSince = calendar.date(byAdding: .day, value: -11, to: today) ?? today
    return .object([
      "updatedAt": .int(Int(Date().timeIntervalSince1970 * 1000)), "today": .object([ "input": .int(last.input),
      "output": .int(last.output), "cacheRead": .int(last.cacheRead), "cacheWrite": .int(last.cacheWrite),
      "reasoning": .int(last.reasoning),
    ]),
      "month": .object([
        "input": .int(sum.input), "output": .int(sum.output), "cacheRead": .int(sum.cacheRead),
        "cacheWrite": .int(sum.cacheWrite), "reasoning": .int(sum.reasoning),
      ]),
      "days": .array(rows),
      "observedSpend": .object(["cny": .double(1.86), "since": .double(observedSince.timeIntervalSince1970 * 1000)]),
    ])
  }
  static func dayString(_ date: Date) -> String {
    let parts = Calendar.current.dateComponents([.year, .month, .day], from: date)
    return String(format: "%04d-%02d-%02d", parts.year ?? 0, parts.month ?? 0, parts.day ?? 0)
  }
  public static var armedReadings: [UsageUpdate]? {
    guard armedShape != nil else { return nil }
    let first = UsageUpdate(
      usage: TokenUsage(inputTokens: 4_200, outputTokens: 620, cacheReadTokens: 18_000),
      turn: 1,
      step: 1)
    let second = UsageUpdate(
      usage: TokenUsage(inputTokens: 1_100, outputTokens: 410, cacheReadTokens: 24_400),
      turn: 2,
      step: 2)
    return [first, second]
  }
  private static func refused(_ method: String) -> BridgeRequestFailure {
    .refused(
      BridgeFailure(
        code: ProtocolV1.Code.unknownMethod,
        message: "\(method): this bridge serves no usage.v1"))
  }
}

extension SessionStore {
  public func armUsageFixtureFromLaunch() {
    if let provider = UserDefaults.standard.string(forKey: "WhaleUsageProvider"), !provider.isEmpty {
      usageRouteOverride = provider
    }
    guard let shape = UsageFixture.armedShape else { return }
    usageFixtureDeclaresCapability = shape != .legacy
    usageStatsFixtureDeclaresCapability = shape != .legacy && UsageFixture.armedStatsShape != nil
  }
}
#endif
