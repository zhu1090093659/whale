# Whale — the iOS remote control, protocol v1 client

A native SwiftUI app that drives the real DSH process on a Mac through the
protocol v1 bridge. It is a remote control and nothing else: the phone runs no
model and executes no tool. Everything it does on the wire is a frame in its own
log.

The protocol is specified in [`../docs/protocol-v1.md`](../docs/protocol-v1.md).
A real closed-loop transcript, byte accounting and a suspension test are in
[`../docs/ios-m2-evidence.md`](../docs/ios-m2-evidence.md).

## Why this app links no transport framework

Whale was split out from a root Tailscale measurement app (`TailscaleMeasure.xcodeproj`,
retired in commit `79d9334`). That experiment linked the Tailscale Go runtime to measure
lock-screen TCP recovery; Whale must not, because the phone carries protocol v1 and nothing
else. It speaks `URLSessionWebSocketTask` and links no Tailscale or VPN transport framework.

## Layout

```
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
    BoardStore.swift          board state: snapshot, lag refetch, optimistic writes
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
  Tests/RemoteKitTests/       1680 tests in 216 suites, plus opt-in live-bridge integration tests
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

## Build

Two lanes ([../AGENTS.md](../AGENTS.md)): the **device** lane below is the default for anything a phone
alone can prove, and the **Duo simulator** lane is the only channel for foldable/hinge postures —
there is no physical Duo. The simulator lane must be signed (no `CODE_SIGNING_ALLOWED=NO`), or the
app has no entitlements and cannot read its own pairing credential out of the Keychain.

```sh
# Duo simulator lane (Xcode 27.1 + iOS 27.1 runtime, device 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477)
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale -sdk iphonesimulator \
  -destination 'id=7FF35C34-5E51-40DF-8A6D-A5B52CE8C477' -configuration Debug \
  -derivedDataPath build/dd-duo-signed build
xcrun simctl install 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477 \
  build/dd-duo-signed/Build/Products/Debug-iphonesimulator/Whale.app
xcrun simctl launch 7FF35C34-5E51-40DF-8A6D-A5B52CE8C477 dev.dsh.Whale \
  -WhaleOrigin ws://127.0.0.1:<host port> -WhaleBootstrapToken "<token>"
```

Device lane:

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale \
  -sdk iphoneos -destination 'generic/platform=iOS' \
  -configuration Debug -derivedDataPath build/dd-foundation \
  DEVELOPMENT_TEAM=P7595YVTRB CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates \
  build
xcrun devicectl device install app --device <UDID> \
  build/dd-foundation/Build/Products/Debug-iphoneos/Whale.app
```

The derived-data path is per-lane on purpose, and this app has two lanes:
`build/dd-foundation` for a build someone runs by hand (the command above) and
`build/dd-measure` for `make measure-device`, which rebuilds the app itself and
then installs it. They must not share a directory. The measure lane installs what
it has just built, while a hand build is often the `CODE_SIGNING_ALLOWED=NO`
probe used while the App Group is unregistered — put both in one path and the
probe replaces the `.app` the other lane is about to put on the phone, so the run
measures a binary it did not build. One directory per lane is what keeps "the
.app that got installed is the one this lane built" true.

Whale.app now embeds two extensions (`PlugIns/WhaleWidgets.appex`,
`PlugIns/WhaleShare.appex`), so a change to either of them shows up in the app's
own build. Without a registered App Group the signed build stops at entitlements —
see below. During that block, `CODE_SIGNING_ALLOWED=NO` still proves the code
compiles for the device, and `swift test` is unaffected.

### Signing: team-managed, not the wildcard profile

Until 2026-10-21 this app signed with the team's wildcard profile
(`iOS Team Provisioning Profile: *`), which covers any bundle id under the team
prefix as long as nothing needs a concrete App ID. Three things now do:

