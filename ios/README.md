# Whale for iOS · Native Remote for DeepSeek Harness (DSH)

<p align="center">
  <img src="https://img.shields.io/badge/iOS-26.0%2B-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="iOS 26.0+">
  &nbsp;
  <img src="https://img.shields.io/badge/Swift-6-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Swift 6">
  &nbsp;
  <img src="https://img.shields.io/badge/protocol-v1-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Protocol v1">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>SwiftUI client for DSH Protocol v1</strong><br>
  <em>RemoteKit Protocol Core · Secure Enclave Pairing · Live Activities and Widgets · Team Hub</em>
</p>

The iOS client drives a DeepSeek Harness (DSH) host through the Protocol v1 bridge. It is a remote control and nothing else: the phone runs no model and executes no tool, and everything it does on the wire is a frame in its own log.

- **Plain WebSocket only:** the app speaks `URLSessionWebSocketTask` and must not link Tailscale, a VPN or any other transport framework.
- **A core that tests without a phone:** `RemoteKit` holds the protocol, state and pairing logic and runs under `swift test` on a Mac.
- **Availability without keep-alive:** the app declares no `UIBackgroundModes`. iOS reclaims the socket, the watchdog notices, and the client redials and fetches a new baseline.

The wire format is specified in [`docs/protocol-v1.md`](../docs/protocol-v1.md) (Chinese). A closed-loop transcript, byte accounting and a suspension test are in [`docs/ios-m2-evidence.md`](../docs/ios-m2-evidence.md).

## What It Does

