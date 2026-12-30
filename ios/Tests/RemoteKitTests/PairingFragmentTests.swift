import Foundation
import Testing
@testable import RemoteKit

@Suite("BootstrapToken fragment pairing links")
struct PairingFragmentTests {
  @Test("A recycled LAN address cannot merge different relay hosts")
  func hostsWithSharedLANAddress() throws {
    let lan = URL(string: "ws://192.168.1.7:8099")!
    let held = PairedHost(id: "a", alias: "home", origin: lan.absoluteString,
      relayOrigin: "wss://8957f5eb13560cdc.dsh-market.com", deviceID: "one", pairedAt: Date(), lastUsedAt: Date())
    #expect(!HostMatch.sameHost(held, as: lan, relay: URL(string: "wss://bbbbbbbbbbbbbbbb.dsh-market.com"), deviceID: nil))
    #expect(HostMatch.sameHost(held, as: lan, relay: URL(string: "wss://8957f5eb13560cdc.relay.chatwithai.icu"), deviceID: nil))
  }

  @Test("dual-origin fragment restricts the alternate path to a literal private LAN endpoint")
  func dualOriginFragment() throws {
    let link = "wss://8957f5eb13560cdc.dsh-market.com/ios/v1#token=sample&lan="
    let parsed = try #require(BootstrapToken.parse(link + "ws%3A%2F%2F192.168.1.7%3A8099"))
    #expect(parsed.origin?.absoluteString == "ws://192.168.1.7:8099")
    #expect(parsed.relayOrigin?.absoluteString == "wss://8957f5eb13560cdc.dsh-market.com")
    #expect(parsed.token == "sample")
    for invalid in ["ws://127.0.0.1:8099", "ws://192.168.1.1:80/path", "ws://10.example.org:80", "wss://other.example.org:443"] {
      #expect(BootstrapToken.parse(link + invalid)?.origin == parsed.relayOrigin)
    }
    let lan = try #require(parsed.origin)
    let request = try BridgeClient.makeDialRequest(origin: lan, token: parsed.token, useAead: true, dialTimeout: .seconds(1))
    #expect(request.url?.absoluteString == "ws://192.168.1.7:8099/ios/v1")
    #expect(request.value(forHTTPHeaderField: "Authorization") == nil)
  }

  @Test("fragment token URL yields token and clean origin")
  func fragmentTokenURL() throws {
    let token = "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"
    let raw = "wss://1bb8b6dd3624a967.dsh-market.com/ios/v1#token=\(token)"
    let parsed = try #require(BootstrapToken.parse(raw))
    #expect(parsed.token == token)
    #expect(parsed.origin?.absoluteString == "wss://1bb8b6dd3624a967.dsh-market.com")
    #expect(parsed.origin?.query == nil && parsed.origin?.fragment == nil)
    #expect(parsed.relayOrigin == nil)
  }

  @Test("fragment percent decoding once, plus sign kept, extra keys and empty fields")
  func fragmentDecodingRules() throws {
    let pct = try #require(BootstrapToken.parse("wss://example.com/ios/v1#foo=1&token=abc%2Bdef%3D123&bar=2"))
    #expect(pct.token == "abc+def=123")
    #expect(pct.origin?.absoluteString == "wss://example.com")

    let plus = try #require(BootstrapToken.parse("wss://example.com/#token=a+b"))
    #expect(plus.token == "a+b")

    let once = try #require(BootstrapToken.parse("wss://example.com/#token=abc%2520def"))
    #expect(once.token == "abc%20def")

    let skipEmpty = try #require(BootstrapToken.parse("wss://example.com/#token=&token=later"))
    #expect(skipEmpty.token == "later")

    let wsScheme = try #require(BootstrapToken.parse("ws://192.168.1.5:19395/ios/v1#token=lanTok"))
    #expect(wsScheme.token == "lanTok")
    #expect(wsScheme.origin?.absoluteString == "ws://192.168.1.5:19395")
  }

  @Test("query token non-empty wins over fragment and LAN query unchanged")
  func queryPriority() throws {
    let both = try #require(BootstrapToken.parse("wss://host.example/ios/v1?token=queryTok#token=fragTok"))
    #expect(both.token == "queryTok")
    #expect(both.origin?.absoluteString == "wss://host.example")

    let emptyQuery = try #require(BootstrapToken.parse("wss://host.example/ios/v1?token=#token=fragTok"))
    #expect(emptyQuery.token == "fragTok")

    let encodedQuery = try #require(BootstrapToken.parse("ws://127.0.0.1:19395/ios/v1?token=a%2Bb#token=frag"))
    #expect(encodedQuery.token == "a+b")
    #expect(encodedQuery.origin?.absoluteString == "ws://127.0.0.1:19395")
  }

  @Test("bare token, JSON branch and nil URLs have no regressions")
  func otherBranchesUnchanged() throws {
    let bare = try #require(BootstrapToken.parse("Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc"))
    #expect(bare.token == "Vsndb8lXQNsoR0nHm4oAO6hmGAkhE6HRRsnWS-NUPbc")
    #expect(bare.origin == nil)

    let json = try #require(BootstrapToken.parse(#"{"token":"abc123","url":"ws://192.168.31.220:19395/ios/v1?token=abc123","origin":"wss://8957f5eb13560cdc.dsh-market.com"}"#))
    #expect(json.token == "abc123")
    #expect(json.origin?.absoluteString == "ws://192.168.31.220:19395")
    #expect(json.relayOrigin?.absoluteString == "wss://8957f5eb13560cdc.dsh-market.com")

    for bad in ["https://example.com/", "wss://example.com/ios/v1#foo=bar", "wss://example.com/#token=", "wss://example.com/#token", "https://example.com#"] {
      #expect(BootstrapToken.parse(bad) == nil, "expected nil for \(bad)")
    }
  }
}
