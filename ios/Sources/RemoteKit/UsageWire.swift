import Foundation

// MARK: - The channel (§31)
public protocol UsageTransport: Sendable {
  func usageSession(sessionID: String) async throws -> JSONValue
  func usageBalance(provider: String) async throws -> JSONValue
  func usageStats(days: Int?) async throws -> JSONValue
}

extension BridgeClient: UsageTransport {
  public func usageSession(sessionID: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.usageSession, payload: UsageRequest.session(sessionID))
  }
  public func usageBalance(provider: String) async throws -> JSONValue {
    try await request(ProtocolV1.Method.usageBalance, payload: UsageRequest.balance(provider: provider))
  }
  public func usageStats(days: Int?) async throws -> JSONValue {
    try await request(ProtocolV1.Method.usageStats, payload: UsageRequest.stats(days: days))
  }
}

public enum UsageRequest {
  public static func session(_ sessionID: String) -> JSONValue { .object(["sessionId": .string(sessionID)]) }
  public static func balance(provider: String) -> JSONValue { .object(["provider": .string(provider)]) }
  public static func stats(days: Int? = nil) -> JSONValue {
    days.map { .object(["days": .int(min(60, max(1, $0)))]) } ?? .object([:])
  }
}

// MARK: - Window composition (§31.2)
public struct UsageComposition: Sendable, Equatable {
  public let system, tools, messages: Int
  public let estimated: Bool
  public init(system: Int, tools: Int, messages: Int, estimated: Bool = true) {
    self.system = system; self.tools = tools; self.messages = messages; self.estimated = estimated
  }
  public var total: Int { system + tools + messages }
  public static func parse(_ p: JSONValue) -> UsageComposition? {
    guard let s = p.int("system"), let t = p.int("tools"), let m = p.int("messages"),
          s >= 0, t >= 0, m >= 0, p.bool("estimated") == true else { return nil }
    return UsageComposition(system: s, tools: t, messages: m, estimated: true)
  }
}

public struct UsageContext: Sendable, Equatable {
  public let contextWindow, modelContextWindow: Int?
  public let composition: UsageComposition?
  public init(contextWindow: Int? = nil, modelContextWindow: Int? = nil, composition: UsageComposition? = nil) {
    self.contextWindow = contextWindow; self.modelContextWindow = modelContextWindow; self.composition = composition
  }
  public var isEmpty: Bool { contextWindow == nil && modelContextWindow == nil && composition == nil }
  public static func parse(_ p: JSONValue) -> UsageContext {
    UsageContext(
      contextWindow: p.int("contextWindow").flatMap { $0 > 0 ? $0 : nil },
      modelContextWindow: p.int("modelContextWindow").flatMap { $0 > 0 ? $0 : nil },
      composition: p["composition"].flatMap(UsageComposition.parse))
  }
}

// MARK: - Balance (§31.3)
public enum UsageBalanceRefusalCode {
  public static let noCredential = "no-credential"
  public static let notDeepSeekRoute = "not-deepseek-route"
  public static let probeFailed = "probe-failed"
}

public struct UsageBalanceRefusal: Sendable, Equatable {
  public let provider, code: String
  public let reason: String?
  public init(provider: String, code: String, reason: String? = nil) {
    self.provider = provider; self.code = code; self.reason = reason
  }
  public var isKnownCode: Bool {
    code == UsageBalanceRefusalCode.noCredential || code == UsageBalanceRefusalCode.notDeepSeekRoute || code == UsageBalanceRefusalCode.probeFailed
  }
}

public struct UsageBalanceAmounts: Sendable, Equatable {
  public let provider, currency: String
  public let total, toppedUp, granted: Double
  public init(provider: String, currency: String, total: Double, toppedUp: Double, granted: Double) {
    self.provider = provider; self.currency = currency; self.total = total; self.toppedUp = toppedUp; self.granted = granted
  }
  public static func parse(_ p: JSONValue) -> UsageBalanceAmounts? {
    guard let provider = p.nonEmpty("provider"), let currency = p.nonEmpty("currency"),
          let total = p.double("total"), let toppedUp = p.double("toppedUp"), let granted = p.double("granted")
    else { return nil }
    return UsageBalanceAmounts(provider: provider, currency: currency, total: total, toppedUp: toppedUp, granted: granted)
  }
}

public enum UsageBalance: Sendable, Equatable {
  case amounts(UsageBalanceAmounts)
  case unsupported(UsageBalanceRefusal)
  public static func parse(_ p: JSONValue) -> UsageBalance? {
    if let code = p.string("unsupported") {
      return .unsupported(UsageBalanceRefusal(provider: p.string("provider") ?? "", code: code, reason: p.string("reason")))
    }
    return UsageBalanceAmounts.parse(p).map(Self.amounts)
  }
}

// MARK: - Spending ledger (§33)
public enum UsageStatsRefusalCode {
  public static let noPlugin = "no-usage-plugin"
  public static let probeFailed = "probe-failed"
}

