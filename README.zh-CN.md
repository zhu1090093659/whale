# Whale

[English](README.md) | 简体中文

Whale 是 **DeepSeek Harness (DSH)** 的开源移动遥控客户端。它通过协议 v1（WebSocket 上的 JSON 帧）连接运行中的 DSH 宿主，让你在手机上跟进智能体会话、回答提问与审批、切换模型与推理力度、协调多代理工作。Whale 是遥控器，不是端侧智能体运行时：模型推理、工具调用与代码执行都留在宿主上。

iOS 客户端位于 [`ios/`](ios/)，原生 Android 客户端位于 [`android/`](android/)。两端实现同一套协议 v1：相同帧信封、配对流程与 WebSocket 路径（`/ios/v1` 为兼容线路保持不变的既有路径）。Android 使用 Kotlin、Jetpack Compose，最低支持 Android 12（API 31）。

## 平台状态

| 组件 | 位置 | 技术栈 | 状态 |
|---|---|---|---|
| iOS / iPadOS 客户端 | [`ios/`](ios/) | SwiftUI + `RemoteKit` Swift 包，部署目标 iOS 26.0+ | 已实现；已在 iPhone 物理真机验证 |
| Android 客户端 | [`android/`](android/) | Kotlin + Jetpack Compose / Material 3，Android 12+（API 31） | 源码已实现；仍需构建与设备验证 |
| 协议 v1 | [`docs/protocol-v1.md`](docs/protocol-v1.md) | WebSocket（`GET /ios/v1`）、JSON 文本帧、单帧上限 10 MiB | 已冻结线路规格 |
| 账号与中继服务 | [`Server/`](Server/) | Go 1.23（`net/http` + `modernc.org/sqlite`） | 已实现（直连宿主配对不依赖它） |

## 核心能力

**协议层能力（与平台无关）：**

- **实时会话与流式渲染：** 按连接序号跟踪与缺口检测（`SeqTracker`）、断线重连退避与快照追平、流式 token 渲染、带耗时的思考块折叠、语法高亮代码块、GFM 表格，以及入参/差异对比/检索结果等结构化工具卡片。
- **人机协同控制：** 交互式提问卡片（单选、多选、自由输入、跳过）与工具审批卡片，具备一次性结算与防重放；会话中切换模型与推理力度；一键打断、追问排队与历史分页回溯。
- **多代理编排：** 子代理嵌套线程、按工作区与运行态分组的名册、Squads 小队通讯录与派发，以及五列任务看板（含定时调度与层级子任务）。
- **团队协同：** Team Hub 公开/私有频道、`@` 提及、统一可操作收件箱，以及与看板镜像联动的工单系统。
- **受控微前端（`ui.v1`）：** 智能体可下发独立交互卡片，在受控沙箱 Web 视图（iOS 上为 `WKWebView`）中渲染，限制网络与外跳策略，事件经消息桥作为工具结果回传宿主；提交后锁定为只读回执，并按视口感知回收离屏实例。
- **配对与安全：** 宿主回环地址签发的一次性 bootstrap token（30 秒有效）、P-256 挑战应答配对（`pair.begin` → 签名 nonce → `pair.finish`，有 Secure Enclave 时使用硬件密钥）、设备令牌存 Keychain，以及可选的零知识云端配对保险库（端侧 AES-GCM 加密）。

**平台系统集成：** iOS 提供实况活动、WidgetKit、控制中心、Siri/快捷指令、分享扩展与 APNs；Android 提供进行中会话通知、在线卡片通知操作、Glance 小组件、快捷方式、分享草稿、CameraX/ML Kit 扫码配对、FCM、Google Play Billing，以及带 CSP 加固的 `ui.v1` WebView。

## 仓库结构

