# Whale · Mobile Remote for DeepSeek Harness (DSH)

English | [简体中文](README.zh-CN.md)

Whale is an open-source iOS and Android client that connects a phone to a running DeepSeek Harness (DSH) host. Follow agent sessions as they stream, answer questions and approvals, switch models, and run the task board from anywhere the host is reachable. Models, tools and code execution stay on the host; the phone only displays and controls.

<p align="center">
  <a href="https://github.com/zhu1090093659/whale/releases"><img src="https://img.shields.io/github/v/release/zhu1090093659/whale?include_prereleases&amp;style=flat-square" alt="Release"></a>
  &nbsp;
  <a href="https://github.com/zhu1090093659/whale/actions/workflows/android.yml"><img src="https://img.shields.io/github/actions/workflow/status/zhu1090093659/whale/android.yml?branch=main&amp;style=flat-square&amp;label=android" alt="Android CI"></a>
  &nbsp;
  <img src="https://img.shields.io/github/stars/zhu1090093659/whale?style=flat-square" alt="Stars">
  &nbsp;
  <img src="https://img.shields.io/badge/iOS-26.0%2B-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="iOS 26.0+">
  &nbsp;
  <img src="https://img.shields.io/badge/Android-12%2B-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Android 12+">
  &nbsp;
  <img src="https://img.shields.io/badge/DSH-%3E%3D0.3.0--rc.4-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="DSH >=0.3.0-rc.4">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>Native mobile remote for DeepSeek Harness (DSH) agents</strong><br>
  <em>Live Sessions · Approvals and Questions · Task Board · Agent Squads · Team Hub · Notifications · Multi-Host</em>
</p>

<div align="center">

