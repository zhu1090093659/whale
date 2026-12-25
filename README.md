# Whale

English | [简体中文](README.zh-CN.md)

Whale is an open-source mobile remote client for **DeepSeek Harness (DSH)**. It connects a phone to a DSH host over Protocol v1 (JSON frames over WebSocket), so you can follow agent sessions, answer questions and approvals, steer models and reasoning effort, and coordinate multi-agent work from a phone. Whale is a remote control, not an on-device agent runtime: models, tools, and code execution stay on the host.

The iOS client lives in [`ios/`](ios/) and the native Android client lives in [`android/`](android/). Both implement Protocol v1 with the same frame envelope, pairing flow, and WebSocket path (`/ios/v1`, kept unchanged for wire compatibility). Android uses Kotlin, Jetpack Compose, and Android 12+ (API 31).

## Platform status

| Component | Location | Stack | Status |
|---|---|---|---|
| iOS / iPadOS client | [`ios/`](ios/) | SwiftUI + `RemoteKit` Swift package, iOS 26.0+ deployment target | Implemented; verified on physical iPhone hardware |
| Android client | [`android/`](android/) | Kotlin + Jetpack Compose / Material 3, Android 12+ (API 31) | Source implemented; build and device verification still required |
| Protocol v1 | [`docs/protocol-v1.md`](docs/protocol-v1.md) | WebSocket (`GET /ios/v1`), JSON text frames, max 10 MiB per frame | Frozen wire specification |
| Account & relay services | [`Server/`](Server/) | Go 1.23 (`net/http` + SQLite via `modernc.org/sqlite`) | Implemented (optional for direct host pairing) |

## Core capabilities

**Protocol-level capabilities (platform-independent):**

- **Live sessions and streaming:** per-connection sequence tracking and gap detection (`SeqTracker`), reconnect backoff and snapshot catch-up, streaming token rendering, collapsible reasoning blocks with duration, syntax-highlighted code, GFM tables, and structured tool cards for arguments, diffs, and search results.
- **Human-in-the-loop control:** interactive question cards (single-choice, multi-choice, free-form text, or skip) and tool approval cards with one-time settlement and replay prevention; mid-session model and reasoning-effort switching; task interruption, follow-up queueing, and paged history.
- **Multi-agent orchestration:** subagent nested threads, roster grouping by workspace and run state, Squads directory and dispatch, and a five-column Kanban task board with schedules and hierarchical subtasks.
- **Team collaboration:** Team Hub public and private channels, `@` mentions, a unified actionable inbox, and issue tracking mirrored with Kanban tasks.
- **Controlled micro-frontends (`ui.v1`):** agents can present self-contained interactive cards rendered in a sandboxed web view (`WKWebView` on iOS) with restricted network/navigation policy, message bridging back to the host as tool results, one-time read-only receipts after submission, and viewport-based instance pooling.
- **Device pairing and security:** one-time bootstrap tokens minted on the host's loopback interface (30-second lifetime), P-256 challenge-response pairing (`pair.begin` → sign nonce → `pair.finish`) backed by the Secure Enclave when available, Keychain storage for device credentials, and an optional zero-knowledge cloud pairing vault (AES-GCM encrypted on device).

**Platform integrations:** iOS provides Live Activities, WidgetKit, Control Center controls, Siri/App Shortcuts, Share Extension, and APNs. Android provides ongoing session notifications, notification actions for live cards, Glance widgets, app shortcuts, share drafts, CameraX/ML Kit QR pairing, FCM, Google Play Billing, and a CSP-hardened WebView for `ui.v1`.

## Repository layout

```text
ios/                  iOS client: SwiftUI app, widgets, share extension, RemoteKit Swift package, project.yml
android/              Android client: Compose app, protocol/session/orchestration/account domains, widgets and notifications
Server/               Optional backend services:
  go/                 Go module with cmd/accountservice and cmd/relayservice
  migrations/         SQLite schema migrations
docs/                 Protocol, architecture, feature, account, and legal specs (mostly Chinese)
formal/               TLA+ and Z3 models and verification report
scripts/              Offline repo gates, host/relay probes, benchmarks, and device helpers
discord/              Maintainer-run Discord community bot (Node.js ops tooling, not part of the app)
.agents/notes/        Per-change decision records (Chinese)
Makefile              Unified entry point for local tasks (make help)
LICENSE, NOTICE       Apache License 2.0 and copyright attribution
```

Raw device logs and screenshots (`docs/evidence/`) are local-only acceptance evidence, are excluded via `.gitignore`, and are intentionally not published.

## Connecting to a DSH host