public struct UsageStatsRefusal: Sendable, Equatable {
  public let code: String
  public let reason: String?
  public init(code: String, reason: String? = nil) { self.code = code; self.reason = reason }
  public var isKnownCode: Bool { code == UsageStatsRefusalCode.noPlugin || code == UsageStatsRefusalCode.probeFailed }
}

public struct UsageStats: Sendable, Equatable {
  public struct Buckets: Sendable, Equatable {
    public let input, output, cacheRead, cacheWrite, reasoning: Int
    public init(input: Int, output: Int, cacheRead: Int, cacheWrite: Int, reasoning: Int) {
      self.input = input; self.output = output; self.cacheRead = cacheRead; self.cacheWrite = cacheWrite; self.reasoning = reasoning
    }
    public var total: Int { input + output + cacheRead + cacheWrite + reasoning }
    public static func parse(_ p: JSONValue) -> Buckets? {
      guard let i = p.int("input"), let o = p.int("output"), let cr = p.int("cacheRead"),
            let cw = p.int("cacheWrite"), let r = p.int("reasoning"),
            i >= 0, o >= 0, cr >= 0, cw >= 0, r >= 0 else { return nil }
      return Buckets(input: i, output: o, cacheRead: cr, cacheWrite: cw, reasoning: r)
    }
  }
  public struct Day: Sendable, Equatable {
    public let day: String
    public let buckets: Buckets
    public init(day: String, buckets: Buckets) { self.day = day; self.buckets = buckets }
    public static func parse(_ p: JSONValue) -> Day? {
      guard let day = p.nonEmpty("day"), let buckets = Buckets.parse(p) else { return nil }
      return Day(day: day, buckets: buckets)
    }
  }
  public struct ObservedSpend: Sendable, Equatable {
    public let cny: Double
    public let since: Date
    public init(cny: Double, since: Date) { self.cny = cny; self.since = since }
    public static func parse(_ p: JSONValue) -> ObservedSpend? {
      guard let cny = p.double("cny"), cny >= 0, let since = p.double("since") else { return nil }
      return ObservedSpend(cny: cny, since: instant(fromEpoch: since))
    }
    static func instant(fromEpoch value: Double) -> Date {
      Date(timeIntervalSince1970: value > 1e12 ? value / 1000 : value)
    }
  }
  public let updatedAt: Int?
  public let today, month: Buckets
  public let days: [Day]
  public let observedSpend: ObservedSpend?
  public init(updatedAt: Int? = nil, today: Buckets, month: Buckets, days: [Day], observedSpend: ObservedSpend? = nil) {
    self.updatedAt = updatedAt; self.today = today; self.month = month; self.days = days; self.observedSpend = observedSpend
  }
  public static func parse(_ p: JSONValue) -> UsageStats? {
    guard let today = Buckets.parse(p["today"] ?? .null), let month = Buckets.parse(p["month"] ?? .null),
          let rows = p["days"]?.arrayValue else { return nil }
    let days = rows.compactMap(Day.parse)
    guard days.count == rows.count else { return nil }
    return UsageStats(updatedAt: p.int("updatedAt"), today: today, month: month, days: days, observedSpend: p["observedSpend"].flatMap(ObservedSpend.parse))
  }
}

public enum UsageStatsAnswer: Sendable, Equatable {
  case stats(UsageStats)
  case unsupported(UsageStatsRefusal)
  public static func parse(_ p: JSONValue) -> UsageStatsAnswer? {
    if let code = p.string("unsupported") { return .unsupported(UsageStatsRefusal(code: code, reason: p.string("reason"))) }
    return UsageStats.parse(p).map(Self.stats)
  }
}

