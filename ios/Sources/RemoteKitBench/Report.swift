import Foundation
import RemoteKit

/// The printed shape of the lane: a header that states the conditions, then one
/// block per path with both scales and every raw sample.
enum Report {
  static func header() -> String {
    var lines: [String] = []
    lines.append(rule("="))
    lines.append("RemoteKit 性能基准 lane —— 只出诊断数字：不设阈值，不做门禁判断")
    lines.append(rule("="))
    lines.append(pair("binary", CommandLine.arguments.first ?? "?"))
    lines.append(pair("build", optimized ? "release（-O，断言关闭）" : "从未优化产物运行 —— 这些数字不算数"))
    lines.append(pair("swift", ProcessInfo.processInfo.environment["BENCH_SWIFT_VERSION"] ?? "（未由 make 传入）"))
    lines.append(pair("cpu", "\(Self.cpuBrand()) × \(ProcessInfo.processInfo.processorCount) 核"))
    lines.append(pair("memory", "\(ProcessInfo.processInfo.physicalMemory / 1_073_741_824) GiB"))
    lines.append(pair("os", ProcessInfo.processInfo.operatingSystemVersionString))
    lines.append(pair("进程", "单一进程一次运行：全部场景跑在同一个进程里，不是每样本独立进程"))
    lines.append(pair("冷/热", "每个（场景 × 规模）先跑 \(Bench.warmup) 次不计数的 warm-up，随后 \(Bench.iterations) 次计时；样本按运行顺序给出"))
    lines.append(pair("fixture", "构造在计时区间之外（prepare() 在启动时钟之前完成），不计入任何样本"))
    lines.append(pair("输入", "全部由 Remote/Sources/RemoteKitBench/Fixtures.swift 里的常量与下标生成，不读磁盘/网络/会话库"))
    lines.append("")
    return lines.joined(separator: "\n")
  }

  static func render(_ path: PathReport) -> String {
    var lines: [String] = []
    lines.append(rule("─"))
    lines.append(path.title)
    lines.append(pair("用户操作", path.userAction))
    lines.append(pair("工作量", path.workload))
    lines.append(pair("计时区间", path.timedRegion))
    lines.append(pair("排除了什么", path.excluded))
    lines.append(rule("─"))
    for scale in Scales.all {
      let rows = path.series.filter { $0.scale == scale.id }
      guard !rows.isEmpty else { continue }
      lines.append("  [\(scale.id) · entries/rows = \(thousands(scale.entries))]")
      for series in rows {
        lines.append(renderSeries(series))
      }
      lines.append("")
    }
    if !path.auxiliary.isEmpty {
      lines.append("  [附加测量 · 与规模无关]")
      for series in path.auxiliary {
        lines.append(renderSeries(series))
      }
      lines.append("")
    }
    if !path.diagnostics.isEmpty {
      lines.append("  诊断（同一份 fixture 上的观察，不在计时区间内）：")
      for line in path.diagnostics {
        lines.append("    · \(line)")
      }
      lines.append("")
    }
    return lines.joined(separator: "\n")
  }

  static func footer() -> String {
    [
      rule("="),
      "结论口径：每条路径的中位数是可比较的，样本本身是波动的证据；本轮不设阈值、不做门禁判断。",
      rule("="),
    ].joined(separator: "\n")
  }

  // MARK: - Pieces

  private static func renderSeries(_ series: Series) -> String {
    let samples = series.samples.map { String(format: "%.4f", $0) }.joined(separator: " ")
    var lines = [
      "    \(pad(series.scenario, 24)) n=\(series.samples.count)  中位数 \(String(format: "%.4f", series.median)) ms"
        + "   min \(String(format: "%.4f", series.minimum))  max \(String(format: "%.4f", series.maximum))",
      "      samples(ms, 运行顺序) ▸ \(samples)",
    ]
    if !series.notes.isEmpty {
      lines.append("      · \(series.notes.joined(separator: "   · "))")
    }
    return lines.joined(separator: "\n")
  }

  private static func rule(_ character: Character) -> String {
    String(repeating: character, count: 96)
  }

  private static func pair(_ key: String, _ value: String) -> String {
    "  \(pad(key, 12)): \(value)"
  }

  private static func pad(_ text: String, _ width: Int) -> String {
    // Width is a display hint, not a grid: CJK labels are two columns wide, so
    // this pads by character count and the columns are approximate on purpose.
    text.count >= width ? text : text + String(repeating: " ", count: width - text.count)
  }

  private static func thousands(_ value: Int) -> String {
    let formatter = NumberFormatter()
    formatter.numberStyle = .decimal
    formatter.groupingSeparator = ","
    return formatter.string(from: NSNumber(value: value)) ?? "\(value)"
  }

  /// Whether this binary is an optimized build. `swift run -c release` clears
  /// the debug assertion configuration, and a debug run is called out in the
  /// header instead of silently producing numbers nobody should quote.
  private static var optimized: Bool {
    !_isDebugAssertConfiguration()
  }

  private static func cpuBrand() -> String {
    var size = 0
    guard sysctlbyname("machdep.cpu.brand_string", nil, &size, nil, 0) == 0, size > 0 else {
      return "unknown"
    }
    var buffer = [CChar](repeating: 0, count: size)
    guard sysctlbyname("machdep.cpu.brand_string", &buffer, &size, nil, 0) == 0 else {
      return "unknown"
    }
    return String(decoding: buffer.prefix { $0 != 0 }.map { UInt8(bitPattern: $0) }, as: UTF8.self)
  }
}
