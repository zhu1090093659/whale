import Foundation

public enum SessionHome {
  public enum Answer: Equatable, Sendable {
    case holds, absent, unreachable
  }
  public enum Verdict: Equatable, Sendable {
    case there(hostID: String)
    case nowhere
    case unknown(unreachable: [String])
  }
  public static func resolve(
    in others: [String],
    probe: @escaping @Sendable (String) async -> Answer
  ) async -> Verdict {
    guard !others.isEmpty else { return .nowhere }
    return await withTaskGroup(of: (index: Int, answer: Answer).self) { group in
      for (index, hostID) in others.enumerated() {
        group.addTask { (index: index, answer: await probe(hostID)) }
      }
      var silent: [(index: Int, hostID: String)] = []
      while let answered = await group.next() {
        switch answered.answer {
        case .holds:
          group.cancelAll()
          return .there(hostID: others[answered.index])
        case .absent: continue
        case .unreachable: silent.append((index: answered.index, hostID: others[answered.index]))
        }
      }
      guard !silent.isEmpty else { return .nowhere }
      return .unknown(unreachable: silent.sorted { $0.index < $1.index }.map(\.hostID))
    }
  }
}