- the App Group `group.dev.dsh.Whale`, shared by the app and both extensions;
- Push Notifications (`aps-environment`) on the app;
- the two extensions' own bundle ids (`dev.dsh.Whale.WhaleWidgets`,
  `dev.dsh.Whale.WhaleShare`), which are App IDs of their own.

A wildcard profile carries none of them, so `-allowProvisioningUpdates` is now
required rather than forbidden. What the build asks Xcode to do on the account,
scoped to this app only:

| Object | What the build creates or updates |
|---|---|
| App ID `dev.dsh.Whale` | Push Notifications, App Groups capabilities |
| App ID `dev.dsh.Whale.WhaleWidgets` | App Groups capability |
| App ID `dev.dsh.Whale.WhaleShare` | App Groups capability |
| Profiles | one `iOS Team Provisioning Profile:` per App ID above, valid 1 year, with this Mac's development certificate and the test device |

Nothing else in the account is touched. The capability record itself lives in
`project.yml` (`options.postGenCommand`): Xcode reads a target's capabilities
from `TargetAttributes.SystemCapabilities`, which XcodeGen cannot express, so the
command writes that attribute after generating. Regenerate the project with

```sh
cd ios && xcodegen generate
```

and the attribute is written again — do not edit `Whale.xcodeproj` by hand.

### The one step that is still manual: the App Group identifier

`xcodebuild` registers App IDs, capabilities, devices and profiles, but not App
Group identifiers. The profile it creates for the app therefore comes back with
`com.apple.security.application-groups = []`, and the build stops at

```
error: Provisioning profile "iOS Team Provisioning Profile: dev.dsh.Whale" doesn't
match the entitlements file's value for the com.apple.security.application-groups
entitlement. (in target 'Whale' from project 'Whale')
```

Register the group once, then re-run the build above:

1. <https://developer.apple.com/account/resources/identifiers/list/applicationGroup>
   → **+** → **App Groups** → Identifier `group.dev.dsh.Whale` → **Register**.
2. For each of the three App IDs (`dev.dsh.Whale`, `dev.dsh.Whale.WhaleWidgets`,
   `dev.dsh.Whale.WhaleShare`): **App Groups** → tick `group.dev.dsh.Whale` → **Save**.
   The same edit is available in Xcode's Signing & Capabilities pane (**+ Capability**
   → App Groups) on each of the three targets, which also re-issues the profile.

The alternative — dropping the app group from the entitlements so the build goes
green — is not a fix: `SharedSnapshotStore` would throw
`containerUnavailable` on every write and both extensions would read nothing.
Decision record: [2026-10-21-signing-capabilities-and-wildcard.md](../.agents/notes/implemented/architecture/2026-10-21-signing-capabilities-and-wildcard.md).

## Tests

```sh
cd ios && xcrun swift test
```

The live integration tests are skipped unless a bridge is named, because they
are not hermetic — that is the point:

```sh
BRIDGE_IT_BASE=http://127.0.0.1:19395 xcrun swift test --filter LiveBridge
```

## Pointing it at a host

The origin is a setting, not a constant, because the same binary has to reach a
deployed relay and a loopback host. Set it in the app (the server icon in the
header) or from the command line:

```
-WhaleOrigin wss://<id>.dsh-market.com
```

`/ios/v1` is appended by the client, so enter the origin only. The origin is
remembered in `UserDefaults`; the device token lives in the Keychain.

### Pairing

The host's bootstrap-token endpoint is loopback-and-`Host`-gated on purpose, so
**a phone can never mint its own token**. Mint it on the Mac and carry it over:

```sh
curl -s http://127.0.0.1:<port>/remote-bridge/pair/token
```

The token lives 30 seconds and is spent by the first attempt. Enter it by hand,
paste the endpoint's JSON, or scan a QR code carrying it; the app parses all
three. Pairing then runs `pair.begin` → sign the nonce's **decoded** bytes with
P-256 → `pair.finish`, and the device token goes into the Keychain.

The Secure Enclave is used when the device has one and a software P-256 key is
the fallback — which is every simulator, where an enclave does not exist. The app
says which backing it used, on the pairing screen and in the log.

