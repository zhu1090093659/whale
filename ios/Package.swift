// swift-tools-version: 6.0
import PackageDescription

// RemoteKit is the protocol v1 client core of the mobile remote control app.
//
// It is deliberately free of any Tailscale/tsnet code: the old root measurement
// experiment (retired in 79d9334) was a link probe, not a transport. RemoteKit
// speaks protocol v1 over URLSessionWebSocketTask, which is also why it builds and
// tests on macOS — the frame codec, the sequence tracker and the reconnect
// policy are the parts that must be provable without a phone.
//
// The transcript cache links the system's own libsqlite3 rather than a database
// toolkit: it is one table, written on the session's own queue, and the app is
// meant to carry the protocol and nothing else. Markdown rendering stays on the
// app side, since it is a view concern.
//
// The shipping app is built by Whale.xcodeproj, which depends on this
// local package for the RemoteKit product only.
//
// RemoteKitBench is the headless performance lane (make bench). It links
// RemoteKit and nothing else and ships in no app, so a measurement can drive the
// public API instead of the library growing measurement-only exports.
let package = Package(
  name: "RemoteKit",
  platforms: [.iOS("26.0"), .macOS(.v15)],
  products: [
    .library(name: "RemoteKit", targets: ["RemoteKit"]),
    .executable(name: "RemoteKitBench", targets: ["RemoteKitBench"]),
  ],
  dependencies: [
    // Binary M137 WebRTC used only as an optional W1 carrier; all trust stays in the paired AEAD channel.
    .package(url: "https://github.com/stasel/WebRTC.git", exact: "137.0.0"),
  ],
  targets: [
    .target(name: "RemoteKit", dependencies: [
      .product(name: "WebRTC", package: "WebRTC"),
    ]),
    .executableTarget(name: "RemoteKitBench", dependencies: ["RemoteKit"]),
    .testTarget(name: "RemoteKitTests", dependencies: ["RemoteKit"]),
  ]
)