- **Sessions**: roster, streaming transcript, tool cards, approvals, questions, forks and history, with a composer for image and staged-file attachments, `@` file references, host message-queue editing, global search, permission mode, model and thinking effort. Outbox prompts keep a stable `requestId` and are claimed by `user-message.optimisticId`; pending accepted-but-not-yet-echoed prompts survive snapshot resets and reconcile against `session.queue` when `queue.v1` is served.
- **Boards and agents**: the task board with schedules and subtasks, squads, member runs and subagent threads. Model options read top-level `catalog` with `verification.catalog` fallback, picking only a model preserves the card's effort pin, and explicit model-selection refusals surface as failed executions (`model-selection-failed`) instead of silently falling back.
- **Interactive cards**: `ui.v1` pages in a pooled, sandboxed `WKWebView`.
- **Several hosts**: a host ledger with separate Keychain credentials and caches, an encrypted pairing vault, a foreground pool aggregating non-active hosts, exact-`aid` push action reconciliation, per-host `push.prefs` sync, and separate local Forget vs remote `devices.revoke`.
- **Personal standalone relay** (protocol v1 §46): strict `relay=standalone-v1` codes with canonical WSS `publicOrigin`, 16-byte `routeId`, optional IP-only TLS `pin` and private LAN hint; explicit pre-pair confirmation on an isolated socket, device-token AEAD verification and host/device identity-conflict protection before touching Keychain or the host ledger. Route header `X-Whale-Route` is sent only to the bound relay origin; redirects, paid announcements/grants and official fallback are forbidden; text AEAD runs on every path, and uplink `relay.schedule.v1` negotiated per connection packetizes large frames through a single fragment stream with weighted fair scheduling. Diagnostics (Connection & diagnostics) shows the configured relay and current transport separately.
- **System surfaces**: Live Activities, widgets, a Control Center control, App Intents, a share extension and APNs.
- **Team Hub**: inbox, issues, reviews and mentions; see [Team Collaboration](#team-collaboration).

## Build and Sign

Building needs macOS with Xcode 27.1. `Whale.xcodeproj` is generated from `project.yml` and committed, so XcodeGen is needed only after changing `project.yml`. Do not edit the project by hand.

### Compile Without an Apple Account

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale \
  -sdk iphoneos -destination 'generic/platform=iOS' -configuration Debug \
  CODE_SIGNING_ALLOWED=NO build
```

This proves that the code compiles for a device. The result cannot be installed.

### Build and Install on a Device

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale \
  -sdk iphoneos -destination 'generic/platform=iOS' \
  -configuration Debug -derivedDataPath build/dd-foundation \
  DEVELOPMENT_TEAM=<team id> CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates \
  build
xcrun devicectl device install app --device <UDID> \
  build/dd-foundation/Build/Products/Debug-iphoneos/Whale.app
```

Each lane keeps its own derived-data directory: `build/dd-foundation` for builds run by hand and `build/dd-measure` for `make measure-device`. Sharing one would let an unsigned probe replace the app that the measuring lane is about to install.

### Sign With Your Own Apple Account

`project.yml` carries the maintainer's identifiers (`dev.dsh.Whale`, `dev.dsh.Whale.WhaleWidgets`, `dev.dsh.Whale.WhaleShare`, App Group `group.dev.dsh.Whale`, team `P7595YVTRB`). Apple does not let another team register them, so replace them first:

1. Change `bundleIdPrefix` and the three `PRODUCT_BUNDLE_IDENTIFIER` values in `ios/project.yml` to identifiers under your own domain.
2. Change `group.dev.dsh.Whale` to your App Group in `App/Whale.entitlements`, `Widgets/WhaleWidgets.entitlements`, `ShareExtension/WhaleShare.entitlements` and `Sources/RemoteKit/SharedSnapshot.swift`.
3. Run `cd ios && xcodegen generate`, then register the App Group as described below.
4. Build with your own `DEVELOPMENT_TEAM`.

APNs, Sign in with Apple and in-app purchases also need your own App Store Connect app, APNs key and server configuration.

### What Automatic Signing Creates

The app needs concrete App IDs for its App Group, push entitlement and two extensions, so a wildcard profile cannot sign it and `-allowProvisioningUpdates` is required. The build touches only these objects:

| Object | What the build creates or updates |
| --- | --- |
| App ID `dev.dsh.Whale` | Push Notifications and App Groups capabilities |
| App ID `dev.dsh.Whale.WhaleWidgets` | App Groups capability |
| App ID `dev.dsh.Whale.WhaleShare` | App Groups capability |
| Profiles | one team provisioning profile per App ID, valid for one year, with this Mac's development certificate and the test device |

Capabilities are recorded by `options.postGenCommand` in `project.yml`, because XcodeGen cannot express `TargetAttributes.SystemCapabilities` itself. Regenerating the project writes them again.

### Register the App Group

`xcodebuild` registers App IDs, capabilities, devices and profiles, but not App Groups. Until the group exists, the build stops at:

```text
error: Provisioning profile "iOS Team Provisioning Profile: dev.dsh.Whale" doesn't
match the entitlements file's value for the com.apple.security.application-groups
entitlement. (in target 'Whale' from project 'Whale')
```

1. Open <https://developer.apple.com/account/resources/identifiers/list/applicationGroup>, choose **+** → **App Groups**, enter `group.dev.dsh.Whale` and select **Register**.
2. For each of the three App IDs, enable **App Groups**, tick the group and save. The Signing & Capabilities pane in Xcode offers the same edit and reissues the profile.

Removing the group from the entitlements is not a workaround: `SharedSnapshotStore` would throw `containerUnavailable` on every write and both extensions would have nothing to read. See the [decision record](../.agents/notes/implemented/architecture/2026-10-21-signing-capabilities-and-wildcard.md).

### Simulator Builds

A simulator build must stay signed. With `CODE_SIGNING_ALLOWED=NO` the app has no entitlements and cannot read its own pairing credential from the Keychain.

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale -sdk iphonesimulator \
  -destination 'id=<simulator id>' -configuration Debug \
  -derivedDataPath build/dd-sim-signed build
```

The maintainers accept changes on a physical iPhone 17 and keep no simulator, so simulator results are not acceptance evidence for this repository.

## Pairing

The origin is a setting, because the same app has to reach a relay and a loopback host. Enter the origin only; the client appends `/ios/v1`. It is remembered in `UserDefaults`, while the device token lives in the Keychain.

The bootstrap-token endpoint answers only loopback requests, so a phone can never mint its own token. Show a pairing code on the host under **Settings → Remote Connection**, or request a token there and carry it over:

```sh
curl -s http://127.0.0.1:<port>/remote-bridge/pair/token
```

The token lives 30 seconds and is spent by the first attempt. The app accepts the token itself, the endpoint's JSON, or a QR code carrying either. Pairing runs `pair.begin`, signs the decoded nonce with P-256, then calls `pair.finish`.

The signing key lives in the Secure Enclave when the device has one, and in software otherwise. The pairing screen and the log both say which one was used.

## Architecture

```text
ios/
  Package.swift               RemoteKit: the protocol core, testable without a device
  Sources/RemoteKit/
    ProtocolV1.swift          method/topic/error-code constants, transcribed from the host
    Envelope.swift            the frame codec, including the 10 MiB frame ceiling
    JSONValue.swift           arbitrary JSON, with integers kept exact
    SeqTracker.swift          per-connection gap detection
    ReconnectPolicy.swift     backoff curve and LinkState
    BridgeClient.swift        the WebSocket, request correlation, reconnect loop, watchdog
    SecretStore.swift         the Data Protection Keychain
    DeviceIdentity.swift      Secure Enclave P-256, or a software P-256 fallback
    Pairing.swift             pair.begin/pair.finish, and bootstrap-token parsing
    SessionStore.swift        app state: roster, transcript, send, interrupt, approvals
    BoardModels.swift         the board's task, schedule, execution and acceptance shape
    BoardSchedule.swift       the three schedule presets and the cron fields they become
    BoardAction.swift         board writes as the host's JSON, and the idempotency key
    BoardRules.swift          the permission cap and catalog-only model/effort picks
    BoardStore.swift          board state: snapshot, lag refetch, FIFO-serialized optimistic writes
    QueueModel.swift          queue.v1 / queue.edit.v1 items and host inbox reconciliation
    SearchModel.swift         search.v1 global search paging and index-availability state
    ComposerReference.swift   session.fileReferences @-token grammar and mention formatting
    ComposerReconcile.swift   optimisticId claim and snapshot preservation of pending prompts
    DraftPersistence.swift    per-(host, session) draft storage and pruning
    FileBrowser.swift         read-only files.* tree, version-checked text and hex preview
    TerminalOps.swift         terminal.v1 attach/input/detach/close and ANSI screen model
    ScheduleOps.swift         schedule.v1 CRUD, expectedUpdatedAt CAS and history paging
    JobOutput.swift           jobs.output byte-offset merge and UTF-8 boundary handling
    DiagnosticsOps.swift      host.readiness, diagnostics.link, plugins.list, devices.* models
    HostAggregation.swift     cross-host pending-item aggregation and HostDeepLink
    HostAggregationStore.swift foreground pool of non-active BridgeClient links and switch handoff
    HostReadinessGate.swift   LongRunReadinessGate preflight over host.readiness
    Jobs.swift                jobs.v1: one scope's JobView list, and the fold behind it
    JobsFixture.swift         DEBUG only: a miniature jobs host, for the sheet and the tests
    Squads.swift              squads.v1 (§27): the squad, member and run shapes, the store behind
                              the Squads tab, and the two run writes it exposes
    WorkItems.swift           the one-card join the three lenses read: a mirror card and its hub
                              issue are one item; derived only, nothing fetched or decoded
    Transcript.swift          transcript and snapshot rendering
    SubagentThread.swift      a spawned agent's thread: its rows, its anchored card, its subscription
    ThreadFixture.swift       DEBUG only: one real probe run, byte for byte, for the thread screen
    EventLog.swift            frame-and-timing log plus byte accounting
    DeepLink.swift            the whale:// vocabulary: five routes, parsed once, tested on a Mac
    SharedSnapshot.swift      the app-group file the extensions read: states only, atomic write
    Shortcuts.swift           what a Shortcut/Siri/Spotlight entry point decides, without a socket
    SessionActivity.swift     the Live Activity's attributes and the pure state reducer
    PushRegistration.swift    §28's request shape and the capability gate in front of it
    TeamHub/TeamHubWire.swift     team-hub's vocabulary: members, issues, comments, questions,
                                  activity, tokens, the four push categories
    TeamHub/TeamHubClient.swift   one method per member route, §1's version header, the error table
    TeamHub/TeamHubAuth.swift     PKCE, the dual-token pair in one Keychain record, one refresh per 401
    TeamHub/TeamHubChannel.swift  §9's frames, the sequence cursor, the resume handshake
    TeamHub/TeamHubStore.swift    the inbox, the issue list, one issue's threads, and §6/§8's rules
  Tests/RemoteKitTests/       protocol and domain tests, plus opt-in live-bridge integration tests
  App/                        the SwiftUI target
  App/Intents/                six App Intents, the Siri phrase book, Spotlight entities
  App/Team/                   the Team tab (what a person owes, and the people), the hub
                              connection panel, one card's page with its Team and Execution
                              zones, the create sheet, and the DEBUG fixture that stands in for a hub
  App/WorkCardRow.swift       the one row a work item has in every lens, and the join's App seam
  App/SquadsTabView.swift     the Squads tab: squads, then the team agents no squad here defines
  App/PushRegistrar.swift     permission, APNs token, push.register, tap -> whale:// link; the
                              same token is registered with team-hub and its taps open an issue
  App/ActivityDriver.swift    starts, updates and ends the Live Activity; never draws one
  Widgets/                    the WhaleWidgets extension: lock screen, home screen,
                              control centre, and the Live Activity UI (Dynamic Island)
  ShareExtension/             the WhaleShare extension: writes a draft into the app group and
                              hands over with whale://send?draft=<id>; never sends by itself
  project.yml                 source of truth for Whale.xcodeproj
  Whale.xcodeproj/        generated and committed, so no XcodeGen is needed to build
```

## Test and Measure

### Unit Tests

```sh
cd ios && xcrun swift test
```

Live integration tests are skipped unless a bridge is named, because they depend on a running host:

```sh
BRIDGE_IT_BASE=http://127.0.0.1:19395 xcrun swift test --filter LiveBridge
```

### Launch Arguments

A 30-second token cannot be typed reproducibly, and some states are hard to reach by hand, so DEBUG builds read launch arguments. `-WhaleOrigin` works in every build; the rest are compiled out of a release build.

| Argument | Effect |
| --- | --- |
| `-WhaleOrigin <origin>` | use this host origin |
| `-WhaleBootstrapToken <token>` | pair once the link is live |
| `-WhaleTab <tab>` | open on `sessions`, `tasks`, `agents`, `team` or `settings` |
| `-WhaleSearch <text>` | start with a roster search |
| `-WhaleBoardOpen <task id>` | open one board card |
| `-WhaleOpenURL <url>` | handle a link as if a notification had been tapped |
| `-WhaleOpenScanner 1`, `-WhaleOpenLog 1`, `-WhaleStatus 1` | open the scanner, the log or the status sheet |
| `-WhaleSeedHosts <n>`, `-WhaleStaleHost 1`, `-WhaleSwitchHosts 1` | seed or switch fixture hosts for the multi-host screens |
| `-WhaleJobsFixture session\|unowned\|empty\|unsupported` | answer `jobs.list` from a miniature host |
| `-WhaleUsageFixture full\|nowindow\|nobalance\|legacy` | answer usage reads from a fixture |

Pass app arguments after `--`, because `devicectl` would otherwise parse them as its own options:

```sh
xcrun devicectl device process launch --console --device <UDID> --terminate-existing -- \
  dev.dsh.Whale -WhaleOrigin "$ORIGIN" -WhaleBootstrapToken "$TOKEN"
```

### Reading the Log

The app writes `Documents/dsh-remote-<date>-<epoch>.txt` and mirrors it to stdout, which is how a device run is watched:

```sh
xcrun devicectl device process launch --console --device <UDID> dev.dsh.Whale
```

Every line carries an absolute ISO stamp and a session-relative offset. `SEND` and `RECV` lines carry the byte count, the request id or event `seq`, and a bounded copy of the frame body. `STAT` lines carry traffic totals, and the app writes one before going to the background.

### Device Measurement (`make measure-device`)

One command builds the app, installs it on the iPhone 17, launches it, captures the console and prints a measurement card through [`scripts/measure-card.py`](../scripts/measure-card.py).

```sh
SESSION=<session id> make measure-device                       # open this session, reuse the stored device token
PAIR=1 make measure-device                                     # fetch a one-time token first, then launch
PARSE_ONLY=docs/evidence/raw/<...>.log make measure-device     # parse an existing log, no device
```

The device is fixed to that iPhone 17. `SESSION` is handed to the app as `-WhaleOpenURL whale://session/<id>`; leave it empty to open a session on the phone yourself during the capture. A card needs one opened session, and no launch argument sends a prompt. When pairing with `PAIR=1`, the session may open before pairing completes, so pair first and measure in a second run. `ORIGIN=` overrides the default relay origin, and `CAPTURE_SECONDS` defaults to 120. A run leaves the console log, the card and the build output under `docs/evidence/raw/`. A token fetched with `PAIR=1` never reaches the log, the card or the terminal.

Every number on the card comes from one of six token families. If a required family is missing, the command exits with an error and names it instead of printing zero. The watchdog is optional, because a healthy run never drops its link:

| Family | Log line | Card fields |
| --- | --- | --- |
| Handshake | `LINK hello ok ... dial=<int>ms hello=<int>ms` | dial / hello |
| First usable | `LINK state=live +<s.sss>s` | time to usable |
| Request round trip | `RECV bytes=<N> res id=<K> ok=<B> ... rtt=<int>ms req=<int>B res=<int>B` | each rtt sample, median, p90, bytes both ways |
| Watchdog | `LINK watchdog: no frame for <s.s>s, dropping the socket since=<s.s>s` | detection delay |
| Reconnect alignment | `SYNC aligning start (<reason>)` / `SYNC aligned (<reason>) in <int>ms` | alignment time |
| Baseline fetch | `SYNC snapshot(<reason>) ... fetch=<int>ms` | fetch time |

The watchdog needs 20 idle seconds and a reconnect sample needs a real drop. `python3 scripts/measure-card.py --self-check` verifies the parser against [a token-only fixture](../scripts/fixtures/measure-device-fixture.log) without a device. Cards contain counts and bytes only, but the raw log is the device console as written, so redact it before quoting.

### Protocol Measurement (`make probe-relay`)

This lane samples the protocol itself against a configurable origin: transport setup, `hello`, `session.list`, `session.titles` for the first 20 ids, and `session.snapshot` for the three most recently updated sessions.

```sh
make probe-relay                                      # default: the relay origin
PROBE_ORIGIN=http://127.0.0.1:49443 make probe-relay  # comparison: loopback
PROBE_N=9 make probe-relay                            # sample count, default 5
```

| Token | Meaning | Where |
| --- | --- | --- |
| `dial` | time to open the socket: DNS, TCP, TLS and upgrade together | transport setup |
| `hello` | round trip of `hello` | hello |
| `rtt` / `req` / `res` | method round trip, request bytes, response bytes | `session.list`, `session.titles` |
| `fetch` / `req` / `res` / `turns` | baseline round trip, request bytes, response bytes, number of turns | `session.snapshot` |

- Every raw sample is printed with the median and nearest-rank p90, computed the same way as the device card. Bytes are UTF-8 frame text without WebSocket headers.
- The probe declares `frame.deflate.v1`, so it reports wire bytes and decompressed bytes separately. A host without that capability shows text frames only and a ratio of 100%.
- One-time tokens are issued on loopback only. When the origin refuses, the probe asks `PROBE_TOKEN_ORIGIN` (default `http://127.0.0.1:49443`) and the card names which one answered. Tokens, titles, prompts and frame bodies are never printed.
- A failed method or missing value ends the run with a non-zero exit code and a reason such as `hello-rejected`, `pairing-failed` or `missing-updatedAt`.

### Benchmarks and Signposts

`make bench` runs `RemoteKitBench` in release mode: protocol round trips, sequence tracking and reconnect policy, without any UI. For UI work, DEBUG builds emit two `os_signpost` intervals under subsystem `dev.dsh.whale.session`, category `frame`: `stream-flush` for each buffered flush and `history-prepend` for each older page inserted.

## Team Collaboration

The app is also a member's entrance to Team Hub, a cloud service with its own authority: issues, assignments, reviews and questions. It is specified in `team-hub/PROTOCOL.md` in the `dsh-web` repository, plus addendum A1 for the member routes.

- **Sign-in**: set the hub's origin, then connect with your Whale account. The account service issues a five-minute ES256 assertion (`POST /v1/auth/assertion`) and the hub exchanges it at `POST /auth/account`. The account token itself never reaches the hub; an account that no member has bound is answered with `409 NOT_LINKED`.
- **GitHub**: an optional second entry through PKCE and `ASWebAuthenticationSession`, returning on `whale://auth/callback`. It appears only in a build with an OAuth App. Either way the token pair is kept in its own Keychain item and refreshes itself.
- **Inbox**: issues assigned to you, reviews waiting for you, questions addressed to you and unread mentions, from one `GET .../inbox` answer. The socket only asks for a re-read.
- **Issues**: filtered lists, comments, a paged activity stream and open questions. Create an issue with an assignee and a reviewer; an agent whose host is offline can still be chosen, and the card waits for that machine.
- **Reviews and answers**: approve, or send back with rework instructions that become the message the host gives the agent. For questions, the first answer wins and a later one says so.
- **Push**: the APNs token is registered with the hub as well as the bridge, and a tapped team notification opens its issue.

Nothing here changes how the phone reaches your own host, and tool approvals never enter the hub.

## Agent Operations and Composer Extensions (minor 23)

All minor 23 features reuse the existing paired `BridgeClient` WebSocket on `/ios/v1` (`PROTO=1`); no second control socket is opened for an operations sheet, and Tailscale/VPN frameworks remain unlinked. Capabilities are declared in `ProtocolV1.clientCapabilities` and checked against `hello.r.capabilities`. An undeclared capability sends zero calls (the bridge itself answers `unknown-method` before `unpaired` and before touching host state). Runtime `unknown-method` or domain `*-unavailable` codes mark only that domain unavailable.

- **Jobs**: `jobs.output` pages by exact byte cursor (`from`/`next`) with overlap merging and UTF-8 boundary protection; lossy gaps are surfaced. `jobs.kill` requires a `sessionId` and is sent once after confirmation, never blind-retried.
- **Schedules**: `ScheduleOps` covers all nine `schedule.*` methods (`snake_case` timing input, camelCase record parsing). Updates, pauses/resumes and deletes carry `expectedUpdatedAt`; conflicts are recognized both from RPC error codes and success bodies (`schedule_conflict`), reloaded via `schedule.view`, and reapplied only on explicit user action. `schedule.changed` and reconnects trigger debounced silent refreshes. Default web profiles often do not mount `schedule`; that domain then reports `schedule-unavailable` without affecting others.
- **Workspace tools**: select a session from Settings → Agent & host operations for files, terminals or background jobs, or choose unowned jobs. Sessions also offer file and terminal shortcuts. The roster hides subagent runs by default; archiving can include a confirmed list of child runs. The Devices panel can expand to show every pending item and running session.
- **Read-only files**: Markdown text opens in a formatted view with a source toggle. `FileBrowser` calls only `files.list/stat/read/readBytes/search`. Text pages must match `version` and contiguous line numbers or assembly stops with a reload prompt; `workspace-file/not-text` falls back to bounded hex preview via `files.readBytes`. File text stays in memory and is never logged.
- **Terminals**: `TerminalOps` bridges host `terminalController` through `terminal.v1` (`terminal.frame` arrives only on the owning socket). The ANSI screen model handles split CSI/OSC sequences and sequence deduplication, and registers its attachment generation slot *before* awaiting `terminal.attach` so early `snapshot` frames are kept. `detach` and socket drops never kill the shell or replay input; `close` asks confirmation and kills the host process; `handBack` returns input control to the Agent. Input and screen bodies never enter `EventLog`.
- **Composer and queues**: `session.fileReferences` powers `@` path completion with quoted-path, email-exclusion and UTF-16 offset rules. Non-image files stage once via `session.fileStage` (base64 ≤ 6 MiB) and send as `files`/`{type:"file", receiptId}` receipts (at most 16; `text` optional when receipts exist). Subagent prompts refuse file receipts before upload (`invalid-args` on the bridge too). Queue view/edit/remove/steer/resume requires `queue.v1`/`queue.edit.v1`. Global search (`search.global`) treats `available:false` (index disabled) as an informational state. Drafts persist per `(hostId, sessionId)`; sending in a new thread omits attachments.
- **Subagent threads, model routing and folded messages**: subagent follow/prompt/interrupt work through host subagent addresses and `subagents/*` endpoints on minor 23 bridges (see `docs/protocol-v1.md` §43). The bridge routes subagent `session.setModel`/`session.setEffort` to `subagents/selectModelByUser` and falls back cold subagent interrupts to `subagents/interruptByUser` after lineage confirmation. Subagent messages start folded and have separate controls for reading the message and opening the other session, and tool-row context summaries (`Background jobs`, `Subagent runs`) keep their counts.
- **Non-empty `since` landing and exact Outbox reconciliation**: after `mergingBaseline`, `SessionStore` assigns `transcript = merged` before usage/cursor/outbox recomputation and `persistCache`, so `lastSeq`, marker and cached rows cannot diverge. `session.queue` reconciliation matches only non-empty item `rpcId` against Outbox `requestID` (never text), removes matched entries from memory and persisted Outbox, migrates bubbles without sending `session.prompt`, and waits for the `user-message` echo. Items without `rpcId` stay untouched.

## Multi-Host Inbox, Push and Readiness

- **Foreground pool (`HostAggregationStore`)**: the active host is served only by the main `SessionStore` and is never in the pool. Each non-active host has at most one persistent `BridgeClient` in the pool reading `session.list`, `approval.list`, `question.list` and `jobs.list` over `OpsTransport`. Automatic refresh is rate-limited (20 s minimum interval; event hints debounced 1.5 s with a 10 s minimum gap) so it never creates connect-poll-disconnect churn that would make the bridge abandon approvals (`pairedClients == 0`). Backgrounding pauses timers without promising socket keep-alive.
- **Switching with socket adoption**: `AppModel.move` brings the old active host's pool link up before stopping the main link, then adopts a live pool `BridgeClient` directly into the new main `SessionStore` (`adoptExternalLink`) without stopping or redialling the target socket. Steady state never has two sockets to the target host; only the old host briefly overlaps for at most the 6 s handoff budget.
- **Deep links and exact-`aid` notification actions**: `HostDeepLink` builds `whale://session/<id>?aid=...&hostId=...` (or `hostTag`) locally while the bridge's frozen `url` stays `whale://session/<id>`. `HostLedger` persists a unique `WhaleHostTags` mapping and rejects ambiguous `hostTag` values. `AppModel.open` switches to the target host, waits for a live link and roster confirmation, and only then delivers the `aid` to the detail page, which re-reads `approval.list`.
- **Notification decision rules (`NotificationDecisions.swift`)**: static approval buttons pair `decision` with top-level `approvalId` (or `aid`); v2 aid-embedded identifiers are also supported, and conflicting aids are refused. Missing `approvalId` fails closed — never falling back to the newest card. Settling uses an existing persistent link (main store for active host, live pool connection for non-active hosts), checks `(id, sessionId)` via `approval.list` and sends one `approval.resolve` (questions check `question.list` and send one `question.answer`). Timeouts report an uncertain outcome without retry. Unknown `dev.dsh.Whale.category.question.*` categories only navigate; `completionHandler` runs exactly once. The bridge sends `hostTag`/`approvalId`/`questionKey`/`category` on direct APNs/FCM and in its `/v1/push/relay` request, and `Server/go` forwards them through its metadata whitelist; the deployed relay version and real APNs end-to-end delivery are still unverified here. A notification that actually arrives without an exact `approvalId` still fails closed on buttons and only navigates on banner tap.
- **Per-host push registration and `push.prefs`**: `push.register` and `push.prefs` run over existing live pool links for non-active hosts and the main store for the active host. `push.prefs` sends `tier`, `mutedSessions` (at most 512, each ≤ 200 chars without control characters), `quietHours` (`enabled`, `startMinute`, `endMinute`) and `timeZone` under `push.prefs.v1`, debounced 350 ms. Settings shows per-host registration and preference-sync status.
- **Readiness and Forget vs Revoke**: `LongRunReadinessGate` runs one `host.readiness` read before long-run Intents, message-carrying `session.create` and share delivery: a non-live link or unavailable required domain blocks, push unavailability warns by default, and an old bridge without `host.ops.v1` degrades to live-link allow with a warning. Settings separates **Revoke this phone on the host** (one `devices.revoke`; both iOS revoke entry points share RemoteKit's `DeviceRevokeConfirmation.isConfirmed` rule (`body.bool("revoked") == true`): main Settings calls `AppModel.revokeCurrentPhoneOnHost()` and runs `await forgetHost` **only after `revoked:true`**, while the Paired devices sheet calls `DevicesStore.revoke(deviceID:)` (removes the row / sets `selfRevoked` only on `revoked:true`, after which `SettingsView` calls `handleSelfRevokedRemotely()`) — `revoked:false`, missing `revoked` (even with `ok:true`), timeout and disconnect all return `false` without calling `forgetHost`, clearing local pairing or auto-retrying — and handles close code `1008`) from **Forget on this phone only** (`settings-unpair`, purely local, explicitly documented as not revoking Mac access). Forgetting the last host also rebuilds the main store without stale live sockets.
- **Chinese strings**: `ios/App/zh-Hans.lproj/Localizable.strings` uses English runtime keys (Int interpolations as `%lld`, positional `%1$…` in values where order changes) and includes translations for the minor 23 model pickers, operations sheets, multi-host/revoke/readiness, approval and folded closing-message copy. English uses source literals and needs no table.
## Known Limitations

- Foldable postures and 375 pt screens cannot be shown on the one 402 pt test device, so they are recorded as unverified.
- The socket does not survive the background. Updates while the app is suspended rely on APNs and Live Activity pushes, which are best effort. Pool links are foreground-only too, so non-active host summaries can be stale while the phone is locked.
- **Unverified in this round**: this implementation was written in a Windows environment with no Swift toolchain or Xcode. The new `RemoteKit` files, app wiring, new Swift Testing suites (`HostMultiHostTests`, `OpsConsoleTests`, `SessionOpsCoreTests`, `ComposerOpsV23Tests`, `SnapshotSinceTests.incrementPersistsMergedRows`, updated `BoardStoreTests` and revoke/outbox cases) and `Localizable.strings` additions were **not compiled or run on macOS/iOS here** (only static source inspection and tree-sitter parsing were performed). None of these minor 23 / multi-host / push-action flows has physical iPhone 17 acceptance evidence. Real APNs delivery, question-category buttons and schedule domains also remain unverified on a device.
- The repository has no UI frame-time target; the signposts above need Instruments.

## License

Apache License 2.0; see [`LICENSE`](../LICENSE). App Store distribution of the official app excludes the EU, which does not affect the license of the source code.