## DEBUG-only launch-argument driver

A 30-second token cannot be typed reproducibly, so the same steps the UI performs
can be armed from the command line. Nothing here
compiles into a release build, and every step is logged with an `AUTO` tag so a
transcript always says which actions were driver-injected:

```
-WhaleOrigin          ws://localhost:19395 | wss://<id>.dsh-market.com
-WhaleBootstrapToken  <token>        pair on launch
-WhaleSession         <id> | first   load the roster, then open this one
-WhalePrompt          <text>         send it once the session is open
-WhaleOlderPage       <n>            reach for n older history pages
-WhaleComposerSheet   permissions|models|efforts|attachments
                                         open that composer sheet once the session is up
-WhaleNarrowComposer  <pt>           lay the composer out at a pinned width
-WhaleThread          1              open a session from the recorded probe run
-WhaleSessionTitle    <name>         seed that session's name, for a long-title render
-WhaleJobsFixture     session|unowned|empty|unsupported
                                         answer jobs.list from a miniature host
-WhaleSheet           jobs|threads   present that bar sheet on open
-WhalePaired          <device id>    arm the paired half of the status sheet
```

`-WhaleOlderPage` exists because reaching for an older page is a scroll
gesture, which a command line cannot perform; it calls the same store method the
scroll calls, so the request path under test is the shipped one. The two composer
arguments follow the same rule: a simulator has no tap for a sheet, and no iPhone
running iOS 27 has a 320pt screen, so both are driven from the command line and
both only set state the UI already owns.

The last group exists for the session header and the status sheet, and all of it
sets state the UI already owns. `-WhaleThread` replays one real probe run, so the
bar has a session with a thread in it and no host; `-WhaleSessionTitle` seeds the
titles table, which is where a name comes from; `-WhaleJobsFixture` stands in for
the host half of `jobs.v1`, which does not exist on this machine yet — including
its `unsupported` shape, which is a host that never declared the capability;
`-WhaleSheet` opens what a bar control would have opened; and `-WhalePaired` sets
the two values the status sheet's paired state is made of.

A complete session:

```sh
xcrun devicectl device process launch --console --device <UDID> dev.dsh.Whale \
  -WhaleOrigin "$RELAY" \
  -WhaleBootstrapToken "$(curl -s http://127.0.0.1:19395/remote-bridge/pair/token | python3 -c 'import sys,json;print(json.load(sys.stdin)["token"])')" \
  -WhaleSession session-… \
  -WhalePrompt "reply with one short sentence"
```

## Reading the log

`Documents/dsh-remote-<date>-<epoch>.txt`, also mirrored to stdout, which is how a
device run is watched:

```sh
xcrun devicectl device process launch --console --device <UDID> dev.dsh.Whale
```

Every line carries an absolute ISO stamp and a session-relative offset. `SEND`
and `RECV` lines carry the byte count, the direction, the request id or event
`seq`, and the frame body itself, bounded so one 90 KB baseline cannot bury the
deltas that follow it. `STAT` lines carry the traffic totals, and the app writes
one before going to the background.

## 真机测量通道（`make measure-device`）

`make measure-device` 把「装上去、跑用户路径、量到手」压成一条命令：按上面的设备配方构建（带
`-allowProvisioningUpdates`——App Group、Push 与两个扩展的 bundle id 都要具体 App ID，通配
profile 带不了，见下面的签名段）→ `devicectl` 装到 iPhone 17 → 带 DEBUG 驱动参数（`-WhaleOrigin`、
`-WhaleSession`、`-WhalePrompt`，`PAIR=1` 时再加 `-WhaleBootstrapToken`）启动并把它交给
`--console` 抓下来 → 用 [`scripts/measure-card.py`](../scripts/measure-card.py) 出卡片。
这次构建落在测量通道自己的派生目录 `build/dd-measure`，与手搓构建的 `build/dd-foundation` 分开。

