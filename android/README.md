# Whale for Android · Native Remote for DeepSeek Harness (DSH)

<p align="center">
  <a href="https://github.com/zhu1090093659/whale/releases"><img src="https://img.shields.io/github/v/release/zhu1090093659/whale?include_prereleases&amp;style=flat-square" alt="Release"></a>
  &nbsp;
  <a href="https://github.com/zhu1090093659/whale/actions/workflows/android.yml"><img src="https://img.shields.io/github/actions/workflow/status/zhu1090093659/whale/android.yml?branch=main&amp;style=flat-square&amp;label=android" alt="Android CI"></a>
  &nbsp;
  <img src="https://img.shields.io/badge/Android-12%2B-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Android 12+">
  &nbsp;
  <img src="https://img.shields.io/badge/protocol-v1-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Protocol v1">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>Kotlin and Jetpack Compose client for DSH Protocol v1</strong><br>
  <em>One WebSocket per Host · Keystore-Backed Pairing · Offline Start-Up Cache · Signed Releases from CI</em>
</p>

The Android client follows and controls agent sessions on a DeepSeek Harness (DSH) host. It is a protocol client, not an on-device agent: inference, tools and code execution stay on the host.

- **One connection, one source of truth:** every DSH feature shares a single `BridgeClient` WebSocket, and pages re-read the host after a reconnect instead of trusting local state.
- **Keys that cannot leave the phone:** pairing signs with a non-exportable P-256 key in the Android Keystore, and device tokens are encrypted and bound to the host they came from.
- **Shared design system:** pages are built from the components in `ui/components/`, with light and dark themes checked through rendered screenshots.

| Sessions | Task board | Task detail |
| --- | --- | --- |
| ![Whale for Android session list in the dark theme](../docs/screenshots/android/en/sessions.png) | ![Whale for Android task board on the Running column](../docs/screenshots/android/en/board.png) | ![Whale for Android task detail with pinned actions](../docs/screenshots/android/en/task.png) |

Rendered with sample data by the UI test suite, not captured on a phone.

## What It Does

- **Sessions**: grouped roster with running and waiting filters, streaming transcript, composer with model, effort and permission controls, forks, history and an outbox for unsent messages.
- **Cards**: tool approvals, questions and sandboxed `ui.v1` pages, each settled once.
- **Task board**: five swipeable columns, task detail that opens for reading with a separate edit mode, schedules, subtasks and labels.
- **Agents**: squads, members, runs and presets, plus new sessions from a preset.
- **Team**: Team Hub inbox, issues, comments and mentions over its own cloud connection.
- **Settings**: paired hosts, multi-host inbox and push/readiness pages, account, encrypted pairing vault and server addresses.
- **Operations console (minor 23)**: jobs output/kill, schedules, read-only files, interactive terminals and diagnostics/plugins/devices, gated by host capabilities.
- **Composer and board upgrades**: host message queue view/edit, global search, `@` file references, staged file attachments and serial optimistic board updates with explicit model-selection failure reporting.
- **System integration**: ongoing notifications with card actions, Glance widgets, app shortcuts, shared drafts, and offline CameraX/ZXing QR pairing.

## Install

