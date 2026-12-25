# Whale Android

Native Android remote control for DeepSeek Harness. The app is a protocol client, not an on-device agent: model inference, tools and code execution remain on the DSH host.

## Requirements

- Android 12 / API 31 or newer at runtime
- JDK 17 and Android SDK 35 to build
- A reachable DSH host or relay using Protocol v1 (`GET /ios/v1`)

## Build and test

```sh
cd android
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

From the repository root, use `make android-test` and `make android-build`. These targets are deliberately separate from the offline iOS `make check` lane because Android SDK installation is an additional prerequisite.

`ScreenRenderTest` draws the main pages, sheets and menus with Chinese fixtures in both themes and writes PNGs to `app/build/ui-shots/`. It fails only when a page does not compose or comes out blank; layout still needs a person to look at the images.

## Source map

```text
core/                 Protocol v1 envelopes, raw DEFLATE, request correlation, reconnect and broadcast signals
security/             Android Keystore P-256 identity and AES-GCM credential wrapping
session/              Roster, transcript, composer, cards, outbox, deep links and Room cache
orchestration/        Board, schedules, squads, agent presets and unified work items
account/              Account/OAuth, host ledger, pairing vault, FCM tickets and Play Billing
team/                 Team Hub HTTP, credentials, cursor and live channel
platform/             Notifications, FCM, sharing, QR, widgets, images and sandboxed ui.v1
ui/                   Compose routes for all five app tabs
ui/theme/             Color, type and shape tokens; Material 3 roles are mapped from them
ui/components/        Shared buttons, fields, grouped lists, notices, sheets and the icon registry
AndroidServices.kt    Application-owned dependency assembly and lifecycle
```

All DSH bridge traffic uses the single `BridgeClient` WebSocket. Team Hub has its own independent cloud socket and cursor, as required by its protocol.

## Pairing

Enter only the origin (`wss://relay` or a private-LAN `ws://host:port`); the client appends `/ios/v1`. Mint the 30-second bootstrap token on the host loopback interface, then paste the token/JSON/URL or scan its QR code. Android signs the decoded nonce with a non-exportable Keystore P-256 key and stores the issued bearer bound to that normalized origin.

Public Internet cleartext WebSocket origins are rejected. Cleartext is reserved for loopback, private LAN and `.local` hosts.

## Optional Firebase / FCM

Place your Firebase configuration at `android/app/google-services.json`. This file is gitignored. The Google Services plugin is applied only when that file exists, so anonymous direct-host builds do not require Firebase configuration.

Remote FCM also requires a host that announces `push.fcm.v1` (Protocol v1 §40). The bridge implementation lives in the separate `dsh-web` repository. Whale Server's relay path additionally requires the `FCM_*` environment variables documented in `../Server/go/README.md`.

## Optional Google Play Billing

The application ID is `dev.dsh.whale`; default subscription product IDs are `dev.dsh.whale.plus.monthly` and `dev.dsh.whale.pro.monthly`. Configure matching products in Play Console or change `AndroidServices.playCatalog`. Purchase tokens are verified only by Whale Server through `/v1/billing/googleplay/sync`; a successful Play callback alone never grants entitlement.

Server configuration, Pub/Sub OIDC notifications and trial-offer allowlists are specified in `../docs/account-and-subscription.md` §11.

## Verification boundary

This source snapshot does not include Android build or physical-device acceptance evidence. Run the Gradle gates and test compact/wide UI, pairing, reconnect, notifications, FCM and Play with your own SDK/devices before release. Never commit pairing tokens, service-account private keys or Firebase configuration.