The host-side bridge is **not** in this repository. It ships as `dsh-remote-bridge` in the DSH host plugin ecosystem ([`dsh-web`](https://github.com/zhu1090093659/dsh-web), package path `packages/dsh-remote-bridge`).

1. **Origin:** In Whale, set the host origin that is reachable from the phone (LAN address, tunnel, or relay, e.g. `ws://<host>:<port>` or `wss://<relay>`). Enter the origin only — the client appends `/ios/v1` itself.
2. **Mint a bootstrap token on the host machine:** `GET /remote-bridge/pair/token` is restricted to loopback clients with a loopback `Host` header, so it must be requested on the host itself (for example `curl -s http://127.0.0.1:<port>/remote-bridge/pair/token`, not through a public tunnel). The returned token lasts 30 seconds and is consumed on first use.
3. **Pair:** Enter the origin and paste the token / bootstrap JSON, or scan a QR code carrying them. Pairing runs `pair.begin` → P-256 signature over the decoded nonce → `pair.finish`, and stores the issued device token in platform secure storage (Keychain on iOS, Android Keystore-wrapped storage on Android).

Direct WebSocket pairing to your own DSH host does **not** require running the Go account server. The account/relay services in `Server/` are needed for cloud account sign-in (Apple / GitHub), cross-device encrypted pairing-vault sync, APNs/FCM relay credentials, App Store/Google Play subscription entitlements, and self-hosted relay grants.

## Build and test

`make help` lists the repository task entry points. Most local gates run offline on macOS without a device or simulator.

### Offline checks (recommended first run)

Prerequisites: macOS with Xcode 27.1 (Swift 6 toolchain; iOS 26.0+ SDK) for Swift tests, plus Node.js 20+ and Python 3 for scripts.

```sh
make check        # make structure + make test + make alignment
make test         # cd ios && xcrun swift test (RemoteKitTests on macOS; no simulator needed)
make bench        # release-mode RemoteKitBench microbenchmarks
```

### iOS app build and signing

The generated `ios/Whale.xcodeproj` is committed, so XcodeGen is **not** required for ordinary builds. Install `xcodegen` only if you modify `ios/project.yml` and want to regenerate the project (`cd ios && xcodegen generate`). SwiftPM fetches the third-party packages declared in `project.yml` (`swift-markdown-ui`, `iconoir-swift`) and builds the local `RemoteKit` package.

**Unsigned compile check (no Apple Developer account required):**

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale \
  -sdk iphoneos -destination 'generic/platform=iOS' -configuration Debug \
  CODE_SIGNING_ALLOWED=NO build
```

**Signed build on your own device:** `ios/project.yml` defaults to the original maintainer's App IDs (`dev.dsh.Whale`, `dev.dsh.Whale.WhaleWidgets`, `dev.dsh.Whale.WhaleShare`), App Group `group.dev.dsh.Whale`, and examples use team `P7595YVTRB`. Apple does not allow another team to register already-owned bundle IDs, so to sign with your own Apple Developer account:

1. Replace the bundle IDs in `ios/project.yml` (`bundleIdPrefix` and the three `PRODUCT_BUNDLE_IDENTIFIER` values) with identifiers under your own domain.
2. Replace `group.dev.dsh.Whale` with an App Group ID registered under your own team in the three entitlements files (`ios/App/Whale.entitlements`, `ios/Widgets/WhaleWidgets.entitlements`, `ios/ShareExtension/WhaleShare.entitlements`) and in `ios/Sources/RemoteKit/SharedSnapshot.swift`.
3. Regenerate the project (`cd ios && xcodegen generate`) and register the App Group in your Apple Developer portal — Xcode's automatic signing creates App IDs and provisioning profiles, but does not create App Group identifiers (details in [`ios/README.md`](ios/README.md)).
4. Build and install:

   ```sh
   cd ios
   xcodebuild -project Whale.xcodeproj -scheme Whale \
     -sdk iphoneos -destination 'generic/platform=iOS' \
     -configuration Debug -derivedDataPath build/dd-foundation \
     DEVELOPMENT_TEAM=<your_team_id> CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates build
   ```

Push notifications (APNs), Sign in with Apple, and in-app purchases additionally require your own App Store Connect app, APNs key, and matching backend configuration.

### Android build and tests

Prerequisites: JDK 17 and Android SDK 35. The Gradle wrapper is committed; no Android Studio project generation step is needed.

```sh
make android-test   # JVM unit tests for protocol, session, orchestration, account and Team domains
make android-build  # assemble the Debug APK
```

`android/app/google-services.json` is intentionally ignored. When it is present, the optional Google Services plugin enables FCM resource generation; without it the app still compiles and remote push is reported as unconfigured. Play purchase verification and Pub/Sub notifications require the server settings in [`docs/account-and-subscription.md`](docs/account-and-subscription.md).

Pushes to `main` that touch `android/` publish a signed APK under [Releases](https://github.com/zhu1090093659/whale/releases) as a pre-release; see [android/README.md](android/README.md#releases) for signing and versioning.

### Backend services (`Server/`)

Go 1.23+ is required. No CGO or external web framework is used (`CGO_ENABLED=0` static builds).

```sh
cd Server/go
go vet ./...
go test ./...
CGO_ENABLED=0 go build -trimpath -o account-service ./cmd/accountservice
CGO_ENABLED=0 go build -trimpath -o relay-service ./cmd/relayservice
```

`accountservice` requires `DATABASE_PATH` and `APPLE_BUNDLE_ID` to start (defaults: `HOST=127.0.0.1`, `PORT=8787`); all credentials and optional providers are supplied via environment variables (see [`Server/go/README.md`](Server/go/README.md)). Legal pages served at `/legal/privacy` and `/legal/terms` render `docs/legal/*.md` and substitute `{{CONTACT_EMAIL}}` from the `CONTACT_EMAIL` environment variable. If you operate a public deployment, review [`docs/legal/README.md`](docs/legal/README.md): the legal text also contains operator fields marked `待填` (legal entity name, address, jurisdiction, etc.) that you must complete for your own entity.

### Formal models and community bot

- `formal/` holds TLA+ and Z3 models plus `bash formal/run.sh`. The script needs Java 21 (`openjdk@21`), `tla2tools.jar`, and a Python environment with `z3-solver`; `JAVA`, `TLA_JAR`, `PYTHON`, and `STATES_ROOT` can be overridden via environment variables (defaults point to the maintainer's local `/tmp/formal-tools` and Homebrew paths). See [`formal/REPORT.md`](formal/REPORT.md).
- `discord/` is maintainer-only community operations tooling. Its tests run offline with `node --test discord/test/ discord/bot/test/`; running the bot requires your own Discord token placed outside the repository.

## Documentation

Most specifications under `docs/` and all decision records under `.agents/notes/` are written in Chinese; `README.md` and `ios/README.md` are in English.

| Document | Language | Contents |
|---|---|---|
| [`docs/protocol-v1.md`](docs/protocol-v1.md) | Chinese | Frozen Protocol v1 wire specification: envelopes, methods, topics, errors, pairing, capability negotiation, and extensions |
| [`ios/README.md`](ios/README.md) | English | iOS module layout, XcodeGen and signing details, App Groups, pairing, debug launch driver, measurement lanes |
| [`android/README.md`](android/README.md) | English | Android module layout, build/test commands, FCM and Play setup |
| [`docs/android-architecture.md`](docs/android-architecture.md) | Chinese | Android domain boundaries, security and system integration decisions |
| [`Server/go/README.md`](Server/go/README.md) | Chinese | Go account and relay service reference: endpoints, environment variables, rate limits, relay admission |
| [`Server/README.md`](Server/README.md) | Chinese | Backend service overview, build commands, and deployment notes |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Chinese | Three-plane architecture (direct control, relay plane, account/management plane) and security boundaries |
| [`docs/FEATURES.md`](docs/FEATURES.md) | Chinese | Feature behavior and interaction specification |
| [`docs/account-and-subscription.md`](docs/account-and-subscription.md) | Chinese | Account, subscription, and entitlement contract |
| [`docs/legal/README.md`](docs/legal/README.md) | Chinese | Privacy policy and terms-of-service source notes and operator checklist |
| [`formal/REPORT.md`](formal/REPORT.md) | Chinese | Formal verification models, counterexamples, and fix verification report |

Note: some historical documents under `docs/` describe earlier build lanes or the retired root Tailscale measurement package (`Package.swift`, removed in `79d9334`). For current build commands, trust this README, `ios/README.md`, `Server/go/README.md`, and `make help`.

## Roadmap

- **Android verification:** the native source is present; run the full Gradle/JVM gates and physical-device UI, pairing, FCM and Play acceptance before a release. The external `dsh-web` bridge must implement Protocol v1 §40 for end-to-end FCM.
- **Non-goal:** running models or executing agent tools on the phone itself. Whale remains a remote controller for DSH hosts.

## Contributing

- Run `make check` before submitting changes. If you touch `Server/go`, also run `go test ./...` inside `Server/go`; if you touch `discord/`, run `node --test discord/test/ discord/bot/test/`.
- Keep both mobile clients free of Tailscale and other VPN/transport frameworks; they speak plain WebSocket protocol v1.
- Never commit credentials, `.p8` keys, pairing tokens, or `docs/evidence/` artifacts.
- Non-trivial design, process, or testing decisions are recorded under `.agents/notes/` following [`.agents/notes/README.md`](.agents/notes/README.md).

## License

Whale is licensed under the **Apache License, Version 2.0**; see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE).

Copyright 2026 zhu1090093659.

Third-party libraries fetched through SwiftPM and Go modules remain under their respective open-source licenses; refer to each dependency's repository for its license text.

App Store distribution of the official Whale app excludes the EU. That App Store distribution policy is separate from the Apache-2.0 license governing this source code.