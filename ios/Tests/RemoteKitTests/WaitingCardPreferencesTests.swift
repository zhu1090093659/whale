import Foundation
import Testing
@testable import RemoteKit

@Suite("waiting card preferences") struct WaitingCardPreferencesTests {
  private func suite(_ tag: String) -> String { "dev.dsh.Whale.\(tag).tests." + UUID().uuidString }

  @Test("defaults, unreadable blobs, and legacy empty dicts resolve to .onArrival", arguments: [nil, Data("not json".utf8), Data("{}".utf8)] as [Data?])
  func fallbackDefaults(raw: Data?) {
    #expect(WaitingCardPreferences.standard.opening == .onArrival)
    #expect(WaitingCardPreferences().opening == .onArrival)
    let s = suite("wc-fb")
    if let raw { UserDefaults(suiteName: s)?.set(raw, forKey: WaitingCardPreferencesStore.defaultsKey) }
    #expect(WaitingCardPreferencesStore(suiteName: s).read() == .standard)
  }

  @Test("persistence, JSON roundtrip, and update write-through", arguments: WaitingCardPreferences.Opening.allCases)
  func persistenceAndRoundtrip(opening: WaitingCardPreferences.Opening) throws {
    let data = try JSONEncoder().encode(WaitingCardPreferences(opening: opening))
    #expect(try JSONDecoder().decode(WaitingCardPreferences.self, from: data).opening == opening)
    let s = suite("wc-rw")
    let store = WaitingCardPreferencesStore(suiteName: s)
    store.write(WaitingCardPreferences(opening: opening))
    #expect(WaitingCardPreferencesStore(suiteName: s).read().opening == opening)
    let after = store.update { $0.opening = .onDemand }
    #expect(after.opening == .onDemand && store.read().opening == .onDemand)
  }
}

@Suite("waiting card opening") struct WaitingCardOpenerTests {
  @Test("approval opens once before questions, next decision opens, and strip-only remembers nothing")
  func openingOrderAndMode() {
    var opener = WaitingCardOpener()
    #expect(opener.arrival(approval: nil, questions: [], opening: .onArrival) == nil)
    #expect(opener.arrival(approval: "ap1", questions: ["A/c1"], opening: .onDemand) == nil)
    #expect(opener.arrival(approval: "ap1", questions: ["A/c1"], opening: .onArrival) == .init(.approval, "ap1"))
    #expect(opener.arrival(approval: "ap1", questions: ["A/c1"], opening: .onArrival) == .init(.question, "A/c1"))
    #expect(opener.arrival(approval: "ap1", questions: ["A/c1"], opening: .onArrival) == nil)
    #expect(opener.arrival(approval: "ap2", questions: [], opening: .onArrival) == .init(.approval, "ap2"))
  }

  @Test("dismissed and noted cards stay closed, kinds are namespaced, skipped leaves next open")
  func dismissNoteAndNamespace() {
    var opener = WaitingCardOpener()
    let q1 = WaitingCardOpener.Card(.question, "A/c1")
    opener.dismiss(q1); opener.dismiss(q1)
    #expect(opener.hasOpened(q1) && opener.arrival(approval: nil, questions: ["A/c1"], opening: .onArrival) == nil)
    opener.note(.init(.approval, "ap2"))
    #expect(opener.arrival(approval: "ap2", questions: [], opening: .onArrival) == nil)
    var ns = WaitingCardOpener()
    ns.note(.init(.approval, "A/c1"))
    #expect(ns.arrival(approval: nil, questions: ["A/c1", "A/c2"], opening: .onArrival) == .init(.question, "A/c1"))
    #expect(ns.arrival(approval: nil, questions: ["A/c1", "A/c2"], opening: .onArrival) == .init(.question, "A/c2"))
    #expect(ns.hasOpened(.init(.question, "A/c2")))
  }
}