// MARK: - The card itself
public struct UsageCard: Sendable, Equatable {
  public struct Context: Sendable, Equatable {
    public let usedTokens: Int
    public let window, modelWindow: Int?
    public let composition: UsageComposition?
    public init(usedTokens: Int, window: Int? = nil, modelWindow: Int? = nil, composition: UsageComposition? = nil) {
      self.usedTokens = usedTokens; self.window = window; self.modelWindow = modelWindow; self.composition = composition
    }
    public var headline: String { "\(WireSize.tokens(usedTokens)) tokens" }
    public var denominator: Int? { window ?? modelWindow }
    public var windowIsDeclared: Bool { window == nil && modelWindow != nil }
    public var fraction: Double? {
      guard let denominator, denominator > 0 else { return nil }
      return min(1, max(0, Double(usedTokens) / Double(denominator)))
    }
    public var percentText: String? {
      guard let fraction, let denominator else { return nil }
      let share = "\(Int((fraction * 100).rounded()))% of \(WireSize.tokens(denominator))"
      return windowIsDeclared ? share + " (model)" : share
    }
    public var compositionText: String? {
      guard let c = composition else { return nil }
      var parts = ["System \(WireSize.tokens(c.system))", "Tools \(WireSize.tokens(c.tools))", "Messages \(WireSize.tokens(c.messages))"]
      if c.estimated { parts.append("estimated") }
      return parts.joined(separator: " · ")
    }
  }
  public struct Conversation: Sendable, Equatable {
    public let input, output: Int?
    public let cacheHit: Double?
    public let turns: Int
    public init(input: Int? = nil, output: Int? = nil, cacheHit: Double? = nil, turns: Int = 0) {
      self.input = input; self.output = output; self.cacheHit = cacheHit; self.turns = turns
    }
    public var isEmpty: Bool { input == nil && output == nil && cacheHit == nil }
    public var inputText: String? { input.map(WireSize.tokens) }
    public var outputText: String? { output.map(WireSize.tokens) }
    public var cacheHitText: String? { cacheHit.map { "\(Int(($0 * 100).rounded()))%" } }
    public var footnote: String? {
      var parts: [String] = []
      if turns > 0 { parts.append(turns == 1 ? "1 turn" : "\(turns) turns") }
      if input != nil { parts.append("input includes cache hits") }
      return parts.isEmpty ? nil : parts.joined(separator: " · ")
    }
  }
  public struct Balance: Sendable, Equatable {
    public let currency: String
    public let total, toppedUp, granted, threshold: Double
    public init(currency: String, total: Double, toppedUp: Double, granted: Double, threshold: Double) {
      self.currency = currency; self.total = total; self.toppedUp = toppedUp; self.granted = granted; self.threshold = threshold
    }
    public var isLow: Bool { total < threshold }
    public var totalText: String { Self.amount(total, currency: currency) }
    public var toppedUpText: String { Self.amount(toppedUp, currency: currency) }
    public var grantedText: String { Self.amount(granted, currency: currency) }
    public static func amount(_ value: Double, currency: String) -> String {
      let symbol = currency == "CNY" ? "¥" : (currency == "USD" ? "$" : "\(currency) ")
      return symbol + String(format: "%.2f", value)
    }
  }
  public struct Trend: Sendable, Equatable {
    public let today, month: UsageStats.Buckets
    public let days: [UsageStats.Day]
    public let observedSpend: UsageStats.ObservedSpend?
    public init(today: UsageStats.Buckets, month: UsageStats.Buckets, days: [UsageStats.Day], observedSpend: UsageStats.ObservedSpend? = nil) {
      self.today = today; self.month = month; self.days = days; self.observedSpend = observedSpend
    }
    public static func line(_ b: UsageStats.Buckets) -> String {
      ["Input \(WireSize.tokens(b.input))", "Output \(WireSize.tokens(b.output))",
       "Cache read \(WireSize.tokens(b.cacheRead))", "Cache write \(WireSize.tokens(b.cacheWrite))",
       "Reasoning \(WireSize.tokens(b.reasoning))"].joined(separator: " · ")
    }
    public var todayText: String { Self.line(today) }
    public var monthText: String { Self.line(month) }
    public var caption: String? { days.isEmpty ? nil : (days.count == 1 ? "Last 1 day" : "Last \(days.count) days") }
    public var spendText: String? {
      observedSpend.map { "Observed spend \(UsageCard.Balance.amount($0.cny, currency: "CNY")) · since \(Self.dayStamp($0.since))" }
    }
    static func dayStamp(_ date: Date, calendar: Calendar = .current) -> String {
      let p = calendar.dateComponents([.year, .month, .day], from: date)
      return String(format: "%04d-%02d-%02d", p.year ?? 0, p.month ?? 0, p.day ?? 0)
    }
  }
  public let context: Context?
  public let conversation: Conversation?
  public let balance: Balance?
  public let trend: Trend?
  public init(totals: UsageTotals, context: UsageContext?, balance: UsageBalance?, threshold: Double, stats: UsageStats? = nil) {
    self.context = totals.contextTokens.map {
      Context(usedTokens: $0, window: context?.contextWindow, modelWindow: context?.modelContextWindow, composition: context?.composition)
    }
    let conv = Conversation(input: totals.promptTokens, output: totals.outputTokens, cacheHit: totals.cacheShare, turns: totals.turnCount)
    self.conversation = conv.isEmpty ? nil : conv
    if case .amounts(let a)? = balance {
      self.balance = Balance(currency: a.currency, total: a.total, toppedUp: a.toppedUp, granted: a.granted, threshold: threshold)
    } else { self.balance = nil }
    self.trend = stats.map { Trend(today: $0.today, month: $0.month, days: $0.days, observedSpend: $0.observedSpend) }
  }
  public var isEmpty: Bool { context == nil && conversation == nil && balance == nil && trend == nil }
}

// MARK: - Reminder threshold (§31.3)
public enum UsageReminderThreshold {
  public static let fallback: Double = 5
  public static let choices: [Double] = [1, 5, 10, 50]
  public static let key = "WhaleUsageLowBalanceThreshold"
  public static func load(from defaults: UserDefaults = .standard) -> Double {
    guard let stored = defaults.object(forKey: key) as? Double, stored >= 0 else { return fallback }
    return stored
  }
  public static func save(_ value: Double, to defaults: UserDefaults = .standard) { defaults.set(max(0, value), forKey: key) }
  public static func label(_ value: Double) -> String { "¥\(Int(value.rounded()))" }
}