```sh
make measure-device                                            # 沿用设备上已存的设备令牌
PAIR=1 make measure-device                                     # 先取一次性令牌，随即启动
PARSE_ONLY=docs/evidence/raw/<...>.log make measure-device     # 不碰设备，只出卡片
```

脚本默认锁死 iPhone 17（`UDID` 只在这一台上有意义）与 2026-10-18 实测可用的中继 origin（隧道换了用
`ORIGIN=` 覆盖）；`CAPTURE_SECONDS` 默认 120 秒。

一次运行在 `docs/evidence/raw/`（`docs/evidence/raw`） 留下三个文件，路径由命令自己打印：
`<UTC 时间戳>-measure-device.log`（控制台原文）、`.card.txt`（卡片）、`-build.log`（构建输出）。
`PAIR=1` 取到的令牌只活在启动 App 的那条命令里，不进日志、不进卡片、不回显。

卡片上每个数字都只来自下面六族令牌；缺任何一族，命令非零退出并指名缺哪一族，不会拿 0 顶替：

| 令牌族 | 日志行 | 卡片字段 |
| --- | --- | --- |
| 握手 | `LINK hello ok ... dial=<int>ms hello=<int>ms` | dial / hello |
| 首次可用 | `LINK state=live +<s.sss>s` | 首次可用 |
| 请求往返 | `RECV bytes=<N> res id=<K> ok=<B> ... rtt=<int>ms req=<int>B res=<int>B` | 每个 rtt 样本、中位数、p90、两向字节 |
| 看门狗 | `LINK watchdog: no frame for <s.s>s, dropping the socket since=<s.s>s` | 检出延迟 |
| 重连对齐 | `SYNC aligning start (<reason>)` / `SYNC aligned (<reason>) in <int>ms` | 对齐毫秒 |
| 基线抓取 | `SYNC snapshot(<reason>) ... fetch=<int>ms` | 抓取毫秒 |

一次短抓取通常只覆盖握手、请求与基线：看门狗要等一次空闲越过阈值（20 秒）、重连要等链路真的断一次，
这两族缺了卡片会逐条指名缺哪一族。

不用设备也能验解析器：`python3 scripts/measure-card.py --self-check` 拿
[`scripts/fixtures/measure-device-fixture.log`](../scripts/fixtures/measure-device-fixture.log)
（手写、只有令牌没有真实内容）出一次完整卡片并逐项核对期望值。卡片只含聚合计数与字节数，不回显
配对令牌、设备令牌、会话标题、提示词文本或帧体；原始日志是设备控制台原文，引用前按需脱敏。

## 协议测量通道（`make probe-relay`）

`make probe-relay` 把协议面本身量成一张卡：对**可配 origin** 采样传输建立、`hello` 往返、
`session.list`、`session.titles`（前 20 个 id）、`session.snapshot`（最近更新的 3 场会话），
最后是整轮的字节与帧数。默认 origin 是中继，`PROBE_ORIGIN` 可换成 loopback 做对照，
`PROBE_N` 改样本数（默认 5）。

```sh
make probe-relay                                     # 默认：中继 origin
PROBE_ORIGIN=http://127.0.0.1:49443 make probe-relay  # 对照：loopback
PROBE_N=9 make probe-relay                           # 改样本数
```

卡片上的令牌名与真机测量卡对齐，两条通道读起来是一回事：

| 令牌 | 含义 | 出现位置 |
| --- | --- | --- |
| `dial` | 打开 socket 的耗时（DNS/TCP/TLS/Upgrade 合成一个数） | 传输建立 |
| `hello` | `hello` 的往返 | hello 往返 |
| `rtt` / `req` / `res` | 方法往返、请求字节、响应字节 | `session.list` / `session.titles` |
| `fetch` / `req` / `res` / `turns` | 基线抓取往返、请求字节、响应字节、回合数 | `session.snapshot` |

