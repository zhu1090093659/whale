import Foundation
import Observation
import Testing
@testable import RemoteKit
@Observable
final class WatchedFacts {
  var sessions: [String] = []
  var questions: [String] = []
  var link = 0
  var selected: String?
  var turnRunning = false
}
@MainActor final class PassLoop {
  var watch = WatchBinding()
  var passes = 0
  var reconciling = false
  var pending: String?
  let facts: WatchedFacts
  var parkNext = false
  var release: CheckedContinuation<Void, Never>?
  init(_ facts: WatchedFacts) { self.facts = facts }
  func arm() {
    guard watch.needsArming(for: facts) else { return }
    watch.armed(facts)
    withObservationTracking {
      _ = facts.sessions
      _ = facts.questions
      _ = facts.link
      _ = facts.selected
      _ = facts.turnRunning
    } onChange: { [weak self] in
      Task { @MainActor in
        guard let self else { return }
        self.watch.release(self.facts)
        self.schedule("facts changed")
      }
    }
  }
  func schedule(_ reason: String) {
    pending = reason
    guard !reconciling else { return }
    reconciling = true
    Task { @MainActor in
      while let why = self.pending {
        self.pending = nil
        self.arm()
        await self.pass(why)
      }
      self.arm()
      self.reconciling = false
    }
  }
  func pass(_ reason: String) async {
    passes += 1
    guard parkNext else { return }
    parkNext = false
    await withCheckedContinuation { self.release = $0 }
  }
}
@Suite("watch loop") struct WatchLoopTests { @MainActor
  private func settle(_ times: Int = 40) async {
    for _ in 0..<times { await Task.yield() }
  }
  @Test("a change that lands while a pass is awaiting schedules another pass") @MainActor func changeDuringAPassIsNotLost() async {
    let facts = WatchedFacts()
    let loop = PassLoop(facts)
    loop.arm()
    loop.parkNext = true
    facts.sessions = ["a"]
    await settle()
    #expect(loop.passes == 1)
    let parked = await settleUntil { loop.release != nil }
    #expect(parked, "the pass never parked, so the window under test did not exist")
    facts.turnRunning = true
    await settle()
    loop.release?.resume()
    loop.release = nil
    await settle()
    #expect(loop.passes >= 2, "the change made during the pass was lost")
  }
  @MainActor
  private func settleUntil(_ condition: () -> Bool) async -> Bool {
    for _ in 0..<200 {
      if condition() { return true }
      await Task.yield()
    }
    return condition()
  }
}