[What It Is](#what-it-is) · [Features](#features) · [Quick Start](#quick-start) · [Compatibility](#compatibility) · [Build from Source](#build-from-source) · [FAQ](#faq) · [Known Limitations](#known-limitations) · [Documentation](#documentation) · [Contributing](#contributing)

</div>

## What It Is

Whale is a remote control for DSH, in two native apps that speak the same protocol. Both open one WebSocket to the host, pair with a hardware-backed key where the device has one, and re-read the host after every reconnect, so the host remains the only source of truth.

| Sessions | Approvals | Task board |
| --- | --- | --- |
| ![Whale for Android session list grouped by workspace, with running and waiting filters](docs/screenshots/android/en/sessions.png) | ![Whale for Android conversation with a tool approval card offering Reject and Allow once](docs/screenshots/android/en/approval.png) | ![Whale for Android task board on the Running column](docs/screenshots/android/en/board.png) |

Android app in the dark theme, rendered with sample data by the UI test suite rather than captured on a phone.

### Quick Index by Use Case

| Use Case | Capability | Quick Entry |
| --- | --- | --- |
| Watch a long agent run and step in when it needs you | Streaming sessions with approval and question cards | [Live Sessions](#live-sessions-and-human-in-the-loop) |
| Plan work, schedule it, and rerun a failed card | Five-column task board with schedules and subtasks | [Task Board](#task-board-and-agent-squads) |
| Start a reviewer or a whole squad from the phone | Agent squads, members, runs and presets | [Agent Squads](#task-board-and-agent-squads) |
| Answer teammates and review issues | Team Hub inbox, issues and mentions | [Team Hub](#team-hub) |
| Switch between a laptop and a workstation | Multiple paired hosts with separate credentials | [Pairing and Hosts](#pairing-hosts-and-security) |
| Install the Android build | Signed APK published by CI | [Quick Start](#quick-start) |
| Run your own account or relay service | Go services with SQLite | [`Server/`](Server/README.md) |
| Run a personal relay (matching source builds required) | One Go binary, one TLS port, local invitations | [Standalone relay guide](docs/standalone-relay.md) |

### Platform Status

| Component | Stack | Status |
| --- | --- | --- |
| [iOS / iPadOS client](ios/README.md) | SwiftUI and the `RemoteKit` Swift package, iOS 26.0+ | Implemented; verified on a physical iPhone |
| [Android client](android/README.md) | Kotlin, Jetpack Compose and Material 3, Android 12+ (API 31) | Implemented; built, tested and signed by CI; not yet accepted on a physical device |
| [Protocol v1](docs/protocol-v1.md) | WebSocket at `/ios/v1`, JSON text frames, 10 MiB inner-frame limit; AEAD envelope overhead excluded | Frozen wire specification |
| [Account and relay services](Server/README.md) | Go 1.23, `net/http`, SQLite | Implemented; not needed for direct pairing |

## Features

### Live Sessions and Human in the Loop

Open any session on the host and read it as it streams. The roster groups sessions by workspace and marks which ones are running or waiting for you.

- **Readable streams**: replies render as Markdown with highlighted code and tables, reasoning folds with its duration, and each tool call becomes a compact card with its arguments, diff or search results.
- **Decisions on the phone**: tool approvals and multiple-choice or free-text questions arrive as cards. Each settles once, and requests still open are delivered again after a reconnect.
- **Control mid-run**: switch model and reasoning effort, change the permission mode, interrupt a turn, fork from a message, or page back through history. On bridges with minor 23 capabilities you can also read and edit the host message queue, search across sessions, mention workspace files with `@`, attach non-image files as staged receipts, and keep per-session drafts isolated. Outbox entries keep one `requestId`, claim `user-message` echoes by `optimisticId`, and reconcile against `session.queue` only by exact non-empty `rpcId == requestId` (never by text).

### Task Board and Agent Squads

The board reads and writes the same ledger as the DSH desktop, so a change on either side shows up on the other.

| Task detail | Agent runs | Settings |
| --- | --- | --- |
| ![Whale for Android task detail with prompt, run settings and a pinned action bar](docs/screenshots/android/en/task.png) | ![Whale for Android agent runs with running, settled and failed states](docs/screenshots/android/en/agents.png) | ![Whale for Android settings with account, paired hosts and services](docs/screenshots/android/en/settings.png) |

- **Five-column board**: create, edit, run, rerun, archive and force-settle cards, with labels, subtasks, one-shot or cron schedules, and a model and effort pin per card. Picking only a model keeps the card's stored effort; if the host rejects an explicitly pinned model, the execution fails before any prompt is queued and shows `model-selection-failed` in the card's execution record.
- **Agent squads**: browse squads, members and presets, start one member or a whole squad, and open the session behind any run.
- **Subagent threads**: a spawned agent keeps its own thread under the parent session, so its work can be followed without losing the main conversation.

### Team Hub

Team Hub is an optional cloud service for shared issues. Its inbox collects assignments, reviews, questions and unread mentions; issues mirror onto the task board. Tool approvals never pass through it.

### Interactive Cards (`ui.v1`)

An agent can present a self-contained page as its question. Whale renders it in a sandboxed web view with restricted network and navigation, returns the first action as the tool result, and keeps a read-only receipt afterwards.

### Agent Operations Console (minor 23)

On bridges that advertise minor 23 capabilities, Whale adds host operations over the same paired socket (`PROTO=1`, `/ios/v1` unchanged). Every domain is capability-gated and degrades on its own when the host does not serve it:

- **Session tools**: byte-offset job output follow and single-attempt stop, scheduled task CRUD/run/history with `expectedUpdatedAt` compare-and-swap, read-only workspace file browsing/search with version-checked text and hex fallback previews, and interactive terminals.
- **Terminals stay on the host**: the bridge never spawns a shell itself (`node-pty` is never used). `detach` or a disconnect keeps the shell alive and drops unread input without replaying it; only `close` kills the process. Reconnects redraw from a fresh host `snapshot`.
- **Host settings pages**: link diagnostics, endpoint readiness, token-free device list with remote revoke, and read-only plugin inventory. Remote revoke succeeds only on `revoked:true`.
- **Cross-end consistency rules**: subagent model/effort changes go through the bridge to `subagents/selectModelByUser`, and cold subagent interrupts fall back to `subagents/interruptByUser` only after lineage confirmation. Push metadata (`hostTag`, `approvalId`, `questionKey`, `category`) is sent on both direct APNs/FCM and `/v1/push/relay` and filtered by the Server whitelist (see `docs/protocol-v1.md` §42.6).
### Platform Integrations

- **iOS**: Live Activities and Dynamic Island, WidgetKit widgets, Control Center controls, Siri and App Shortcuts, a share extension, and APNs.
- **Android**: ongoing session notifications with card actions, Glance widgets, app shortcuts, share drafts and offline CameraX/ZXing QR pairing. No Google Play services or in-app purchases are required.

### Pairing, Hosts and Security

- **One-time pairing**: the host issues a token that lasts 30 seconds and works once. The phone signs a P-256 challenge and receives its own revocable device token.
- **Automatic direct connections**: Scan the public pairing QR and leave route selection on automatic. With a compatible bridge, the phone tries encrypted UDP over the local network, public IPv6 or IPv4 hole punching. No separate certificate, port forwarding or extra process is needed. Keep the relay for signaling and fallback. This path is not QUIC. A LAN-only QR does not provide remote access.
- **Discovery and privacy**: IPv4 discovery automatically uses a built-in pool of 12 public STUN servers by default (Cloudflare, Google, Xiaomi, Bilibili, Nextcloud, HITV, Douyu, BlackBerry, hot-chilli, VoIPBuster and SIPNET, covering ports 3478, 19302, 18000 and 443). The service sees the source IP, port and a random transaction ID, not credentials or messages. Set `DSH_REMOTE_AUTO_DIRECT=lan` on the bridge for local discovery only or `off` to disable this extension. See [transport status](docs/transport-implementation-status.md) for limitations.
- **Signed routes**: With `lanBind` enabled and a public endpoint ready, one scan can save both LAN and public fallback addresses. Paired phones receive signed direct routes over the encrypted connection and upgrade when possible. In Settings → Connection & diagnostics, inspect the active route, encryption and timing or restrict this connection. LAN-only pairing does not provide off-site access.
- **Optional redundant paths**: Paired phones can connect directly to a [desktop QUIC listener](Server/edge/README.md), or use authenticated UDP, simultaneous TCP dialing and regional fallback. Direct QUIC needs a reachable UDP port, a trusted certificate and compatible system APIs. Self-hosted [Rendezvous replicas](Server/go/README.md) can share leases, signed directories and token digests in PostgreSQL.
- **Keys stay on the device**: signing keys live in the Secure Enclave or Android Keystore when available, and device tokens in the Keychain or Keystore-wrapped storage.
- **Several hosts**: each host keeps its own credentials and cache. An optional encrypted vault syncs pairings between phones; the server stores ciphertext only. A foreground pool aggregates pending approvals, questions and failed jobs across non-active hosts. Push preferences (`push.prefs`) sync per host; local **Forget** and remote **Revoke** are separate actions, and a `host.readiness` preflight runs before supported long runs.

## Quick Start

### System Requirements

- A DSH host with [`dsh-remote-bridge`](https://github.com/zhu1090093659/dsh-web/tree/main/packages/dsh-remote-bridge), which requires DSH `>=0.3.0-rc.4`. The bridge lives in the `dsh-web` repository, not here.
- An Android 12+ phone, or an iPhone or iPad on iOS 26.0+.
- A route from the phone to the host: the same network, a tunnel, or a relay.

### Get Started in 3 Steps

1. **Prepare the host**: install the bridge with `dsh plugin --profile web add @linxin666/dsh-remote-bridge@latest`, then restart `dsh web`. The aggregate `@linxin666/dsh-web-all` already includes it.
2. **Install the app**: on Android, download the APK from [Releases](https://github.com/zhu1090093659/whale/releases) — release builds then check GitHub Releases automatically and can download, verify and install updates in the app with aggregated release notes from every version in between; debug builds still install manually. On iOS, [build from source](ios/README.md#build-and-sign); beta news is posted on [Discord](https://discord.gg/JdKTTdpUH).
3. **Pair**: open **Settings → Remote Connection** on the host to show a pairing QR code, then scan it from Whale's connection page.

Without the desktop page, request a token on the host itself and paste the response into Whale together with the origin. Enter the origin only, such as `ws://<host>:<port>` or `wss://<relay>`; the client adds `/ios/v1`.

```sh
curl -s http://127.0.0.1:<port>/remote-bridge/pair/token
```

The endpoint answers only loopback requests, so it cannot be reached through a tunnel.

## Compatibility

| Item | Supported |
| --- | --- |
| Host | DSH `>=0.3.0-rc.4` with `dsh-remote-bridge` |
| Protocol | v1 on `/ios/v1`; optional features (including minor 23 operations and `terminal.v1`) are negotiated by `hello.cap` / `hello.r.capabilities`, never by `minor` alone |
| iOS / iPadOS | 26.0 or newer |
| Android | 12 (API 31) or newer |
| Origins | `wss://` anywhere; Android accepts `ws://` only for loopback, private LAN and `.local` hosts |
| Languages | English and Simplified Chinese |

## Build from Source

`make help` lists every repository task. The platform guides own the full instructions.

| Part | Needs | Command | Guide |
| --- | --- | --- | --- |
| Offline gate | macOS, Xcode 27.1, Node.js 20+, Python 3 | `make check` | [Development guide](docs/DEVELOPMENT.md) |
| iOS app | Xcode 27.1; an Apple account to sign | `xcodebuild` | [`ios/README.md`](ios/README.md#build-and-sign) |
| Android app | JDK 17, Android SDK 35 | `make android-test`, `make android-build` | [`android/README.md`](android/README.md#build-and-test) |
| Services | Go 1.23+ | `go test ./...` in `Server/go` | [`Server/README.md`](Server/README.md) |
| Formal models | Java 21, TLA+ tools, Python with `z3-solver` | `bash formal/run.sh` | [`formal/REPORT.md`](formal/REPORT.md) |

### Repository Layout

```text
ios/                  iOS client: SwiftUI app, widgets, share extension, RemoteKit package
android/              Android client: Compose app, protocol, session, board, account and team domains
Server/               Optional Go account and relay services, SQLite migrations
docs/                 Protocol, architecture, feature, account and legal documents
formal/               TLA+ and Z3 models with their report
scripts/              Offline gates, protocol probes, benchmarks and device helpers
discord/              Community bot run by the maintainers; not part of the app
.github/workflows/    Android checks and release publishing
.agents/notes/        Decision records
```

## FAQ

**Does the phone run a model or my code?** No. Everything runs on the DSH host. The phone sends prompts and decisions and shows the results.

**Do I need an account?** Android can pair without signing in. Sign in to use the encrypted pairing vault. Android allows up to two hosts on official relays per local host list, with no host-count limit for self-hosted relays or LAN-only connections. iOS retains its account and subscription rules.

**Pairing says the token is invalid. What now?** Tokens expire after 30 seconds and work once. Show a new code and scan it again.

**Can I connect from outside my home network?** Yes, through the bridge's relay or a tunnel. See the [bridge documentation](https://github.com/zhu1090093659/dsh-web/tree/main/packages/dsh-remote-bridge).

**Android refuses to install the update. Why?** Android accepts updates only from the same signing key. A phone with a locally built debug app must uninstall it once and pair again; later releases install over each other.

**Why does Android use a path named `/ios/v1`?** The path is part of the frozen protocol, and both clients share it.

## Known Limitations

- Android builds are pre-releases. Unit tests, lint and signing run in CI, but the app has not passed acceptance on a physical device.
- Android supports optional FCM background push when the build is configured, Google Play services are available on the phone, and the host supports it. Otherwise local alerts work while connected. Notification preferences sync independently.
- A few errors that come straight from the host or the protocol layer appear in English.
- Foldable and narrow-screen iOS layouts have not been verified on hardware; acceptance runs on one iPhone 17.
- The minor 23 operations console, interactive terminals, multi-host pool, notification-button reconciliation and board model fixes have unit/Vitest coverage and Android JVM test coverage, but **have not been accepted on a physical phone or against a live interactive host in this round**. In the Windows environment used for this pass, iOS Swift sources, `RemoteKitTests` and `Localizable.strings` were not compiled by Xcode or run on iOS.
- On Android, switching the active host retires the target pool socket before building the new main socket so each host never has two sockets. That creates a real `pairedClients=0` window on the bridge, which can withdraw open approval claims until the new socket pairs (risk verified by code reading, not on a device).
- Scheduled tasks require the host `schedule` domain, which default web profiles often leave unmounted (`schedule-unavailable`). Bridge and `Server/go` code for relay forwarding of whitelisted push metadata is delivered, but the deployed account-relay version and real end-to-end APNs/FCM delivery through it are not verified in this round. If a delivered notification lacks an exact `approvalId`, approval buttons still fail closed and banner taps only open the session.
- App Store distribution of the official app excludes the EU. This does not affect the license of the source code.

## Documentation

Documents under `docs/`, `Server/` and `discord/` and the decision records are in Chinese; the two platform guides are in English. The [documentation index](docs/README.md) lists everything.

| Document | Language | Contents |
| --- | --- | --- |
| [`ios/README.md`](ios/README.md) | English | iOS build, signing, pairing, launch arguments and measurement lanes |
| [`android/README.md`](android/README.md) | English | Android build, multi-host pairing, notifications and releases |
| [`docs/protocol-v1.md`](docs/protocol-v1.md) | Chinese | Frozen wire specification: envelopes, methods, topics, errors, pairing and extensions |
| [`docs/FEATURES.md`](docs/FEATURES.md) | Chinese | Feature behavior in detail |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Chinese | System planes, protocol core, security and services |
| [`docs/android-architecture.md`](docs/android-architecture.md) | Chinese | Android domains, recovery and security boundaries |
| [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) | Chinese | Toolchain, build lanes, device verification and gates |
| [`docs/account-and-subscription.md`](docs/account-and-subscription.md) | Chinese | Account, subscription and entitlement contract |
| [`Server/README.md`](Server/README.md) | Chinese | Service overview, deployment and security model |
| [`Server/go/README.md`](Server/go/README.md) | Chinese | Endpoints, environment variables and relay admission |
| [`docs/legal/README.md`](docs/legal/README.md) | Chinese | Source of the legal pages and what an operator must fill in |
| [`formal/REPORT.md`](formal/REPORT.md) | Chinese | Models, counterexamples and their fixes |

## Contributing

- Run `make check` before submitting. Also run `make android-test` for `android/`, `go test ./...` for `Server/go`, and `node --test discord/test/ discord/bot/test/` for `discord/`.
- Keep both clients free of Tailscale and other VPN or transport frameworks; they speak plain WebSocket.
- Never commit credentials, signing keys, pairing tokens, `google-services.json` or anything under `docs/evidence/`.
- Record non-trivial decisions under `.agents/notes/`, following [its README](.agents/notes/README.md).

## License

Apache License 2.0; see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). Copyright 2026 zhu1090093659. Third-party libraries keep their own licenses.