每个原始样本都打印，另给中位数与 p90（nearest-rank，算法与 [`scripts/measure-card.py`](../scripts/measure-card.py) 相同）。
字节是帧文本的 UTF-8 字节，不含 WebSocket 帧头；合计覆盖本轮全部 socket（含传输样本用的一次性连接）。

卡片声明的能力里包含 `frame.deflate.v1`：声明之后宿主才可能把大帧压成 binary 帧发出（payload 是
RFC 1951 裸 DEFLATE，解压后就是原本要发的 JSON 文本）。因此每个方法都同时报 wire 字节与解压后文本
字节，两者的比值就是压缩后的占比；合计另给 text/binary 帧数与解压失败帧数。对没实现该能力的宿主，
卡片照旧全是 text 帧——binary 帧数为 0、比值 100%，既有字段的名字与含义一个都没变。

一次性令牌只在 loopback 取：中继不把 `/remote-bridge/pair/token` 交到宿主（实测 HTTP 403），所以脚本先问
origin 自己，被拒就退回 `PROBE_TOKEN_ORIGIN`（默认 `http://127.0.0.1:49443`），卡片上写明这次是谁给的令牌。
卡片同时给出**新配对计数**（`pair.finish` 成功几次）；令牌、设备令牌、会话标题、提示词与帧体一律不打印。

传输固定走 HTTP/1.1 Upgrade：平台 WebSocket 不做 HTTP/2，脚本也不强制降级。卡片里的 ALPN 预检
（同时报 `h2` 与 `http/1.1`）只作证据——连接成功本身就是走 HTTP/1.1 的证明。

方法失败或必需值缺失（名册为空、没有 `updatedAt`、令牌取不到）时，脚本以非零退出码结束并在 stderr
写明原因（`hello-rejected`、`pairing-failed`、`transport-open-failed`、`missing-updatedAt` 等），
不拿 0 顶替实测值。

## UI 帧时间通道（`make bench-ui`）

`make bench` 是无头 release 进程（`Sources/RemoteKitBench`）：协议往返、顺序跟踪、重连策略都在它的管辖内，
SwiftUI 画的一帧不在。`make bench-ui` 补的正是这一段：Debug 产物 + 真手势 + 真宿主回合，由 XCTest 自己的 metric
与 App 自己的 `os_signpost` 区间一起出数字。

**诊断用途，不进 make check。阈值位置只有一条（openToInteractive 的钟表），本轮校准后仍是 nil：** Duo 上 tap → 可用 5 个样本 4.802–16.868 s（max/min 3.51），短会话对照里还出现 65.7 s 离群；噪声底比任何有意义的预算都宽，设了只会误报。校准数据见取证记录（`docs/evidence/2026-10-22/session-ui-frame-lane.md`）。

### 怎么跑

```sh
cd ios && xcodegen generate    # 工程逐文件列源码，新用例要重新生成
cd .. && make bench-ui UI_ORIGIN=ws://127.0.0.1:52852 UI_SESSION=session-…
```

参数全在根 `Makefile`；xcodebuild 的参数只出现在 `bench-ui` 那一条 recipe 里。

| 变量 | 默认 | 含义 |
| --- | --- | --- |
| `UI_ORIGIN` | 空（**必填**） | 设备能连到的宿主 origin；客户端自己补 `/ios/v1`，这里只写 origin |
| `UI_SESSION` | 空（**必填**） | 三个场景共用的长会话 id。不提供「名册第一行」回退：那是在猜哪场会话长 |
| `UI_STREAM_PROMPT` | 空（用用例里的源码常量） | `streamScroll` 发出去的那句提示词 |
| `UI_DEVICE` | Duo `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477` | 模拟器或真机 id；只做存在性检查，不新建 |
| `UI_DESTINATION` | `platform=iOS Simulator,id=$(UI_DEVICE)` | 走真机时改成 `platform=iOS,id=…` |
| `UI_DERIVED` | `build/dd-lane-harness`（相对 `ios/`） | 独立派生目录，不与别的车道抢产物 |
| UI_ONLY | WhaleUITests/SessionPerformanceUITests | 这条车道只跑这一个套（也可只跑某个用例：…/testPagingBack） |
| UI_EXTRA_ENV | 空 | 空格分隔的 Key=Value，与三个固定变量一起注入 .xctestrun；负向对照用 WhaleUITestControl=short-session / no-older-pages / still-scroll |
| UI_RESULT | 空（按时间戳落在 ios/build/） | 结果包路径；每轮把 xcresult 留在磁盘上再解析 |

