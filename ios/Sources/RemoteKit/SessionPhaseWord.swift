import Foundation

public enum SessionPhaseWord: String, CaseIterable, Hashable, Sendable {
  case running = "Running"
  case waitingForAnswer = "Waiting for your answer"
  case failed = "Stopped"
  case ended = "Turn finished"
  case unreachable = "Host unreachable"
  public var word: String { rawValue }
  public init(phase: SessionActivityState.Phase) {
    switch phase {
    case .running: self = .running
    case .waitingForAnswer: self = .waitingForAnswer
    case .failed: self = .failed
    case .ended: self = .ended
    case .unreachable: self = .unreachable
    }
  }
  public static let wireWords: [SessionPhaseWord] = [.running, .waitingForAnswer, .failed, .ended]
  public init?(drawn line: String) { self.init(rawValue: line) }
}

public typealias SessionPhaseLookup = @Sendable (SessionPhaseWord) -> String

public enum SessionPhaseWords {
  public static let english: SessionPhaseLookup = { $0.word }
}
