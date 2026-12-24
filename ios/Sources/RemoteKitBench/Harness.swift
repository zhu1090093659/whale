import Dispatch
import Foundation

/// The knobs the whole lane shares.
enum Bench {
  /// Timed iterations per (scenario × scale). The task asks for at least five
  /// raw samples; seven leaves a median that is not just the middle of five.
  static let iterations = 7
  /// Untimed iterations before the samples, one per (scenario × scale).
  static let warmup = 1
  /// Increment events fed into the streaming path per iteration.
  static let streamEvents = 500
}

/// One workload size. The two numbers are the ones the operator confirmed:
/// a typical session, and the tail of a long-running one.
struct Scale {
  let id: String
  let entries: Int
}

enum Scales {
  static let all = [
    Scale(id: "typical", entries: 1_000),
    Scale(id: "tail", entries: 20_000),
  ]
}

/// One scenario at one scale: the raw samples plus the aggregate this lane reports.
struct Series {
  /// Scenario name inside its path, e.g. `render`.
  let scenario: String
  /// Which scale the workload was built at, e.g. `typical`.
  let scale: String
  /// One value per timed iteration, in run order, in milliseconds.
  let samples: [Double]
  /// What the last iteration observed besides its duration.
  let notes: [String]

  var median: Double { Stats.median(samples) }
  var minimum: Double { samples.min() ?? .nan }
  var maximum: Double { samples.max() ?? .nan }

  /// The median divided by `workload`, for lanes that report a per-unit cost.
  func per(_ workload: Int) -> Double { workload > 0 ? median / Double(workload) : .nan }
}

enum Stats {
  static func median(_ values: [Double]) -> Double {
    guard !values.isEmpty else { return .nan }
    let sorted = values.sorted()
    let middle = sorted.count / 2
    if sorted.count % 2 == 1 { return sorted[middle] }
    return (sorted[middle - 1] + sorted[middle]) / 2
  }
}

/// Times `exercise` over `iterations` iterations.
///
/// `prepare` runs once per iteration and **outside** the timed region, so
/// fixture construction is never inside a sample: an iteration measures only
/// what `exercise` does to a state it was just handed. One untimed warm-up
/// iteration runs first, so the first printed sample is already warm for the
/// allocator and for the generic-specialisation caches.
///
/// The clock is `DispatchTime.uptimeNanoseconds` — monotonic, and immune to wall
/// clock adjustments during the run.
func measure<State>(
  iterations: Int = Bench.iterations,
  warmup: Int = Bench.warmup,
  prepare: () -> State,
  exercise: (inout State) -> Void
) -> (samples: [Double], last: State) {
  for _ in 0..<warmup {
    var state = prepare()
    exercise(&state)
  }
  var samples: [Double] = []
  samples.reserveCapacity(iterations)
  var last = prepare()
  for _ in 0..<iterations {
    var state = prepare()
    let start = DispatchTime.now().uptimeNanoseconds
    exercise(&state)
    let end = DispatchTime.now().uptimeNanoseconds
    samples.append(Double(end &- start) / 1_000_000)
    last = state
  }
  return (samples, last)
}