```text
ios/                  iOS 客户端：SwiftUI App、小组件、分享扩展、RemoteKit Swift 包、project.yml
android/              Android 客户端：Compose App、协议/会话/编排/账号域、小组件与通知
Server/               可选后端服务：
  go/                 Go 模块，含 cmd/accountservice 与 cmd/relayservice
  migrations/         SQLite 数据库迁移
docs/                 协议、架构、特性、账号与法律规格（主要为中文）
formal/               TLA+ 与 Z3 形式化模型及验证报告
scripts/              离线门禁、宿主/中继探针、基准测试与设备辅助脚本
discord/              维护者自用的 Discord 社区机器人（Node.js 运维工具，不属于 App）
.agents/notes/        单次变更决策记录（中文）
Makefile              统一任务入口（make help）
LICENSE, NOTICE       Apache License 2.0 与版权归属声明
```

原始真机日志与截图（`docs/evidence/`）仅作本地验收证据留存，已由 `.gitignore` 排除，不对外发布。

## 连接 DSH 宿主

宿主侧桥接服务**不在**本仓，而是 DSH 宿主插件生态中的 `dsh-remote-bridge`（见 [`dsh-web`](https://github.com/zhu1090093659/dsh-web) 仓库的 `packages/dsh-remote-bridge`）。

1. **Origin 地址：** 在 Whale 中填写手机可达的宿主 origin（局域网地址、隧道或中继，例如 `ws://<host>:<port>` 或 `wss://<relay>`）。只填 origin——`/ios/v1` 路径由客户端自动拼接。
2. **在宿主本机签发 bootstrap token：** `GET /remote-bridge/pair/token` 同时校验来源 socket 为 loopback 且 `Host` 头指向本机，因此必须在宿主本机请求（例如 `curl -s http://127.0.0.1:<port>/remote-bridge/pair/token`，不能走公网隧道签发）。token 有效期 30 秒，首次使用即作废。
3. **完成配对：** 在 App 中填入 origin，并粘贴 token / bootstrap JSON，或扫描包含它们的二维码。配对流程为 `pair.begin` → 对解码后的 nonce 做 P-256 签名 → `pair.finish`，签发的设备令牌存入平台安全存储（iOS Keychain；Android 由 Keystore 包装加密）。

直连自己 DSH 宿主的 WebSocket 配对**不需要**运行 `Server/` 里的 Go 账号服务。只有在使用云端账号登录（Apple / GitHub）、跨设备加密配对库同步、APNs/FCM 推送中继凭据、App Store/Google Play 订阅权益或自建中继 grant 时，才需要 `Server/` 的账号与中继服务。

## 构建与测试

`make help` 列出仓库任务入口。大部分本地门禁在 macOS 上离线即可运行，不需要真机或模拟器。

### 离线检查（建议先跑）

前置条件：macOS + Xcode 27.1（Swift 6 工具链、iOS 26.0+ SDK）用于 Swift 测试，Node.js 20+ 与 Python 3 用于脚本。

```sh
make check        # make structure + make test + make alignment
make test         # cd ios && xcrun swift test（在 macOS 上跑 RemoteKitTests，无需模拟器）
make bench        # release 模式的 RemoteKitBench 微基准
```

### iOS App 构建与签名

仓库已提交生成好的 `ios/Whale.xcodeproj`，日常构建**不需要**安装 XcodeGen。只有修改了 `ios/project.yml` 需要重新生成工程时才用（`cd ios && xcodegen generate`）。SwiftPM 会拉取 `project.yml` 声明的第三方包（`swift-markdown-ui`、`iconoir-swift`）并构建本地 `RemoteKit` 包。

**无签名编译检查（无需 Apple 开发者账号）：**

```sh
cd ios
xcodebuild -project Whale.xcodeproj -scheme Whale \
  -sdk iphoneos -destination 'generic/platform=iOS' -configuration Debug \
  CODE_SIGNING_ALLOWED=NO build
```

**用你自己的开发者账号真机签名：** `ios/project.yml` 默认写的是原作者的 App ID（`dev.dsh.Whale`、`dev.dsh.Whale.WhaleWidgets`、`dev.dsh.Whale.WhaleShare`）和 App Group `group.dev.dsh.Whale`，示例里的团队号为 `P7595YVTRB`。Apple 不允许另一个团队重复注册已被占用的 bundle ID，因此用你自己的账号签名需要：

1. 把 `ios/project.yml` 里的 `bundleIdPrefix` 和三个 `PRODUCT_BUNDLE_IDENTIFIER` 换成你自己域名下的标识。
2. 把三个 entitlements 文件（`ios/App/Whale.entitlements`、`ios/Widgets/WhaleWidgets.entitlements`、`ios/ShareExtension/WhaleShare.entitlements`）以及 `ios/Sources/RemoteKit/SharedSnapshot.swift` 里的 `group.dev.dsh.Whale` 换成你自己团队下注册的 App Group ID。
3. 重新生成工程（`cd ios && xcodegen generate`），并去 Apple Developer 后台手动注册该 App Group——Xcode 自动签名能建 App ID 和描述文件，但不会替你创建 App Group（细节见 [`ios/README.md`](ios/README.md)）。
4. 构建并安装：

   ```sh
   cd ios
   xcodebuild -project Whale.xcodeproj -scheme Whale \
     -sdk iphoneos -destination 'generic/platform=iOS' \
     -configuration Debug -derivedDataPath build/dd-foundation \
     DEVELOPMENT_TEAM=<你的团队ID> CODE_SIGN_STYLE=Automatic -allowProvisioningUpdates build
   ```

推送通知（APNs）、Apple 登录和应用内购还需要你自己的 App Store Connect 应用、APNs 密钥与对应服务端配置。

### Android 构建与测试

前置条件：JDK 17 与 Android SDK 35。仓库已提交 Gradle Wrapper，不需要 Android Studio 生成工程。

```sh
make android-test   # 协议、会话、编排、账号与 Team 域的 JVM 单元测试
make android-build  # 构建 Debug APK
```

`android/app/google-services.json` 明确不入库。存在该文件时才启用可选 Google Services 插件并生成 FCM 资源；没有它仍可编译，远程推送显示未配置。Play 购买校验与 Pub/Sub 通知所需服务端配置见 [`docs/account-and-subscription.md`](docs/account-and-subscription.md)。

推送到 `main` 且改动了 `android/` 时，CI 会把签名后的 APK 以预发布版本发到 [Releases](https://github.com/zhu1090093659/whale/releases)；签名与版本规则见 [android/README.md](android/README.md#releases)。

### 后端服务（`Server/`）

需要 Go 1.23+，不依赖 CGO 或外部 Web 框架（`CGO_ENABLED=0` 可出静态二进制）。

```sh
cd Server/go
go vet ./...
go test ./...
CGO_ENABLED=0 go build -trimpath -o account-service ./cmd/accountservice
CGO_ENABLED=0 go build -trimpath -o relay-service ./cmd/relayservice
```

`accountservice` 启动时必须配置 `DATABASE_PATH` 和 `APPLE_BUNDLE_ID`（缺省 `HOST=127.0.0.1`、`PORT=8787`）；所有凭据与可选登录提供方都通过环境变量注入（完整表见 [`Server/go/README.md`](Server/go/README.md)）。`/legal/privacy` 与 `/legal/terms` 读取 `docs/legal/*.md` 并用环境变量 `CONTACT_EMAIL` 替换 `{{CONTACT_EMAIL}}`。如果你要对外运营公开服务，请先阅读 [`docs/legal/README.md`](docs/legal/README.md)：法律文本里还有标为「待填」的运营主体字段（法定名称、地址、适用法域等），必须填你自己的主体信息。

### 形式化模型与社区机器人

- `formal/` 存放 TLA+ 与 Z3 模型及复跑脚本 `bash formal/run.sh`。脚本依赖 Java 21（`openjdk@21`）、`tla2tools.jar` 与装有 `z3-solver` 的 Python 环境；可用环境变量 `JAVA`、`TLA_JAR`、`PYTHON`、`STATES_ROOT` 覆盖默认值（默认指向维护者本机的 `/tmp/formal-tools` 与 Homebrew 路径）。详见 [`formal/REPORT.md`](formal/REPORT.md)。
- `discord/` 是维护者社区运维工具，其测试可离线运行：`node --test discord/test/ discord/bot/test/`；实际运行机器人需要你自己的 Discord token（放在仓库之外）。

## 文档导航

`docs/` 下的规格与 `.agents/notes/` 下的决策记录以中文为主；`README.md` 与 `ios/README.md` 为英文。

| 文档 | 语言 | 内容 |
|---|---|---|
| [`docs/protocol-v1.md`](docs/protocol-v1.md) | 中文 | 冻结的协议 v1 线路规格：信封、方法、主题、错误码、配对、能力协商与扩展 |
| [`ios/README.md`](ios/README.md) | 英文 | iOS 模块拓扑、XcodeGen 与签名细节、App Group、配对、DEBUG 启动驱动与测量通道 |
| [`android/README.md`](android/README.md) | 英文 | Android 模块拓扑、构建测试与 FCM/Play 配置 |
| [`docs/android-architecture.md`](docs/android-architecture.md) | 中文 | Android 数据域边界、安全与系统集成决策 |
| [`Server/go/README.md`](Server/go/README.md) | 中文 | Go 账号与中继服务参考：端点、环境变量、限流与中继准入 |
| [`Server/README.md`](Server/README.md) | 中文 | 服务端概览、构建命令与部署说明 |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | 中文 | 三平面架构（直连控制面、中继面、账号/管理面）与安全边界 |
| [`docs/FEATURES.md`](docs/FEATURES.md) | 中文 | 功能行为与交互规格 |
| [`docs/account-and-subscription.md`](docs/account-and-subscription.md) | 中文 | 账号、订阅与权益契约 |
| [`docs/legal/README.md`](docs/legal/README.md) | 中文 | 隐私政策与服务条款正文源说明及运营者待办 |
| [`formal/REPORT.md`](formal/REPORT.md) | 中文 | 形式化模型、反例与修复验证报告 |

注意：`docs/` 下部分历史文档仍描述早期构建通道或已退役的根目录 Tailscale 测量包（根 `Package.swift`，已于 `79d9334` 删除）。当前可用的构建命令以本 README、`ios/README.md`、`Server/go/README.md` 和 `make help` 为准。

## 路线图

- **Android 验证：** 原生源码已落地；发布前仍须跑完整 Gradle/JVM 门禁与物理真机的 UI、配对、FCM、Play 验收。外部 `dsh-web` 桥须实现协议 v1 §40 才能端到端使用 FCM。
- **非目标：** 在手机上跑模型或直接执行智能体工具。Whale 始终定位为 DSH 宿主的遥控器。

## 参与贡献

- 提交前跑 `make check`。改动 `Server/go` 时另在 `Server/go` 下跑 `go test ./...`；改动 `discord/` 时跑 `node --test discord/test/ discord/bot/test/`。
- 保持两个移动客户端不链接 Tailscale 或其他 VPN/传输框架；它们只讲 WebSocket 协议 v1。
- 绝不提交凭据、`.p8` 密钥、配对 token 或 `docs/evidence/` 产物。
- 非平凡的设计、流程或测试策略决策按 [`.agents/notes/README.md`](.agents/notes/README.md) 记录在 `.agents/notes/`。

## 开源许可

Whale 基于 **Apache License 2.0** 开源；见 [`LICENSE`](LICENSE) 与 [`NOTICE`](NOTICE)。

Copyright 2026 zhu1090093659。

通过 SwiftPM 与 Go modules 拉取的第三方库遵循其各自的许可证，许可证正文以各依赖仓库为准。

官方 Whale App 在 App Store 的分发排除欧盟地区；该 App Store 分发策略与约束本仓库源码的 Apache-2.0 许可证相互独立。