Download the APK from [Releases](https://github.com/zhu1090093659/whale/releases) on a phone running Android 12 or newer, then allow your browser or file manager to install it. Each release lists a SHA-256 file and the signing certificate digest.

A phone that has a locally built debug app must uninstall it first, because the signing key differs. That also removes its pairing. Later releases install over each other.

Release APKs update from inside the app: Whale checks GitHub Releases automatically in the background (default on, toggle under **Settings → About → Automatic update checks**), opens a sheet with the release notes of every version between yours and the newest release, downloads the APK, verifies it and hands it to the Android package installer. Android still asks you to confirm the install and, the first time, to allow Whale under **Install unknown apps**. A debug-signed build cannot be overwritten by a release APK, so the sheet warns about it and offers browser download.

## Pairing

1. On the host, open **Settings → Remote Connection** and show a pairing code. Without the desktop page, request a token on the host's loopback interface at `/remote-bridge/pair/token`.
2. In Whale, open **Settings → Connection and pairing** and scan the code, or paste the token, JSON or URL.

Tokens last 30 seconds and work once. Enter only the origin (`wss://relay` or a private-LAN `ws://host:port`); the client appends `/ios/v1`.

**Personal standalone relay (`standalone-v1`, protocol §46).** When the host bridge runs in its explicit personal relay mode, it emits `wss://<host[:port]>/ios/v1#token=…&relay=standalone-v1&route=<routeId>` with optional `pin` (IP origins only) and `lan` hints. The Android client parses fragment fields strictly (rejecting queries, duplicate/unknown/orphan fields, unsupported versions and official domains as personal origins) and never falls back to legacy retry on malformed standalone codes. Scanning one opens a confirmation dialog showing only the public relay entry, route ID, certificate-trust mode and optional LAN hint — never the token. Cancel changes nothing; failure restores the previous host, route, ledger credentials and active session. Pairing writes ledger, encrypted per-host credential store and (when signed in) the E2E-encrypted pairing vault using the same `(relayProvider, publicOrigin, routeId, relayPin?)` group; missing/partial/unknown groups are blocked rather than downgraded. Changing an already-saved route's `deviceId` or host-key pin on re-pair, or vault adoption with conflicting device identities, is refused with an explicit prompt to verify and forget the old entry first, preserving original credentials.

## Build and Test

Building needs JDK 17 and Android SDK 35. The Gradle wrapper is committed.

```sh
cd android
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```

From the repository root, use `make android-test` and `make android-build`. They stay outside `make check`, which runs offline on macOS without an Android SDK.

`ScreenRenderTest` draws the main pages, sheets and menus with Chinese fixtures in both themes and writes PNGs to `app/build/ui-shots/`. `StandaloneScreenRenderTest` also writes `standalone-*` confirmation, diagnostics and recovery PNGs in light/dark and Chinese/English (including 320 dp width). Both only check basic drawing/semantics; layout still needs a person to look at the images, and neither is physical-device acceptance.

## Architecture

```text
core/                 Protocol v1 envelopes, raw DEFLATE, request correlation, reconnect and broadcast signals
security/             Android Keystore P-256 identity and AES-GCM credential wrapping
session/              Roster, transcript, composer, cards, outbox, deep links, drafts and Room cache
ops/                  Job output, schedule, file browser, terminal ANSI buffer, diagnostics and queue/search models
host/                 Multi-host pool/runtime registry, hostTag deep links, push preferences and notification settlers
orchestration/        Board, schedules, squads, agent presets and unified work items
account/              Account/OAuth, host ledger, relay limits and pairing vault
team/                 Team Hub HTTP, credentials, cursor and live channel
update/               GitHub Releases check, cross-version notes, APK download/verification and install hand-off
platform/             Local notifications, preference sync, sharing, QR, widgets, images and sandboxed ui.v1
ui/                   Compose routes for all five app tabs
ui/theme/             Color, type and shape tokens; Material 3 roles are mapped from them
ui/components/        Shared buttons, fields, grouped lists, notices, sheets and the icon registry
AndroidServices.kt    Application-owned dependency assembly and lifecycle
```

All active-host DSH bridge traffic uses the main `BridgeClient` WebSocket. Team Hub has its own independent cloud socket and cursor, as required by its protocol. The multi-host pool adds at most one secondary socket per non-active host (`HostAggregationStore`), each bound strictly to that host's own origin, credentials and candidate providers; the pool never holds the active host and never creates a second main `SessionStore`. Domain boundaries, recovery rules and system integration decisions are in [`docs/android-architecture.md`](../docs/android-architecture.md) (Chinese).

## Configuration

### Host routes and notifications

- Tap the current host on Sessions to switch, add or rename a host, or open the cross-host inbox. When pairing another host, scan its code or paste its complete link. For a bare token on your own relay, enter the **host-specific** `wss://` origin as well. The host must already be connected to that relay. Never paste an account or Team Hub URL in this field.
- Two hosts per local list may use official relays (`dsh-market.com` or `relay.chatwithai.icu`, including subdomains). A LAN address with an official fallback uses one slot. A self-hosted relay or a LAN-only route uses none. Old excess records are retained; only the first two official routes are eligible. Bulk restore skips excess official entries without deleting their cloud copies. The server’s separate encrypted-vault capacity and relay authorization rules still apply.
- **Standalone routing and quotas:** pure personal standalone routes do not use official slots. Only the exact bound `publicOrigin` `/ios/v1` WebSocket carries one `X-Whale-Route` header (query and fragment stripped, redirects disabled); LAN hints and verified direct candidates carry no route header. Standalone sessions force frame-level AEAD on every path, never dial official candidates/rendezvous/regional bond edges, ignore official relay announcements and never send `relay.grant`. Automatic direct (`transport.bond` / `transport.auto-direct`) stays available for this host, so its public-STUN privacy boundary still applies (stated in **Connection** UI). Two different `routeId`s on one origin are stored, pinned and cached separately.
- **Connection and diagnostics:** for standalone hosts, **Connection** shows configured relay (Personal relay) and current transport (`UDP direct` / LAN / `Self-hosted WSS`) separately, plus AEAD enforcement and negotiated uplink scheduling state, with localized failure actions (`Scan again`, `Reconnect`, `Return to previous host` when available, `Back to settings`). Upgrade rejections map to protocol codes: 400 `route-required` / `invalid-params`, 403 auth codes, 404 `unknown-route`/`unknown-id`, 409 `capacity`/`instance-mismatch`, 421 `origin-mismatch` and redirects halt auto-dialing and stop credential sending; 429 honors `retryAfterMs` backoff and 502 retries among allowed paths only — none silently switches to an official relay.
- Android has no Play Billing or ML Kit dependency. Account login, encrypted pairing backup, host limits and offline scanning are independent of Google services.

### Optional background push

A normal build without `app/google-services.json` contains no Firebase or Play services SDK. With the Firebase **Android client** configuration for `dev.dsh.whale` at that path, Gradle includes the messaging service. A device without working Google Play services still uses local notifications; no Google account or subscription is required. Do not use a service-account key in the app.

FCM also needs notification permission, a paired host that advertises `push.fcm.v1` and a configured delivery path (direct or through the [account service](../Server/go/README.md)). The app sends `push.register` on each eligible main or secondary connection and refreshes it on token changes. Settings reports registration separately from `push.prefs` sync. Registration does not guarantee background delivery. Without FCM, alerts require a live connection.

## Releases

[`.github/workflows/android.yml`](../.github/workflows/android.yml) runs unit tests and lint on every pull request and push that touches `android/`. A push to `main` then builds a signed release APK and publishes it, with its SHA-256, as a GitHub pre-release tagged `android-v<versionName>-build.<run number>`. It can also be started by hand from the Actions tab.

The run number becomes the `versionCode`, so renaming the workflow file would restart it and block updates.

`versionName` is bumped automatically by [`tools/release-version.mjs`](tools/release-version.mjs) (`plan`): it reads non-draft GitHub releases with `android-v` tags, ignores iOS or other tags, takes the highest semantic version and bumps its patch number (`0.1.0` → `0.1.1`). A manual run from **Actions → Run workflow** accepts `version_bump` = `patch` (default), `minor` or `major`. The computed version is passed as `WHALE_VERSION_NAME` and checked against the APK manifest after `assembleRelease`. Re-running the same workflow run reuses its existing `android-v<version>-build.<run>` tag and version instead of bumping again, and refreshes the APK, SHA-256 and notes. Local builds without `WHALE_VERSION_NAME` keep the default `0.1.0` in `app/build.gradle.kts`.

Release notes come from GitHub's `generate-notes` API (falling back to `git log` between releases), followed by a verification footer carrying the APK SHA-256 line and signing certificate digest. CI runs `node --test tools/release-version.test.mjs` alongside Gradle tests.

Optional: set the repository secret `ANDROID_GOOGLE_SERVICES_JSON_BASE64` to the base64-encoded Firebase Android client configuration. Only the release job restores this file. If omitted, CI builds the standalone APK.

Signing reads three repository secrets; the release job stops with an error when they are missing:

| Secret | Value |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | the PKCS12 keystore, base64 encoded |
| `ANDROID_KEYSTORE_PASSWORD` | its password |
| `ANDROID_KEY_ALIAS` | the key alias |

Keep a backup of the keystore outside the repository. Android accepts an update only from the same key, so losing it forces every user to uninstall first.

To sign locally, set `WHALE_KEYSTORE_FILE`, `WHALE_KEYSTORE_PASSWORD` and `WHALE_KEY_ALIAS` and run `./gradlew assembleRelease`. Without them the release APK stays unsigned.

## Security Model

- **Device identity**: the P-256 key is generated in the Android Keystore and never exported. The device token is wrapped with AES-GCM and bound to the normalized origin, so switching hosts never sends one host's token to another.
- **Transport**: cleartext `ws://` is accepted only for loopback, private LAN and `.local` hosts. Public origins must use `wss://` and per-frame AEAD. Standalone sessions enforce per-frame AEAD on their `ws://` LAN hints too, never use URL/header bearer tokens on those sockets, and never fall back to plaintext. The protocol's 10 MiB ceiling applies to the inner JSON frame after opening, not to the larger base64url AEAD envelope.
- **IP certificate pinning (`relayPin`)**: for numeric IP origins only, pinning checks certificate validity, P-256 (`secp256r1` field/order/cofactor) SPKI SHA-256 pin, IP SAN match (CN is not used as a substitute), self-issuer and self-signature, and `serverAuth` EKU (plus `digitalSignature` key usage when present) inside a dedicated `SSLContext`/`TrustManager`/`HostnameVerifier` scoped to the exact bound IP and port (peer socket address/port also verified), with a non-shared connection pool and redirects disabled. Nothing is installed globally and network security config is unchanged. Pin mismatch stops the connection instead of ignoring TLS errors or rotating keys silently; renewal reusing the key keeps the pin, key rotation requires a fresh QR.
- **Uplink scheduling (`relay.schedule.v1`, §46.3)**: declared only on standalone sessions and enabled only when `hello.r.capabilities` echoes both `relay.schedule.v1` and `frame.packet.v1` on an AEAD socket. Large frames (>64 KiB) are split into `raw` `pkt` frames before AEAD sealing and W1 numbering; at most one large message is in fragment emission at a time (peer unfinished `pkt` ids ≤ 1 and retained chars ≤ one 10 MiB frame budget) while short control, heartbeat, interactive and background small tasks interleave on a bounded rotation (≤ 12 unit slots wait). Business writes (small or large) share one FIFO queue and never reorder; W1 retransmission resends only already-sealed ciphertext, mid-frame failures close the connection rather than reporting `not_sent`, and unknown-result writes are never replayed. Unnegotiated sessions and legacy non-standalone sessions keep the original send path byte-for-byte.
- **Agent pages**: `ui.v1` content runs in a WebView with a content security policy and native checks that refuse navigation, frames, file access and device permissions.
- **In-app updates**: checks read `/releases?per_page=100` (not `/releases/latest`, which skips our pre-releases), include only non-draft `android-v*` releases with an APK asset, and compare SemVer numerically with `-build.N` as tie-breaker. APK downloads accept HTTPS URLs (plain HTTP only for loopback test servers), require a matching SHA-256 (asset digest, checksum line in the release body, or `.sha256` asset) before install, and verify package name, non-downgrade `versionCode` and overlap with the installed signing certificates. Installation uses `FileProvider` content URIs, never `file://`, and keeps checksum files and certificates out of the displayed release notes.
- **Repository**: never commit pairing tokens, service-account keys, signing keys or Firebase configuration.

## Composer, Queue and Board Model Updates (minor 23)

- **Queue, search and `@` files**: `queue.v1` / `queue.edit.v1` back the in-session message queue sheet (edit, remove, steer and resume; edits are non-blank and ≤ 64 KiB UTF-8). `search.global` provides global session search with archive filtering and honest `available:false` handling when the host search index is disabled. `session.fileReferences` powers `@` path completion, and `session.fileStage` + `prompt.file.v1` send non-image files as receipt ids (at most 16 per prompt, base64 ≤ 6 MiB; `text` can be omitted with receipts; subagent prompts reject file receipts before upload). Drafts persist per `(hostKey, sessionId)` and sending in a new thread omits attachments. Outbox entries keep one `requestId`, reconcile against host queue items and `user-message.optimisticId`, and reconnect snapshot merges guard by `selectedSessionId`, request generation and `lastSeq` watermark.
- **Board model and write hotfixes**: `BoardOptions` prefers a non-empty top-level `catalog` and falls back to `verification.catalog`; a null/empty catalog means "catalog temporarily unavailable, host decides", not an empty whitelist. Selecting only a model sends `{kind:"update", patch:{model:"<provider>/<model>"}}` and omits `reasoningEffort` so the stored effort is kept (`""`/`null` explicitly clear). New cards can optionally pin model and effort. Failed updates project optimistically and roll back only if the local snapshot instance and revision still match, so a concurrent host read is never overwritten; `board.apply` replies without a `token` keep the last adopted sync token, and `catchUp()` runs under `refreshMutex`.
- **Host model-selection refusals are surfaced asynchronously**: `board.apply` run/rerun returns a running snapshot before `session/selectModel` finishes, and `sessionId` is already bound on the execution. When an explicitly pinned model is refused, the host runner fails before any prompt is queued and settles the execution as `failed` with `errorCode: "model-selection-failed"` and a descriptive `error`. Whale observes this through `board.changed` / `board.snapshot`, not as a synchronous `board-refused` on `run`. Cards with no model pin can still fall back to the session or host default model.

## Multi-Host, Push Preferences and Notification Actions

### Unconfirmed-write switch safety (plan §9)

While `BridgeClient.hasPendingWrites()` (any write RPC without a confirmed response) is true on the active main socket, or while the target host's foreground pool socket carries an unconfirmed write, Whale pauses host switching and pairing pre-flight checks (`selectHost`, `returnToPreviousHost`, `preparePairing`, vault "Use" / "Add & Use"). It leaves `activeId`, route, credentials and stores untouched and shows a bilingual notice banner (EN/zh-rCN). Deep links targeting a different host only open after `hosts.activeId` matches the verified target; refused switches resolve to `whale://root`, which `WhaleAppRoot` ignores without calling `session.handleDeepLink` on the current host. Once local pairing has been committed to `HostLedger`, route/credential alignment runs before cloud vault sync and inside `NonCancellable`, so cancelling or failing cloud sync never rolls back the local pairing or mixes the new active ledger with the previous host's route.

- **Foreground pool and single-socket invariant**: `HostRuntimeRegistry` / `HostAggregationStore` keeps at most one secondary socket per non-active host. Non-active summaries come from `OpsTransport` reads (`session.list`, `approval.list`, `question.list`, `jobs.list`, `host.readiness`). `MainActivity.onStart/onStop` and `setForeground` pause automatic refresh timers in the background; secondary sockets are kept on a best-effort basis, never guaranteed alive while backgrounded.
- **Host-switch risk (important)**: unlike iOS, which adopts a live pool socket into the new main store, Android `selectHost` retires the target pool link *before* rebuilding main stores so the same host never has two sockets. Between retiring the target pool socket and pairing the new main socket (and between closing the old active main socket and the pool connecting a replacement for it), the bridge sees `pairedClients == 0` and immediately withdraws its claimed open approvals. Dial failure or staying unpaired lengthens that window. This window is established from source inspection and **has not been tested on a live host or physical phone**. Open approval sheets re-read `approval.list` after switch instead of trusting stale cards.
- **`hostId` deep links**: external `whale://session` links with `hostId`/`hostTag` are resolved and switched to the right host in `routeExternalDeepLink`/`MainActivity`, stripping local-only `hostId`/`hostTag` query items before handing the clean session/`aid` link to `SessionStore`. Unknown or ambiguous `hostTag` mappings fail closed rather than opening a same-named session on the wrong machine. `HostLedger` persists `WhaleHostTags` and cleans mappings on forget.
- **Per-host notification preferences**: `HostPreferenceSync` sends `push.prefs` only to paired live hosts advertising `push.prefs.v1`, with a 350 ms debounce. Preferences include muted sessions, quiet hours and the time zone. Main and secondary connections apply the same local decision and mute rules.
- **Exact-`aid` notification routing and settlement**: `contentIntent` uses `whale://session/<id>?aid=<aid>&hostId=<localId>`, and notification tags / `PendingIntent` request codes are scoped by `hostId`. Allow/Reject buttons are rendered only when an exact `approvalId`/`aid` is present and not conflicting. `NotificationActionReceiver` + `HostNotificationSettlers` use the active host's main transport or a **live** non-active pool transport (never a temporary socket), reconcile via `approval.list` (still sending only the exact id when an old bridge lacks `approval.list`) and call `approval.resolve` once; question actions verify via `question.list` first. Timeout or disconnect records `Uncertain` and never retries blindly.
- **Readiness preflight and Forget vs Revoke**: `host.readiness` prechecks long-run intents/sends (live link and required domain availability block; push unavailability warns; old hosts without `host.ops.v1` degrade with a notice). Settings → Multi-host inbox also lists `devices.list` and `devices.revoke`. **Forget on this phone only** clears local pairing, pool link and Vault sync bookkeeping (deleting the cloud vault copy and recording deletion so ciphertext does not resurrect) without calling `devices.revoke`; **Revoke this phone on host** sends `devices.revoke` once, only over a live paired link, and cleans local pairing only after `revoked:true` confirmation. In Diagnostics (`performDiagnosticsRevoke`), `revoked:false`, timeout/failure return `NOT_REVOKED` without cleanup (cancellation is rethrown); confirmed self-revoke runs `forgetPairedHost(activeId, deleteCloudVault = true)` (HostLedger + Vault) and exits the diagnostics page, while revoking another device only refreshes `devices.list`. Both are explicitly documented in Settings as distinct actions.

## Agent Operations Console

When the bridge advertises minor 23 capabilities, Whale exposes host and session operations on the existing paired WebSocket (`/ios/v1`, `PROTO=1`):

- **Session overflow menu** (gated by negotiated capabilities): job byte-offset output follow and single-attempt stop, read-only workspace file browsing/search/text and hex preview (`workspaceFileScopeId = sessionId`), interactive full-duplex terminals, and scheduled tasks.
- **Settings → Agent operations**: host-level pages for scheduled tasks, job output, files, terminals, and diagnostics/devices/plugins (`host.readiness`, `diagnostics.link`, `devices.list`/`devices.revoke`, `plugins.list`).
- **Terminal and write safety**: `detach` and socket drops never kill the host shell; `close` explicitly kills it. Reconnects recover from a fresh host `snapshot` and never replay unacknowledged input. `jobs.kill` and schedule writes are attempted once, never blind-retried. Schedule edits use `expectedUpdatedAt` compare-and-swap with an explicit reload/reapply prompt on `schedule_conflict`.
- **Privacy and bounds**: terminal frames are handled by per-store bounded signal subscriptions, terminal/file/job-output bodies are suppressed in `EventLog`, and terminal screens or file text are never persisted to Room.
- **Outbox reconciliation and subagent closing preview**: `session.queue` items parse optional `rpcId`, and `reconcileOutboxWithHostQueue` drops an Outbox entry only on exact non-empty `rpcId == requestId` (including failed or unknown-outcome entries in the same session — no `failure` filter), never by text and never resending `session.prompt`; `clearReconciledOutboxTracking` clears `delivery`/`outboxEntryId` markers in both `transcript` and `queuedBehindTurn` while keeping `requestId` for echo claim. Subagent closing cards fold by default to `SubagentClosingPreview.of(fullText)` — it extracts the body after the closing-message marker (`its closing message:` or a ≤40-char line ending in `closing message:`), strips Markdown and caps at 160 chars — while expansion renders `fullText` Markdown.

## Known Limitations

- The app has not passed acceptance on a physical device. Unit tests, lint and signing run in CI; pairing, reconnection, notifications and wide layouts still need device testing. Locally on Windows in this final pass, `assembleDebug` and `testDebugUnitTest` succeeded (**75 suites / 496 tests / 0 failures / 0 errors / 0 skipped**) with `-Dkotlin.compiler.execution.strategy=in-process` and a test-JVM-only `JAVA_TOOL_OPTIONS=-Djdk.net.hosts.file=<temp> -Djava.net.preferIPv4Stack=true` whose temp hosts file maps `localhost` and this machine hostname `RTX5090` to `127.0.0.1`. Plain runs without that override failed 38 pre-existing routing/rendezvous tests because this machine network/TUN resolves test or local hostnames to non-loopback public IPs rejected by cleartext/rendezvous guards. No test or production code was changed to mask that environment issue.
- The minor 23 operations, interactive terminals, multi-host pool, `push.prefs`, aid notification buttons and readiness/revoke flows have JVM and Robolectric unit tests only — no physical shell/PTY session, live multi-host switch or real host `schedule` domain has been verified. On default web profiles without `schedule` mounted, schedule methods correctly report `schedule-unavailable`.
- A local notification is not proof of a completed action. When an exact `approvalId` is unavailable the app offers navigation only, not approval buttons.
- The release APK is shrunk with R8 and has been verified to build and sign, not to run through every flow.
- A few errors that come straight from the host or the protocol layer appear in English.

## License

Apache License 2.0; see [`LICENSE`](../LICENSE). Bundled icons are credited in [`NOTICE`](../NOTICE).
