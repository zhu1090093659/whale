import Testing
@testable import RemoteKit
@Suite("session phase words") struct SessionPhaseWordTests {
  @Test func wordsMappingAndStrictParsing() {
    let phases: [SessionActivityState.Phase] = [.running, .waitingForAnswer, .failed, .ended, .unreachable]
    #expect((SessionPhaseWord.allCases.map(\.word), Set(SessionPhaseWord.wireWords.map(\.word)), !SessionActivityState.phraseTable.contains(SessionPhaseWord.unreachable.word), SessionPhaseWord.wireWords.count, SessionPhaseWord.allCases.count) == (["Running", "Waiting for your answer", "Stopped", "Turn finished", "Host unreachable"], SessionActivityState.phraseTable, true, 4, 5))
    for phase in phases { #expect(SessionPhaseWords.english(SessionPhaseWord(phase: phase)) == SessionActivityState.phrase(for: phase)) }
    for word in SessionPhaseWord.allCases { #expect(SessionPhaseWord(drawn: word.word) == word) }
    for raw in ["Session closed", "Waiting — not paired", "Stopped: timeout", "Running ", " running", "Turn finished.", "", "Host unreachable.", "host unreachable", "Unreachable"] { #expect(SessionPhaseWord(drawn: raw) == nil) }
    #expect(Set(phases.map(SessionPhaseWord.init(phase:))) == Set(SessionPhaseWord.allCases))
  }
}