缺 `UI_ORIGIN` 或缺设备时以退出码 2 结束，并在 stderr 写明缺哪个、怎么补。

### 环境变量怎么进 runner

本机实测 `TEST_RUNNER_<name>` 送不进 runner（见 [docs/ui-audit-2026-10-19.md](../docs/ui-audit-2026-10-19.md) 第 7 节）。
`make bench-ui` 因此先 `build-for-testing`，把变量写进生成的 `.xctestrun` 的 `EnvironmentVariables`，再
`test-without-building`。用例只读 `ProcessInfo.processInfo.environment`，两种投递方式都能跑。

变量名：`WhaleUITestOrigin`、`WhaleUITestSessionID`、`WhaleUITestStreamPrompt`。

### 三个场景与口径

| 场景 | 用户操作 | 工作量 | 入口 | 计时区间 | 内存 | 行为证据 |
| --- | --- | --- | --- | --- | --- | --- |
| openToInteractive | 真点名册行 roster-row-<id> 打开一场长会话 | 基线窗口 + 首屏构建 + 尾钉（不含进程启动） | 启动只带 -WhaleTab sessions 与 -WhaleSearch <id>；行存在后 startMeasuring()，再 tap（XCTClockMetric 的 manualStart） | 点开 → 首屏可用：输入框在、视口在尾部（无 Jump to the latest） | 不记（XCTMemoryMetric 在 manualStart 下 harvest 断言，见 23:05 运行） | 时钟停后上滑一下，Jump to the latest 必须出现（说明可滚动） |
| pagingBack | 上滑一屏再回到顶部 | 触发「加载更早一页」→ 宿主回一页 → 页插入头部并回锚 | 本轮走 `-WhaleOlderPage 1`（App 的 DEBUG 入口，调的是滚动到顶时同一个 store 方法）；真手势这一环本轮拿不到 reach，理由与四次失败运行见取证记录（`docs/evidence/2026-10-22/session-ui-frame-lane.md`） | history-prepend（插一页一段） + scrollDecelerationMetric（本轮无手势 → 无样本） | 不记 | 每次迭代都真插了一页：App 日志 AUTO 行的转写行数 220 → 336 → 463 → 566 |
| streamScroll | 输入框里敲一句要六千字的提示词并点发送，等 Interrupt turn 出现后开始上滑；每次滑动前记录控件是否还在，控件消失即停 | 一个真实宿主回合：帧到达 → 缓冲 → 落盘 → 正文重建，手势在其上 | 输入框 + 发送键（App 自己的 send，不是 fixture 泵）；不用 -WhalePrompt，理由见 STREAM.md（它会在基线快照落定前发出，快照路径清掉 turnRunning，控件整回合不出现） | stream-flush（每落一批一段） + scrollDecelerationMetric | 不记 | 至少 2 次滑动发生在回合仍在跑的时候（Lane.streamSwipesDuringTurn）；Jump to the latest 只汇报不断言（流式期每批都会把视口钉回尾部） |

### signpost 身份（固定，不随工程变）

| 项 | 值 |
| --- | --- |
| subsystem | `dev.dsh.whale.session` |
| category | `frame` |
| 区间（App） | `transcript-body`、`transcript-prose` |
| 区间（RemoteKit） | `stream-flush`、`history-prepend` |

