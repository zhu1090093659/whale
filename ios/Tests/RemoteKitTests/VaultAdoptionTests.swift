import Foundation
import Testing
@testable import RemoteKit
@Suite("Vault adoption") struct VaultAdoptionTests {
  private let relay = URL(string: "wss://8957f5eb13560cdc.dsh-market.com")!, staleLAN = URL(string: "ws://192.168.31.220:64302")!, liveLAN = URL(string: "ws://192.168.31.220:62470")!, launched = URL(string: "ws://127.0.0.1:19395")!
  private func ce(_ id: String, origin: String = "wss://mac.example", token: String = "fabricated-cloud") -> PairingEntry { .init(hostID: id, origin: URL(string: origin)!, token: token, deviceID: "device-cloud", savedAt: Date(timeIntervalSince1970: 1_766_000_000)) }
  private func lh(_ id: String, origin: String = "wss://mac.example") -> PairedHost { .init(id: "h-1a2b3c4d", alias: "Mac", origin: origin, deviceID: "device-local", pairedAt: Date(timeIntervalSince1970: 1_766_000_000), lastUsedAt: Date(timeIntervalSince1970: 1_766_000_000), vaultHostID: id) }
  @Test func adoptionDecisionsSentencesVocabularyAndMissing() {
    let a1 = VaultAdoption(relay: launched, lan: nil, vault: staleLAN, launched: launched)
    let a2 = VaultAdoption(relay: relay, lan: liveLAN, vault: staleLAN, launched: launched)
    let a3 = VaultAdoption(relay: relay, lan: nil, vault: staleLAN)
    let a4 = VaultAdoption(relay: relay, lan: liveLAN, vault: staleLAN)
    let a5 = VaultAdoption(relay: relay, lan: nil, vault: relay), a6 = VaultAdoption(relay: relay, lan: liveLAN, vault: relay)
    let a7 = VaultAdoption(relay: relay, lan: nil, vault: nil), a8 = VaultAdoption(relay: relay, lan: liveLAN, vault: nil)
    #expect((a1.reason, a1.relay, a1.lan, a2.reason, a2.relay, a2.lan) == (.overriddenByLaunch, launched, nil, .overriddenByLaunch, relay, liveLAN))
    #expect((a3.reason, a3.relay, a3.lan, a4.reason, a4.lan, VaultAdoption(relay: relay, lan: relay, vault: staleLAN).lan) == (.adoptedAsLan, relay, staleLAN, .adoptedAsLan, staleLAN, staleLAN))
    #expect((a5.reason, a5.relay, a5.lan, a6.reason, a6.lan) == (.ignoredKeptRelay, relay, nil, .ignoredKeptRelay, liveLAN))
    #expect((a7.reason, a7.relay, a7.lan, a8.reason, a8.relay, a8.lan) == (.noAddress, relay, nil, .noAddress, relay, liveLAN))
    #expect((a1.sentence.contains(staleLAN.absoluteString), a1.sentence.contains(launched.absoluteString), a1.sentence.contains("ignored, this launch named"), a1.sentence.contains("relay \(launched.absoluteString), no lan address")) == (true, true, true, true))
    #expect((a3.sentence.contains(staleLAN.absoluteString), a3.sentence.contains("adopted as the LAN fast path"), a3.sentence.contains("the relay stays \(relay.absoluteString)")) == (true, true, true))
    #expect((VaultAdoption.Reason.overriddenByLaunch.rawValue, VaultAdoption.Reason.adoptedAsLan.rawValue, VaultAdoption.Reason.ignoredKeptRelay.rawValue, VaultAdoption.Reason.noAddress.rawValue) == ("overridden-by-launch", "adopted-as-lan", "ignored-kept-relay", "no-address"))
    #expect((VaultAdoption.missing([ce("h-a"), ce("h-b"), ce("h-c")], local: [lh("h-b")]).map(\.hostID), VaultAdoption.missing([ce("h-a"), ce("h-b")], local: []).map(\.hostID)) == (["h-a", "h-c"], ["h-a", "h-b"]))
    #expect((VaultAdoption.missing([ce("h-a", origin: "ws://192.168.1.9:60000", token: "stale")], local: [lh("h-a", origin: "ws://192.168.1.9:62470")]).isEmpty, VaultAdoption.missing([ce("")], local: [lh("")]).isEmpty, VaultAdoption.missing([ce("")], local: []).map(\.hostID), VaultAdoption.missing([], local: [lh("h-a")]).isEmpty) == (true, true, [""], true))
  }
}
