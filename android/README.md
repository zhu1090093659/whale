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
- **Settings**: paired hosts, account, subscription, encrypted pairing vault and server addresses.
- **System integration**: ongoing notifications with card actions, Glance widgets, app shortcuts, shared drafts, QR pairing, optional FCM and Google Play Billing.

## Install

Download the APK from [Releases](https://github.com/zhu1090093659/whale/releases) on a phone running Android 12 or newer, then allow your browser or file manager to install it. Each release lists a SHA-256 file and the signing certificate digest.

A phone that has a locally built debug app must uninstall it first, because the signing key differs. That also removes its pairing. Later releases install over each other.

Release APKs update from inside the app: Whale checks GitHub Releases automatically in the background (default on, toggle under **Settings → About → Automatic update checks**), opens a sheet with the release notes of every version between yours and the newest release, downloads the APK, verifies it and hands it to the Android package installer. Android still asks you to confirm the install and, the first time, to allow Whale under **Install unknown apps**. A debug-signed build cannot be overwritten by a release APK, so the sheet warns about it and offers browser download.

## Pairing

1. On the host, open **Settings → Remote Connection** and show a pairing code. Without the desktop page, request a token on the host's loopback interface at `/remote-bridge/pair/token`.
2. In Whale, open **Settings → Connection and pairing** and scan the code, or paste the token, JSON or URL.

Tokens last 30 seconds and work once. Enter only the origin (`wss://relay` or a private-LAN `ws://host:port`); the client appends `/ios/v1`.

## Build and Test

Building needs JDK 17 and Android SDK 35. The Gradle wrapper is committed.

```sh
cd android
./gradlew testDebugUnitTest
./gradlew lintDebug
./gradlew assembleDebug
```

From the repository root, use `make android-test` and `make android-build`. They stay outside `make check`, which runs offline on macOS without an Android SDK.

`ScreenRenderTest` draws the main pages, sheets and menus with Chinese fixtures in both themes and writes PNGs to `app/build/ui-shots/`. It fails only when a page does not compose or comes out blank; layout still needs a person to look at the images.

## Architecture

```text
core/                 Protocol v1 envelopes, raw DEFLATE, request correlation, reconnect and broadcast signals
security/             Android Keystore P-256 identity and AES-GCM credential wrapping
session/              Roster, transcript, composer, cards, outbox, deep links and Room cache
orchestration/        Board, schedules, squads, agent presets and unified work items
account/              Account/OAuth, host ledger, pairing vault, FCM tickets and Play Billing
team/                 Team Hub HTTP, credentials, cursor and live channel
update/               GitHub Releases check, cross-version notes, APK download/verification and install hand-off
platform/             Notifications, FCM, sharing, QR, widgets, images and sandboxed ui.v1
ui/                   Compose routes for all five app tabs
ui/theme/             Color, type and shape tokens; Material 3 roles are mapped from them
ui/components/        Shared buttons, fields, grouped lists, notices, sheets and the icon registry
AndroidServices.kt    Application-owned dependency assembly and lifecycle
```

All DSH bridge traffic uses the single `BridgeClient` WebSocket. Team Hub has its own independent cloud socket and cursor, as required by its protocol. Domain boundaries, recovery rules and system integration decisions are in [`docs/android-architecture.md`](../docs/android-architecture.md) (Chinese).

## Configuration

### Firebase and FCM

Place your Firebase configuration at `android/app/google-services.json`. The file is gitignored, and the Google Services plugin is applied only when it exists, so builds without it still compile and report remote push as unconfigured. Releases published by CI are built without it.

Remote FCM also needs a host that announces `push.fcm.v1` (Protocol v1 §40). The relay path in Whale Server additionally needs the `FCM_*` variables documented in [`Server/go/README.md`](../Server/go/README.md).

### Google Play Billing

The application ID is `dev.dsh.whale`; the default subscription product IDs are `dev.dsh.whale.plus.monthly` and `dev.dsh.whale.pro.monthly`. Configure matching products in Play Console or change `AndroidServices.playCatalog`. Purchase tokens are verified only by Whale Server through `/v1/billing/googleplay/sync`; a successful Play callback alone never grants entitlement.

Server configuration, Pub/Sub OIDC notifications and trial-offer allowlists are specified in [`docs/account-and-subscription.md`](../docs/account-and-subscription.md) §11.

## Releases

[`.github/workflows/android.yml`](../.github/workflows/android.yml) runs unit tests and lint on every pull request and push that touches `android/`. A push to `main` then builds a signed release APK and publishes it, with its SHA-256, as a GitHub pre-release tagged `android-v<versionName>-build.<run number>`. It can also be started by hand from the Actions tab.

The run number becomes the `versionCode`, so renaming the workflow file would restart it and block updates.

`versionName` is bumped automatically by [`tools/release-version.mjs`](tools/release-version.mjs) (`plan`): it reads non-draft GitHub releases with `android-v` tags, ignores iOS or other tags, takes the highest semantic version and bumps its patch number (`0.1.0` → `0.1.1`). A manual run from **Actions → Run workflow** accepts `version_bump` = `patch` (default), `minor` or `major`. The computed version is passed as `WHALE_VERSION_NAME` and checked against the APK manifest after `assembleRelease`. Re-running the same workflow run reuses its existing `android-v<version>-build.<run>` tag and version instead of bumping again, and refreshes the APK, SHA-256 and notes. Local builds without `WHALE_VERSION_NAME` keep the default `0.1.0` in `app/build.gradle.kts`.

Release notes come from GitHub's `generate-notes` API (falling back to `git log` between releases), followed by a verification footer carrying the APK SHA-256 line and signing certificate digest. CI runs `node --test tools/release-version.test.mjs` alongside Gradle tests.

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
- **Transport**: cleartext `ws://` is accepted only for loopback, private LAN and `.local` hosts. Public origins must use `wss://` and per-frame AEAD. The protocol's 10 MiB ceiling applies to the inner JSON frame after opening, not to the larger base64url AEAD envelope.
- **Agent pages**: `ui.v1` content runs in a WebView with a content security policy and native checks that refuse navigation, frames, file access and device permissions.
- **In-app updates**: checks read `/releases?per_page=100` (not `/releases/latest`, which skips our pre-releases), include only non-draft `android-v*` releases with an APK asset, and compare SemVer numerically with `-build.N` as tie-breaker. APK downloads accept HTTPS URLs (plain HTTP only for loopback test servers), require a matching SHA-256 (asset digest, checksum line in the release body, or `.sha256` asset) before install, and verify package name, non-downgrade `versionCode` and overlap with the installed signing certificates. Installation uses `FileProvider` content URIs, never `file://`, and keeps checksum files and certificates out of the displayed release notes.
- **Repository**: never commit pairing tokens, service-account keys, signing keys or Firebase configuration.

## Known Limitations

- The app has not passed acceptance on a physical device. Unit tests, lint and signing run in CI; pairing, reconnection, notifications, FCM, Play Billing and wide layouts still need device testing.
- The release APK is shrunk with R8 and has been verified to build and sign, not to run through every flow.
- A few errors that come straight from the host or the protocol layer appear in English.

## License

Apache License 2.0; see [`LICENSE`](../LICENSE). Bundled icons are credited in [`NOTICE`](../NOTICE).