- `transcript-body`：包住转录正文 body 的一次求值（流式时就是每落一批一次），元数据是行数。
- `transcript-prose`：包住 assistant 行的 Markdown 子树（AssistantRow 的 prose 支里那一句 Markdown(text)），元数据是字符数。
- `stream-flush`：每次落缓冲一对 begin/end，元数据 `reason=… merged=… chars=…`。
- `history-prepend`：每插入一页一对，元数据 `rows=… before=…`。

四个区间全在 `#if DEBUG` 里，连 `import os` 带调用点一起。

### 判定口径：只有钟表一条，且保持 nil

- 三个用例只报数字，**断言只针对行为**（页到尾部、手势确实离开尾部、真有宿主回合在跑）；唯一比较毫秒的位置是 Lane.openToInteractiveBudget，本轮为 nil。
- 阈值将来放在 `ios/UITests/SessionPerformanceUITests.swift` 的 `Lane` 块里（源码常量，不用环境变量），紧挨着它判定的 metric；
  本轮那个位置是 nil；从“诊断”到“门禁”因此是一处改动。

### 已知边界

- **Debug 数字不代表用户路径**。这条车道用 Debug，是因为自动化启动参数只在 `#if DEBUG` 里；钟表数只能在同一构型内前后对比、用来校噪声底，不能与 release 比较。
- **区间圈的是 body 求值，不是平台的布局与绘制**。SwiftUI 的渲染 pass 在区间之外；区间只说“这一刻这一页把视图树建了多少”。
- **`scrollDecelerationMetric` 在模拟器上不做数**：手势是合成的，样本为空是平台事实而不是通过。每次跑都会打印这次落在真机还是模拟器、以及该数字能说明什么（见 `SessionPerformanceUITests.setUp()`）。
- **streamScroll 花的是真 token**：Lane.streamIterations = 2。XCTest 每个 measure 块实际调用 iterationCount + 1 次并丢弃第一个样本，所以一次运行是 3 个真实宿主回合；每一轮结束都要等上一轮 Interrupt turn 消失，否则下一次发送会落在仍在跑的回合上。
- **XCTosSignpostMetric 每个迭代只出一条数，且是该窗口内最慢的那一次区间**（0.000353 s / 0.000640 s 分别等于第 3、4 次启动的单次最大值，见取证记录（`docs/evidence/2026-10-22/session-ui-frame-lane.md`））。单次 flush 的分布不在结果包里：本轮用 `xcrun xctrace record --template Logging` 抓 `OSSignpostIntervals`，再按 `merged=/chars=` 与 App 日志对齐，48 条对上的单次区间给出 <2k / 2k–10k 两个桶（0.13–0.64 ms，中位 0.225 ms）。
- **负向对照**：WhaleUITestControl=short-session / no-older-pages / still-scroll 只启用对应那一个对照用例，其余两个 skip；对照只报数字、不断言预算。
- **本轮不重跑 open**：上一轮 open 在第二次启动时撞上 App 的 UIKit 崩溃（_UIIntervalFromCGRect，见 RUN-1.md），按交接要求本轮最多两次迭代，且本轮只补流式与翻页两段。stream 两个 round 都 exit=0（每轮 3 个真实回合、每轮都满足“≥2 次滑动在回合中”）；paging 的插入样本走 DEBUG 入口拿到 2 条。缺口写在取证记录（`docs/evidence/2026-10-22/session-ui-frame-lane.md`）。
- **上一轮那条“目标会话没有更早的页”是错的**：宿主对 session-3b319edf 的 1.5 MiB 基线下还有 3 页（before=898 / 557 / 30，最后一页 hasMore=false）。拿到 0 older row(s) 的是 App 侧：它的转写缓存早已把这场会话走到第一条 entry（缓存 lastSeq=7791、1.58 MB），于是每次 reach 问的都是“比 seq 17 更早的行”。探针表与结论见取证记录（`docs/evidence/2026-10-22/session-ui-frame-lane.md`）。
- **真手势没能叫出 top reach**：四次运行（scrollViews.firstMatch 滑 1 次 / 3 次、窗口坐标拖拽 3 次、先让页面落定再拖）在这两场会话上都没有出现 Jump to the latest，App 日志也没有一条 SYNC history(；同一构建下 stream 场景的同一句 swipeUp 能带离尾部。本轮因此改走 `-WhaleOlderPage 1`，量到的仍是同一条插入路径；这一环按“未证明”记，不按“已证明”记。
- **长会话的前提在 open 里改成行为证据**：尾部由“没有 Jump to the latest”判定，可滚动由上滑后该控件出现判定；更早的页由 paging 场景去要 —— 本轮那次要页走的是 DEBUG 入口（见上），真手势那一环仍是缺口。
- **长会话首开的那条 UIKit 崩溃，2026-10-27 的两轮尝试没有复现**：HEAD 与崩溃当天构建共 45 次冷开零崩溃，慢路径（median 9.2 / 11.9 s）与大基线（4.01 MB / 420 行，比当天更大）都已恢复。不修的理由、五条残差与复跑配方见取证记录（`docs/evidence/2026-10-27/session-open-crash-repro.md`）。

## Team collaboration (team-hub)

The App is also the human member's entrance to team collaboration, which is a different authority
from the host: issues, assignments, review gates and questions live in a cloud service (team-hub)
specced in `team-hub/PROTOCOL.md` in the dsh-web repository, plus its addendum A1 for the five
member routes (`/api/v1/me`, the inbox, the question list, the activity stream, and the mention read
marker).

Set the hub's origin (the team sheet's own field, or **Settings -> Server**), then connect with your
Whale account. That path is the account service's `POST /v1/auth/assertion` — a five-minute ES256
assertion naming the account — followed by the hub's `POST /auth/account`, which opens the session of
the member already bound to that account. The account bearer never travels to the hub, and an account
no member has bound comes back `409 NOT_LINKED`, which the sheet says in words rather than as a
transport error.

