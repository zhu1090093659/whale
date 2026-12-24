import Foundation
import Testing
@testable import RemoteKit
private let npUTC: Calendar = { var c = Calendar(identifier: .gregorian); c.timeZone = TimeZone(secondsFromGMT: 0)!; return c }()
private func npAt(_ h: Int, _ m: Int = 0) -> Date { npUTC.date(from: DateComponents(year: 2026, month: 10, day: 31, hour: h, minute: m))! }
private func npVerdict(_ p: NotificationPreferences, session: String? = "s", subject: NotificationPolicy.Subject, at d: Date) -> NotificationPolicy.Verdict { NotificationPolicy.verdict(p, sessionID: session, subject: subject, at: d, calendar: npUTC) }
private func npQuiet(_ s: Int = 22 * 60, _ e: Int = 7 * 60, on: Bool = true) -> NotificationPreferences { var p = NotificationPreferences(); p.quietHours = .init(isEnabled: on, startMinute: s, endMinute: e); return p }
@Suite("notification preferences, policy & delivery state") struct NotificationPreferencesTests {
  @Test func persistenceDefaultsMigrationAndMutations() throws {
    let suite = "dev.dsh.Whale.notify-prefs.tests." + UUID().uuidString, ud = UserDefaults(suiteName: suite)!; defer { ud.removePersistentDomain(forName: suite) }
    var saved = NotificationPreferences(); saved.tier = .decisionsOnly; saved.setMuted(true, sessionID: "session-a"); saved.quietHours = .init(isEnabled: true, startMinute: 1_380, endMinute: 420)
    let st = NotificationPreferencesStore(suiteName: suite); st.write(saved)
    let rd = NotificationPreferencesStore(suiteName: suite).read()
    #expect((rd == saved, rd.isMuted("session-a"), rd.tier, ud.data(forKey: NotificationPreferencesStore.defaultsKey) != nil) == (true, true, .decisionsOnly, true))
    let updated = st.update { $0.setMuted(true, sessionID: "session-c") }
    #expect((updated.isMuted("session-c"), NotificationPreferencesStore(suiteName: suite).read().isMuted("session-c")) == (true, true))
    let emptySuite = "dev.dsh.Whale.notify-empty.tests." + UUID().uuidString
    let empty = NotificationPreferencesStore(suiteName: emptySuite).read()
    #expect((empty == .standard, empty.tier, empty.mutedCount(), !empty.quietHours.isEnabled) == (true, .all, 0, true))
    ud.set(Data("not json".utf8), forKey: NotificationPreferencesStore.defaultsKey)
    #expect(NotificationPreferencesStore(suiteName: suite).read() == .standard)
    let old = try JSONDecoder().decode(NotificationPreferences.self, from: Data(#"{"mutedSessions":["session-b"]}"#.utf8))
    #expect((old.tier, old.isMuted("session-b"), !old.quietHours.isEnabled) == (.all, true, true))
    var fwd = NotificationPreferences(), bwd = NotificationPreferences()
    for id in ["a", "b", "c"] { fwd.setMuted(true, sessionID: id) }; for id in ["c", "b", "a"] { bwd.setMuted(true, sessionID: id) }
    let enc = JSONEncoder(); enc.outputFormatting = [.sortedKeys]
    #expect(try enc.encode(fwd) == enc.encode(bwd))
    var mut = NotificationPreferences(); mut.setMuted(true, sessionID: "session-a"); mut.setMuted(true, sessionID: "   ")
    #expect(mut.mutedCount() == 1); mut.setMuted(false, sessionID: "session-a"); #expect(mut.mutedCount() == 0)
    mut.setMuted(true, sessionID: "session-b"); mut.unmuteAll(); #expect(mut.mutedCount() == 0)
  }
  @Test func policyPrecedenceQuietWindowsAndDeliveryState() {
    var mutedAll = NotificationPreferences(tier: .all); mutedAll.setMuted(true, sessionID: "a")
    let vm = npVerdict(mutedAll, session: "a", subject: .event(.question), at: npAt(12))
    #expect((vm, vm.reason, vm.isPresented) == (.suppressed(.mutedSession), .mutedSession, false))
    var mutedQuiet = npQuiet(); mutedQuiet.setMuted(true, sessionID: "a")
    #expect((npVerdict(mutedQuiet, session: "a", subject: .event(.turnEnd), at: npAt(23)), npVerdict(mutedQuiet, session: "a", subject: .event(.turnEnd), at: npAt(12))) == (.suppressed(.mutedSession), .suppressed(.mutedSession)))
    var strictQuiet = npQuiet(); strictQuiet.tier = .decisionsOnly
    #expect((npVerdict(npQuiet(), subject: .event(.turnEnd), at: npAt(23)), npVerdict(strictQuiet, subject: .event(.turnEnd), at: npAt(23))) == (.suppressed(.quietHours), .suppressed(.quietHours)))
    var dec = NotificationPreferences(tier: .decisionsOnly); dec.setMuted(true, sessionID: "other")
    #expect((npVerdict(dec, subject: .event(.turnEnd), at: npAt(12)), npVerdict(dec, subject: .event(.turnError), at: npAt(12)), npVerdict(dec, subject: .event(.question), at: npAt(12)), npVerdict(dec, subject: .event(.approval), at: npAt(12))) == (.suppressed(.decisionsOnly), .suppressed(.decisionsOnly), .present, .present))
    #expect((npVerdict(npQuiet(), subject: .event(.turnError), at: npAt(23)), npVerdict(npQuiet(), subject: .event(.question), at: npAt(23)), npVerdict(npQuiet(), subject: .event(.approval), at: npAt(23))) == (.suppressed(.quietHours), .present, .present))
    var allOn = npQuiet(); allOn.tier = .decisionsOnly; allOn.setMuted(true, sessionID: "a")
    for raw in [nil, "", "team.issue", "turn-start"] as [String?] { #expect(npVerdict(allOn, session: "a", subject: .init(st: raw), at: npAt(23)) == .present) }
    for h in [0, 3, 7, 12, 22, 23] { #expect(npVerdict(.standard, subject: .event(.turnEnd), at: npAt(h)) == .present) }
    for (h, m, want) in [(22, 0, NotificationPolicy.Verdict.suppressed(.quietHours)), (23, 59, .suppressed(.quietHours)), (0, 1, .suppressed(.quietHours)), (6, 59, .suppressed(.quietHours)), (7, 0, .present), (21, 59, .present)] {
      #expect(npVerdict(npQuiet(22 * 60, 7 * 60), subject: .event(.turnEnd), at: npAt(h, m)) == want)
    }
    for (h, m, want) in [(9, 0, NotificationPolicy.Verdict.suppressed(.quietHours)), (16, 59, .suppressed(.quietHours)), (17, 0, .present), (8, 59, .present)] {
      #expect(npVerdict(npQuiet(9 * 60, 17 * 60), subject: .event(.turnEnd), at: npAt(h, m)) == want)
    }
    #expect((!npQuiet(9 * 60, 9 * 60).quietHours.isActive(at: npAt(9), calendar: npUTC), !npQuiet(on: false).quietHours.isActive(at: npAt(23), calendar: npUTC), npQuiet(on: false).quietHours.nextEnd(after: npAt(23), calendar: npUTC) == nil) == (true, true, true))
    let qh = NotificationPreferences.QuietHours(isEnabled: true, startMinute: 22 * 60, endMinute: 7 * 60)
    #expect((qh.nextEnd(after: npAt(0, 30), calendar: npUTC), qh.nextEnd(after: npAt(6, 59), calendar: npUTC), qh.nextEnd(after: npAt(23, 30), calendar: npUTC), qh.nextEnd(after: npAt(12), calendar: npUTC)) == (npAt(7), npAt(7), npUTC.date(byAdding: .day, value: 1, to: npAt(7)), nil))
    let dStd = NotificationDeliveryState(.standard, at: npAt(12), calendar: npUTC), dAwake = NotificationDeliveryState(npQuiet(), at: npAt(12), calendar: npUTC), dQuiet = NotificationDeliveryState(npQuiet(), at: npAt(23, 30), calendar: npUTC)
    #expect((dStd.deliveryLine, dStd.quietLine, dStd.mutedLine, dStd.isQuietNow) == ("Everything", "Off", "None", false))
    #expect((dAwake.quietLine, dAwake.deliveryLine, dAwake.isQuietNow, dQuiet.isQuietNow, dQuiet.quietLine, dQuiet.deliveryLine) == ("Quiet 22:00–07:00", "Everything", false, true, "Quiet until 07:00", "Everything · quiet until 07:00"))
    var p = NotificationPreferences(tier: .decisionsOnly)
    #expect(NotificationDeliveryState(p, at: npAt(12), calendar: npUTC).deliveryLine == "Only questions and approvals")
    p.setMuted(true, sessionID: "a"); #expect(NotificationDeliveryState(p, at: npAt(12), calendar: npUTC).mutedLine == "1 session")
    p.setMuted(true, sessionID: "b"); #expect(NotificationDeliveryState(p, at: npAt(12), calendar: npUTC).mutedLine == "2 sessions")
  }
}
