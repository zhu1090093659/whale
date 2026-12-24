import Foundation

public enum ShortcutAction: String, CaseIterable, Sendable {
  case running, openSession, sendMessage, stopSession, createSession, answerQuestion, resolveApproval
}

public enum ShortcutTier: String, Sendable {
  case readOnly, write
}

public enum ShortcutTiers {
  public static let table: [ShortcutAction: ShortcutTier] = [
    .running: .readOnly, .openSession: .readOnly, .sendMessage: .write, .stopSession: .write, .createSession: .write,
    .answerQuestion: .write, .resolveApproval: .write,
  ]
  public static func tier(of action: ShortcutAction) -> ShortcutTier { table[action] ?? .write }
}

public enum ActionReceipt: Equatable, Sendable {
  public enum Completion: Equatable, Sendable {
    case confirmed, nothingToDo
  }
  public enum Doubt: Equatable, Sendable {
    case stillRunning, unreadable
  }
  case notSent(ShortcutFailure)
  case unknown(Doubt)
  case completed(Completion)
  public var isCompleted: Bool {
    if case .completed = self { return true }
    return false
  }
  public func stopSentence(name: String) -> String {
    switch self {
    case .notSent(let failure): return "没有发出停止：" + failure.sentence
    case .unknown(.stillRunning): return "停止没有生效：" + name + " 仍在运行。"
    case .unknown(.unreadable): return "停止已发出，但读不回结果，不确定 " + name + " 是否停下；没有重发。"
    case .completed(.confirmed): return "已停止 " + name + " 的运行。"
    case .completed(.nothingToDo): return name + " 本来就没在运行，什么都没做。"
    }
  }
}

public struct StopVerifier: Sendable {
  public let settle: Duration
  public init(settle: Duration = .milliseconds(800)) { self.settle = settle }
  public func stop(
    interrupt: @Sendable () async throws -> Void,
    readRunning: @Sendable () async throws -> Bool?,
    sleep: @Sendable (Duration) async -> Void = { try? await Task.sleep(for: $0) }
  ) async -> ActionReceipt {
    if let before = try? await readRunning(), before == false { return .completed(.nothingToDo) }
    do { try await interrupt() } catch let failure as ShortcutFailure {
      if case .timedOut = failure { return await readBack(readRunning, sleep) }
      return .notSent(failure)
    } catch { return .notSent(.refused(report: error.localizedDescription)) }
    return await readBack(readRunning, sleep)
  }
  private func readBack(
    _ readRunning: @Sendable () async throws -> Bool?,
    _ sleep: @Sendable (Duration) async -> Void
  ) async -> ActionReceipt {
    await sleep(settle)
    guard let after = try? await readRunning() else { return .unknown(.unreadable) }
    return after ? .unknown(.stillRunning) : .completed(.confirmed)
  }
}