GitHub stays as the optional second entry: §2's PKCE flow through `ASWebAuthenticationSession`,
returning on `whale://auth/callback`, drawn only in a build that has an OAuth App. Either way the
token pair lives in the Keychain under its own item and refreshes itself, so a launch opens on the
inbox instead of on a sign-in card.

What it does:

- **Inbox**: assigned to me, waiting for my review, questions addressed to me (§6), and unread
  mentions. One `GET .../inbox` answer; the socket only asks for a re-read.
- **Issues**: the team's list with §9's own filters, one issue's page with its comments, its
  activity stream (paged), and its waiting questions.
- **Creating and assigning**: a title, a description, an assignee and a reviewer. The assignee is a
  member or an agent, both from the hub's own lists (addendum A2.1 is the agent roster); an agent
  whose host is offline is still choosable and says so, because the card waits on that machine.
- **Reviewing**: approve, or send back with rework instructions, which §8 makes the whole message the
  host feeds to the agent.
- **Answering**: first response wins; the answer that arrives second says so and the prompt goes.
- **Push**: the APNs token this app already holds is registered with the hub as well as with the
  bridge, and a tapped team notification opens its issue.

What it does not do, on purpose: nothing here changes how the phone reaches your own host. The
bridge, the transcript, the board and the squads are read exactly as before, over exactly the same
socket. Tool permission approvals never enter the hub (§6's last invariant), so they are still
answered on the Mac or over the paired bridge.

There is no hub on this machine, so the tab also has a DEBUG fixture (`-WhaleTeamFixture 1`) that
fills every list with the same types the routes decode into, and the unit tests drive the client
against a URLProtocol fake plus JSON fixtures written from the specification.

## What this does not do

Scope is M2 plus the composer parity of section 10: prove the link, and give the
input box the attachments, permission mode, model and thinking effort the desktop
GUI has. It does not do push (M3), the capability manifest (M4), or session-level
gating (M5). It has no
`UIBackgroundModes` and no keep-alive, because its availability is deliberately
not built on the socket surviving: iOS reclaims it, the watchdog notices, and
the client redials and re-fetches a baseline.