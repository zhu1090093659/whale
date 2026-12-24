import CryptoKit
import Foundation
import Testing
@testable import RemoteKit
@Suite("Inflate probe") struct InflateProbeTests {
  struct Fixture {
    let kind: String
    let name: String
    let target: Int
    let sha16: String
    let note: String
    let base64: String
    var data: Data { Data(base64Encoded: base64, options: .ignoreUnknownCharacters) ?? Data() }
    var sha256Prefix: String {
      SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined().prefix(16).description
    }
  }
  static let fixtures: [String: Fixture] = [
    "case-01-bridge-normal.bin": Fixture(kind: "raw-deflate", name: "case-01-bridge-normal.bin", target: 2975, sha16: "a4c9d059f57fb2f0", note: "zlib.deflateRawSync default level of a realistic board.snapshot response: what the bridge writes", base64: """
tZa7asQwEEV/ZZnaGzTjt7qU6VMlpPBisZgs3kSS0yz+98iQV6EJ3MKdHvYcz8Uc5kaRLHkXqKBpJFu3BV1fyUa/uII82Rud
roMft0VwIUzXOZB9/tk8pJvv9dEYw6lOnOLFpePTMl3Gw2WY3WE7DnGIS3o5cdJ1QcvbOEQ33m8fIEaaI5ujyCNX1rA15i5V
e0qPnYbxnKqZtVChkocKBhUMWuah5V+oX+Z5ms//c0uMW+W5FdZshUHrPLTGoDUGbfLQBk64wbhtnttizbYYtMtDOwzaYdA+
D+3hhHuIy0axhMG6NRhVc9OucmJFTixwyJigWBEUl1i7mJ5Y0RPv6idW/MQ1HDLmKFYcxQ3WLmYoVgzFuyqKFUVxB4eMaYoV
TXGPtYtJShRJya6SEkVSwnDImKdEG6J2naJEkZTsKilRJCUVHHLWUy8FvS8uxK9hOW29+5g2ONmKCzq72XmlYvn7v6zr+gk=
"""),
    "case-03-zlib-wrapped.bin": Fixture(kind: "zlib-container", name: "case-03-zlib-wrapped.bin", target: 2975, sha16: "f61fcbdbf195d991", note: "zlib.deflateSync: a 2-byte 0x78 0x9c header and an adler32 tail, i.e. NOT raw DEFLATE", base64: """
eJy1lrtqxDAQRX9lmdobNOO3upTpUyWk8GKxmCzeRJLTLP73yJBXoQncwp0e9hzPxRzmRpEseReooGkkW7cFXV/JRr+4gjzZ
G52ugx+3RXAhTNc5kH3+2Tykm+/10RjDqU6c4sWl49MyXcbDZZjdYTsOcYhLejlx0nVBy9s4RDfebx8gRpojm6PII1fWsDXm
LlV7So+dhvGcqpm1UKGShwoGFQxa5qHlX6hf5nmaz/9zS4xb5bkV1myFQes8tMagNQZt8tAGTrjBuG2e22LNthi0y0M7DNph
0D4P7eGEe4jLRrGEwbo1GFVz065yYkVOLHDImKBYERSXWLuYnljRE+/qJ1b8xDUcMuYoVhzFDdYuZihWDMW7KooVRXEHh4xp
ihVNcY+1i0lKFEnJrpISRVLCcMiYp0QbonadokSRlOwqKVEkJRUcctZTLwW9Ly7Er2E5bb37mDY42YoLOrvZeaVi+fu/rOv6
CbnBamI=
"""),
    "case-04-truncated-1.bin": Fixture(kind: "raw-deflate-truncated", name: "case-04-truncated-1.bin", target: 2975, sha16: "e6f1f85abdfacdce", note: "case 1 minus its final byte: a stream cut short, what a write that lost its tail would look like", base64: """
tZa7asQwEEV/ZZnaGzTjt7qU6VMlpPBisZgs3kSS0yz+98iQV6EJ3MKdHvYcz8Uc5kaRLHkXqKBpJFu3BV1fyUa/uII82Rud
roMft0VwIUzXOZB9/tk8pJvv9dEYw6lOnOLFpePTMl3Gw2WY3WE7DnGIS3o5cdJ1QcvbOEQ33m8fIEaaI5ujyCNX1rA15i5V
e0qPnYbxnKqZtVChkocKBhUMWuah5V+oX+Z5ms//c0uMW+W5FdZshUHrPLTGoDUGbfLQBk64wbhtnttizbYYtMtDOwzaYdA+
D+3hhHuIy0axhMG6NRhVc9OucmJFTixwyJigWBEUl1i7mJ5Y0RPv6idW/MQ1HDLmKFYcxQ3WLmYoVgzFuyqKFUVxB4eMaYoV
TXGPtYtJShRJya6SEkVSwnDImKdEG6J2naJEkZTsKilRJCUVHHLWUy8FvS8uxK9hOW29+5g2ONmKCzq72XmlYvn7v6zr+g==
"""),
    "case-05-raw-plaintext.bin": Fixture(kind: "plain-utf8", name: "case-05-raw-plaintext.bin", target: 2975, sha16: "ed23f43215735047", note: "uncompressed JSON in a binary frame: a sender that forgot to deflate", base64: """
eyJ0IjoicmVzIiwiaWQiOjU3LCJvayI6dHJ1ZSwiciI6eyJib2FyZCI6eyJzZXNzaW9ucyI6W3sic2Vzc2lvbklkIjoic2Vz
c2lvbi0wMDAxIiwidGl0bGUiOiJidWlsZCBsYW5lIDEiLCJzdGF0dXMiOiJpZGxlIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0y
MlQxNDowMTowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDAyIiwidGl0bGUiOiJidWlsZCBs
YW5lIDIiLCJzdGF0dXMiOiJpZGxlIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDowMjowMC4wMDBaIiwiYmFkZ2UiOjB9
LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDAzIiwidGl0bGUiOiJidWlsZCBsYW5lIDMiLCJzdGF0dXMiOiJydW5uaW5nIiwi
dXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDowMzowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0w
MDA0IiwidGl0bGUiOiJidWlsZCBsYW5lIDQiLCJzdGF0dXMiOiJpZGxlIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDow
NDowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDA1IiwidGl0bGUiOiJidWlsZCBsYW5lIDUi
LCJzdGF0dXMiOiJpZGxlIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDowNTowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vz
c2lvbklkIjoic2Vzc2lvbi0wMDA2IiwidGl0bGUiOiJidWlsZCBsYW5lIDYiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRl
ZEF0IjoiMjAyNi0xMC0yMlQxNDowNjowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDA3Iiwi
dGl0bGUiOiJidWlsZCBsYW5lIDciLCJzdGF0dXMiOiJpZGxlIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDowNzowMC4w
MDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDA4IiwidGl0bGUiOiJidWlsZCBsYW5lIDgiLCJzdGF0
dXMiOiJpZGxlIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDowODowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklk
Ijoic2Vzc2lvbi0wMDA5IiwidGl0bGUiOiJidWlsZCBsYW5lIDkiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRlZEF0Ijoi
MjAyNi0xMC0yMlQxNDowOTowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDEwIiwidGl0bGUi
OiJidWlsZCBsYW5lIDEwIiwic3RhdHVzIjoiaWRsZSIsInVwZGF0ZWRBdCI6IjIwMjYtMTAtMjJUMTQ6MDA6MDAuMDAwWiIs
ImJhZGdlIjowfSx7InNlc3Npb25JZCI6InNlc3Npb24tMDAxMSIsInRpdGxlIjoiYnVpbGQgbGFuZSAxMSIsInN0YXR1cyI6
ImlkbGUiLCJ1cGRhdGVkQXQiOiIyMDI2LTEwLTIyVDE0OjAxOjAwLjAwMFoiLCJiYWRnZSI6MH0seyJzZXNzaW9uSWQiOiJz
ZXNzaW9uLTAwMTIiLCJ0aXRsZSI6ImJ1aWxkIGxhbmUgMTIiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRlZEF0IjoiMjAy
Ni0xMC0yMlQxNDowMjowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDEzIiwidGl0bGUiOiJi
dWlsZCBsYW5lIDEzIiwic3RhdHVzIjoiaWRsZSIsInVwZGF0ZWRBdCI6IjIwMjYtMTAtMjJUMTQ6MDM6MDAuMDAwWiIsImJh
ZGdlIjowfSx7InNlc3Npb25JZCI6InNlc3Npb24tMDAxNCIsInRpdGxlIjoiYnVpbGQgbGFuZSAxNCIsInN0YXR1cyI6Imlk
bGUiLCJ1cGRhdGVkQXQiOiIyMDI2LTEwLTIyVDE0OjA0OjAwLjAwMFoiLCJiYWRnZSI6MH0seyJzZXNzaW9uSWQiOiJzZXNz
aW9uLTAwMTUiLCJ0aXRsZSI6ImJ1aWxkIGxhbmUgMTUiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRlZEF0IjoiMjAyNi0x
MC0yMlQxNDowNTowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDE2IiwidGl0bGUiOiJidWls
ZCBsYW5lIDE2Iiwic3RhdHVzIjoiaWRsZSIsInVwZGF0ZWRBdCI6IjIwMjYtMTAtMjJUMTQ6MDY6MDAuMDAwWiIsImJhZGdl
IjowfSx7InNlc3Npb25JZCI6InNlc3Npb24tMDAxNyIsInRpdGxlIjoiYnVpbGQgbGFuZSAxNyIsInN0YXR1cyI6ImlkbGUi
LCJ1cGRhdGVkQXQiOiIyMDI2LTEwLTIyVDE0OjA3OjAwLjAwMFoiLCJiYWRnZSI6MH0seyJzZXNzaW9uSWQiOiJzZXNzaW9u
LTAwMTgiLCJ0aXRsZSI6ImJ1aWxkIGxhbmUgMTgiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0y
MlQxNDowODowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDE5IiwidGl0bGUiOiJidWlsZCBs
YW5lIDE5Iiwic3RhdHVzIjoiaWRsZSIsInVwZGF0ZWRBdCI6IjIwMjYtMTAtMjJUMTQ6MDk6MDAuMDAwWiIsImJhZGdlIjow
fSx7InNlc3Npb25JZCI6InNlc3Npb24tMDAyMCIsInRpdGxlIjoiYnVpbGQgbGFuZSAyMCIsInN0YXR1cyI6ImlkbGUiLCJ1
cGRhdGVkQXQiOiIyMDI2LTEwLTIyVDE0OjAwOjAwLjAwMFoiLCJiYWRnZSI6MH0seyJzZXNzaW9uSWQiOiJzZXNzaW9uLTAw
MjEiLCJ0aXRsZSI6ImJ1aWxkIGxhbmUgMjEiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQx
NDowMTowMC4wMDBaIiwiYmFkZ2UiOjB9LHsic2Vzc2lvbklkIjoic2Vzc2lvbi0wMDIyIiwidGl0bGUiOiJidWlsZCBsYW5l
IDIyIiwic3RhdHVzIjoiaWRsZSIsInVwZGF0ZWRBdCI6IjIwMjYtMTAtMjJUMTQ6MDI6MDAuMDAwWiIsImJhZGdlIjowfSx7
InNlc3Npb25JZCI6InNlc3Npb24tMDAyMyIsInRpdGxlIjoiYnVpbGQgbGFuZSAyMyIsInN0YXR1cyI6ImlkbGUiLCJ1cGRh
dGVkQXQiOiIyMDI2LTEwLTIyVDE0OjAzOjAwLjAwMFoiLCJiYWRnZSI6MH0seyJzZXNzaW9uSWQiOiJzZXNzaW9uLTAwMjQi
LCJ0aXRsZSI6ImJ1aWxkIGxhbmUgMjQiLCJzdGF0dXMiOiJydW5uaW5nIiwidXBkYXRlZEF0IjoiMjAyNi0xMC0yMlQxNDow
NDowMC4wMDBaIiwiYmFkZ2UiOjB9XSwicXVlc3Rpb25zIjpbXSwicmV2aXNpb24iOjQxLCJnZW5lcmF0ZWRBdCI6IjIwMjYt
MTAtMjJUMTQ6MzA6MDAuMDAwWiJ9fX0=
"""),
    "case-07-gzip-wrapped.bin": Fixture(kind: "gzip-container", name: "case-07-gzip-wrapped.bin", target: 2975, sha16: "9469781a266dde95", note: "gzip header 0x1f 0x8b: the other container a mistaken sender could produce", base64: """
H4sIAAAAAAAAE7WWu2rEMBBFf2WZ2hs047e6lOlTJaTwYrGYLN5EktMs/vfIkFehCdzCnR72HM/FHOZGkSx5F6igaSRbtwVd
X8lGv7iCPNkbna6DH7dFcCFM1zmQff7ZPKSb7/XRGMOpTpzixaXj0zJdxsNlmN1hOw5xiEt6OXHSdUHL2zhEN95vHyBGmiOb
o8gjV9awNeYuVXtKj52G8ZyqmbVQoZKHCgYVDFrmoeVfqF/meZrP/3NLjFvluRXWbIVB6zy0xqA1Bm3y0AZOuMG4bZ7bYs22
GLTLQzsM2mHQPg/t4YR7iMtGsYTBujUYVXPTrnJiRU4scMiYoFgRFJdYu5ieWNET7+onVvzENRwy5ihWHMUN1i5mKFYMxbsq
ihVFcQeHjGmKFU1xj7WLSUoUScmukhJFUsJwyJinRBuidp2iRJGU7CopUSQlFRxy1lMvBb0vLsSvYTltvfuYNjjZigs6u9l5
pWL5+7+s6/oJWuj7W58LAAA=
"""),
    "case-08-empty.bin": Fixture(kind: "empty", name: "case-08-empty.bin", target: 0, sha16: "e3b0c44298fc1c14", note: "a zero-byte binary frame", base64: """

"""),
  ]
  static func fixture(_ name: String) throws -> Fixture { try #require(fixtures[name], Comment(rawValue: "no such embedded fixture: " + name)) }
  static func refusal(_ data: Data) -> String? {
    do {
      _ = try Envelope.inflate(data)
      return nil
    } catch { return error.localizedDescription }
  }
  static func head8(_ data: Data) -> String {
    data.prefix(4).map { String(format: "%02x", $0) }.joined()
  }
  static let expectedWording: [String: String] = [
    "case-08-empty.bin": "malformed frame: binary frame is not raw DEFLATE (wire 0 bytes, empty payload)",
    "case-03-zlib-wrapped.bin": "malformed frame: binary frame is not raw DEFLATE (wire 365 bytes, head 789cb596, zlib-wrapped)",
    "case-07-gzip-wrapped.bin": "malformed frame: binary frame is not raw DEFLATE (wire 377 bytes, head 1f8b0800, gzip-wrapped)",
    "case-04-truncated-1.bin": "malformed frame: binary frame is not raw DEFLATE (wire 358 bytes, head b596bb6a, looks like a DEFLATE stream that ended early or was damaged)",
    "case-05-raw-plaintext.bin": "malformed frame: binary frame is not raw DEFLATE (wire 2975 bytes, head 7b227422, looks like uncompressed JSON)",
  ]
  @Test("the embedded bytes are the bytes the digests name") func embeddedFixturesMatchTheirDigest() throws {
    #expect(Self.fixtures.count == 6)
    for (name, item) in Self.fixtures.sorted(by: { $0.key < $1.key }) {
      #expect(item.sha256Prefix == item.sha16, Comment(rawValue: "fixture " + name + " changed under the embedded bytes"))
      print("PROBE digest " + name + " wire=" + String(item.data.count) + " sha256_16=" + item.sha256Prefix)
    }
  }
  @Test("each wire form the sender could produce, through the client's inflate") func inflateEveryWireForm() throws {
    print("PROBE columns: case | wire | text | result | client message | head")
    for (name, item) in Self.fixtures.sorted(by: { $0.key < $1.key }) {
      let message = Self.refusal(item.data)
      let expectedToRefuse = Self.expectedWording[name] != nil
      var result = "inflated=" + String(item.target)
      if let message {
        result = "refused"
        #expect(expectedToRefuse, Comment(rawValue: "this form was expected to inflate: " + name))
        #expect(Set(Self.expectedWording.keys).contains(name), Comment(rawValue: "unexpected refusal text: " + message))
      } else {
        #expect(!expectedToRefuse, Comment(rawValue: "expected a refusal that names the wire shape: " + name))
        #expect(try Envelope.inflate(item.data).utf8.count == item.target)
      }
      print("PROBE " + name + " | wire=" + String(item.data.count) + " | text=" + String(item.target) + " | " + result + " | client=" + (message ?? "OK") + " | head=" + Self.head8(item.data))
    }
  }
  @Test("the refusal names the wire shape") func refusalNamesTheWireShape() throws {
    for (name, expected) in Self.expectedWording.sorted(by: { $0.key < $1.key }) {
      guard let got = Self.refusal(try Self.fixture(name).data) else {
        Issue.record(Comment(rawValue: name + " decoded unexpectedly: there is nothing to name"))
        continue
      }
      #expect(got == (expected), Comment(rawValue: "expected the fix to say: " + expected))
    }
  }
}
