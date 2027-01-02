# Whale · DeepSeek Harness (DSH) 手机遥控客户端

[English](README.md) | 简体中文

Whale 是开源的 iOS 与 Android 客户端，把手机连到正在运行的 DeepSeek Harness (DSH) 宿主。只要能连上宿主，就能在手机上看智能体会话的实时输出、回答提问与审批、切换模型、操作任务看板。模型、工具和代码执行都留在宿主上，手机只负责显示和控制。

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
  <strong>DeepSeek Harness (DSH) 智能体的原生手机遥控器</strong><br>
  <em>实时会话 · 审批与提问 · 任务看板 · 智能体小队 · 团队协作 · 通知 · 多宿主</em>
</p>

<div align="center">

[项目简介](#项目简介) · [功能](#功能) · [快速开始](#快速开始) · [兼容性](#兼容性) · [从源码构建](#从源码构建) · [常见问题](#常见问题) · [已知限制](#已知限制) · [文档](#文档) · [参与贡献](#参与贡献)

</div>

## 项目简介

Whale 是 DSH 的遥控器，由两个使用同一套协议的原生 App 组成。两端都只向宿主建立一条 WebSocket，设备支持时用硬件密钥配对，每次重连后重新读取宿主状态，因此宿主始终是唯一的事实来源。

| 会话列表 | 工具审批 | 任务看板 |
| --- | --- | --- |
| ![Whale 安卓端会话列表：按工作区分组，可筛选运行中与等待处理的会话](docs/screenshots/android/zh/sessions.png) | ![Whale 安卓端对话页：工具审批卡片，提供拒绝与允许一次](docs/screenshots/android/zh/approval.png) | ![Whale 安卓端任务看板：停在运行中一列](docs/screenshots/android/zh/board.png) |

图为安卓端深色主题，由界面测试用示例数据渲染，不是手机截屏。

### 按场景查找

| 场景 | 能力 | 入口 |
| --- | --- | --- |
| 盯一个长时间运行的任务，需要时介入 | 实时会话，配审批与提问卡片 | [实时会话](#实时会话与人工介入) |
| 安排工作、定时执行、重跑失败的卡片 | 五列任务看板，支持排程与子任务 | [任务看板](#任务看板与智能体小队) |
| 在手机上启动一名评审或整个小队 | 智能体小队、成员、运行与预设 | [智能体小队](#任务看板与智能体小队) |
| 回复同事、评审工单 | Team Hub 收件箱、工单与提及 | [团队协作](#团队协作) |
| 在笔记本和工作站之间切换 | 多台已配对宿主，凭据各自独立 | [配对与宿主](#配对宿主与安全) |
| 安装安卓版 | CI 发布的签名 APK | [快速开始](#快速开始) |
| 自己运行账号或中继服务 | Go 服务与 SQLite | [`Server/`](Server/README.md) |
| 运行个人自建中继（需配套源码版本） | 单个 Go 程序、一个 TLS 端口、本机邀请 | [个人自建操作手册](docs/standalone-relay.md) |

### 平台状态

| 组件 | 技术栈 | 状态 |
| --- | --- | --- |
| [iOS / iPadOS 客户端](ios/README.md) | SwiftUI 与 `RemoteKit` Swift 包，iOS 26.0+ | 已实现；已在 iPhone 真机验证 |
| [Android 客户端](android/README.md) | Kotlin、Jetpack Compose 与 Material 3，Android 12+（API 31） | 已实现；由 CI 构建、测试并签名；尚未通过真机验收 |
| [协议 v1](docs/protocol-v1.md) | `/ios/v1` 上的 WebSocket，JSON 文本帧，内层帧上限 10 MiB，不计 AEAD 信封膨胀 | 线路规格已冻结 |
| [账号与中继服务](Server/README.md) | Go 1.23、`net/http`、SQLite | 已实现；直连配对不需要它 |

## 功能

### 实时会话与人工介入

打开宿主上的任意会话，边生成边看。会话列表按工作区分组，并标出哪些正在运行、哪些在等你处理。

- **看得清的输出**：回复按 Markdown 渲染，代码高亮、表格可读；思考过程折叠并显示耗时；每次工具调用收成一张紧凑卡片，展开可看参数、差异或检索结果。
- **在手机上做决定**：工具审批和选择题、自由填写的提问都以卡片送达。每张卡只结算一次，未处理的请求在重连后会重新送达。
- **运行中随时控制**：切换模型与推理强度、调整权限模式、打断当前回合、从某条消息衍生会话，或向前翻阅历史。在支持 minor 23 能力的桥上，还能读取和编辑宿主消息队列、跨会话全局搜索、用 `@` 引用工作区文件、把非图像文件作为暂存回执发送，并按会话隔离草稿。Outbox 项保持同一 `requestId`、按 `optimisticId` 认领回声，并在 `session.queue` 中只按非空 `rpcId == requestId` 精确对账（绝不按文本匹配）。

### 任务看板与智能体小队

看板读写的是 DSH 桌面端同一份账本，任何一边的改动都会出现在另一边。

| 任务详情 | 智能体运行 | 设置 |
| --- | --- | --- |
| ![Whale 安卓端任务详情：提示词、运行设置与固定在底部的操作](docs/screenshots/android/zh/task.png) | ![Whale 安卓端智能体运行记录：运行中、已结束与失败](docs/screenshots/android/zh/agents.png) | ![Whale 安卓端设置首页：账号、已配对宿主与服务](docs/screenshots/android/zh/settings.png) |

- **五列看板**：新建、编辑、运行、重跑、归档与强制结束卡片，支持标签、子任务、单次或 cron 排程，并可为每张卡单独指定模型、推理强度与权限。只改模型会保留已存推理强度；显式钉住的模型被宿主拒绝时，执行在 Prompt 入队前失败，并在卡片执行记录中显示 `model-selection-failed`。
- **智能体小队**：浏览小队、成员与预设，启动单个成员或整个小队，并打开任意一次运行对应的会话。
- **子代理线程**：派生出的智能体在父会话下保留自己的线程，跟进它的工作不会丢掉主对话。

### 团队协作

Team Hub 是可选的云端服务，用来共享工单。收件箱汇总指派给你的工单、待评审、提问和未读提及；工单会镜像到任务看板。工具审批从不经过它。

### 可交互卡片（`ui.v1`）

智能体可以用一张自包含的网页来提问。Whale 在受限网络与跳转的沙箱 Web 视图里渲染它，把第一次操作作为工具结果返回，之后保留一份只读回执。

### 移动 Agent 运维台（minor 23）

在公告 minor 23 能力的桥上，Whale 在原有已配对 socket 上提供宿主运维（`PROTO=1`、`/ios/v1` 不变）。每个域独立按能力门控，宿主不提供时只降级本域：

- **会话工具**：按字节游标跟随 Job 输出与单次停止、带 `expectedUpdatedAt` 比较并交换（CAS）的定时任务增删改查/立即执行/历史、只读工作区文件浏览与搜索（带版本校验的文本预览与 hex 回退），以及交互终端。
- **终端留在宿主侧**：桥从不自行启动 shell（不使用 `node-pty`）。`detach` 或断线保留 shell 存活并丢弃未读输入、绝不重放；只有 `close` 会终止进程。重连后用宿主新 `snapshot` 重绘屏幕。
- **宿主设置页**：链路诊断、端点就绪度、不含令牌的设备列表与远程吊销（只认 `revoked:true`），以及只读插件清单。
- **跨端一致性规则**：子代理模型/档位切换由桥路由到 `subagents/selectModelByUser`，冷子代理停止在血缘复核后回退 `subagents/interruptByUser`；推送元数据（`hostTag`、`approvalId`、`questionKey`、`category`）在直连 APNs/FCM 与 `/v1/push/relay` 均发送并经服务端白名单过滤（见 `docs/protocol-v1.md` §42.6）。

### 系统集成

- **iOS**：实况活动与灵动岛、WidgetKit 小组件、控制中心控件、Siri 与快捷指令、分享扩展，以及 APNs。
- **Android**：支持带卡片操作的会话通知、Glance 小组件、应用快捷方式、分享草稿和 CameraX/ZXing 离线扫码配对，核心功能无需 Google Play 服务，不提供应用内购买。

### 配对、宿主与安全

- **一次性配对**：宿主签发的令牌 30 秒有效、只能用一次。手机对 P-256 挑战签名后，拿到自己的、可撤销的设备令牌。
- **扫码自动直连**：扫描公网配对二维码，保留自动选择。配套桥和手机会依次尝试同网段、公网 IPv6 和 IPv4 打洞的加密 UDP 直连。不用另配证书、端口映射或安装额外进程。保留中继用于信令与回退。这条路径不是 QUIC；仅局域网二维码不能提供外网访问。
- **地址发现与隐私**：IPv4 观测默认自动使用内置的 12 个公开 STUN 服务器（Cloudflare、Google、小米、哔哩哔哩、Nextcloud、HITV、斗鱼、BlackBerry、hot-chilli、VoIPBuster、SIPNET，端口覆盖 3478、19302、18000、443）。该服务可见源 IP、端口和随机事务标识，不接收凭据或消息。在宿主桥设置 `DSH_REMOTE_AUTO_DIRECT=lan` 可限制到局域网，`off` 禁用本扩展。适用边界见[传输状态](docs/transport-implementation-status.md)。
- **签名线路**：配套桥开启 `lanBind` 并获得公网地址后，一次扫码可同时保存局域网与备用公网线路。已配对手机从加密连接获取签名直连地址，条件允许时自动升级。设置 → 连接与诊断可查看实际线路、加密状态和耗时，或暂时限定线路。仅有局域网地址时，离家后仍需公网入口。
- **可选并行路径**：已配对手机可通过[宿主本机的 QUIC 监听器](Server/edge/README.md)直达电脑，也可用认证 UDP、TCP 同时拨出与区域回退。直连 QUIC 需要可达 UDP 端口、可信证书与相应系统能力。自建 [Rendezvous 副本](Server/go/README.md)可用 PostgreSQL 共享租约、签名目录与令牌摘要。
- **密钥留在设备上**：设备支持时，签名密钥存于 Secure Enclave 或 Android Keystore；设备令牌存于 Keychain 或由 Keystore 包装加密的存储。
- **多台宿主**：每台宿主有独立的凭据与缓存。可选的加密保险库在手机之间同步配对，服务端只保存密文。前台连接池汇总非活跃宿主的待批审批、待答提问与失败任务；推送偏好（`push.prefs`）逐台同步；本地「遗忘」与远端「吊销」是分开的两个动作，支持的长跑前会先做一次 `host.readiness` 就绪度预检。

## 快速开始

### 系统要求

- 一台装有 [`dsh-remote-bridge`](https://github.com/zhu1090093659/dsh-web/tree/main/packages/dsh-remote-bridge) 的 DSH 宿主，要求 DSH `>=0.3.0-rc.4`。桥接插件在 `dsh-web` 仓库，不在本仓。
- Android 12+ 手机，或 iOS 26.0+ 的 iPhone、iPad。
- 手机能连到宿主：同一网络、隧道或中继均可。

### 三步上手

1. **准备宿主**：运行 `dsh plugin --profile web add @linxin666/dsh-remote-bridge@latest` 安装桥接插件，然后重启 `dsh web`。聚合包 `@linxin666/dsh-web-all` 已包含它。
2. **安装 App**：Android 从 [Releases](https://github.com/zhu1090093659/whale/releases) 下载 APK——正式包会自动检查 GitHub Releases，并可在应用内下载、校验并安装更新，同时聚合展示当前版本与最新版本之间的全部更新说明；调试包仍需手动安装。iOS 需[从源码构建](ios/README.md#build-and-sign)，测试版消息发布在 [Discord](https://discord.gg/JdKTTdpUH)。
3. **配对**：在宿主上打开 **设置 → 远程连接**，显示配对二维码，再用 Whale 的连接页扫描。

没有桌面页面时，在宿主本机请求一个令牌，把返回内容和 origin 一起填进 Whale。只填 origin，例如 `ws://<host>:<port>` 或 `wss://<relay>`，`/ios/v1` 由客户端补全。

```sh
curl -s http://127.0.0.1:<port>/remote-bridge/pair/token
```

这个端点只应答本机回环请求，不能通过隧道访问。

## 兼容性

| 项目 | 支持范围 |
| --- | --- |
| 宿主 | DSH `>=0.3.0-rc.4`，并安装 `dsh-remote-bridge` |
| 协议 | `/ios/v1` 上的 v1；可选功能（含 minor 23 运维台与 `terminal.v1`）在握手时按 `hello.cap` / `hello.r.capabilities` 协商，不单独凭 `minor` 判断 |
| iOS / iPadOS | 26.0 及以上 |
| Android | 12（API 31）及以上 |
| Origin | `wss://` 不限；Android 只对回环、局域网与 `.local` 主机接受 `ws://` |
| 语言 | 英文与简体中文 |

## 从源码构建

`make help` 列出仓库的全部任务，完整步骤由各平台指南维护。

| 部分 | 需要 | 命令 | 指南 |
| --- | --- | --- | --- |
| 离线门禁 | macOS、Xcode 27.1、Node.js 20+、Python 3 | `make check` | [开发指南](docs/DEVELOPMENT.md) |
| iOS App | Xcode 27.1；签名需要 Apple 账号 | `xcodebuild` | [`ios/README.md`](ios/README.md#build-and-sign) |
| Android App | JDK 17、Android SDK 35 | `make android-test`、`make android-build` | [`android/README.md`](android/README.md#build-and-test) |
| 服务端 | Go 1.23+ | 在 `Server/go` 下运行 `go test ./...` | [`Server/README.md`](Server/README.md) |
| 形式化模型 | Java 21、TLA+ 工具、装有 `z3-solver` 的 Python | `bash formal/run.sh` | [`formal/REPORT.md`](formal/REPORT.md) |

### 仓库结构

```text
ios/                  iOS 客户端：SwiftUI App、小组件、分享扩展、RemoteKit 包
android/              Android 客户端：Compose App，协议、会话、看板、账号与团队各域
Server/               可选的 Go 账号与中继服务、SQLite 迁移
docs/                 协议、架构、功能、账号与法律文档
formal/               TLA+ 与 Z3 模型及报告
scripts/              离线门禁、协议探针、基准与真机辅助脚本
discord/              维护者运行的社区机器人，不属于 App
.github/workflows/    Android 检查与发布
.agents/notes/        决策记录
```

## 常见问题

**手机会运行模型或我的代码吗？** 不会。一切都在 DSH 宿主上运行，手机只发送提示词和决定，并显示结果。

**需要注册账号吗？** Android 无需登录即可配对，登录后可用加密配对保险库。Android 每份本地宿主列表最多配对 2 台使用官方中继的宿主，自建中继和纯局域网连接不限宿主数量。iOS 保留原有账号和订阅规则。

**配对提示令牌无效怎么办？** 令牌 30 秒过期且只能用一次。重新显示二维码再扫一次。

**不在家里的网络也能连吗？** 可以，通过桥接插件的中继或隧道，见[桥接插件文档](https://github.com/zhu1090093659/dsh-web/tree/main/packages/dsh-remote-bridge)。

**安卓提示无法安装更新，为什么？** Android 只接受同一把签名密钥的更新。装过本机调试包的手机要先卸载一次并重新配对，之后的版本可以直接覆盖安装。

**为什么安卓也用 `/ios/v1` 这个路径？** 它是已冻结协议的一部分，两端共用。

## 已知限制

- Android 目前都是预发布版。单测、Lint 和签名在 CI 中完成，但还没有通过真机验收。
- Android 可选 FCM 后台推送，需要构建时提供配置、手机具备可用的 Google Play 服务且宿主支持。无此条件仍可使用连接期间的本地提醒，通知偏好独立同步。
- 少数直接来自宿主或协议层的报错会显示英文原文。
- iOS 的折叠屏与窄屏布局没有在真机上验证；验收只在一台 iPhone 17 上进行。
- minor 23 运维台、交互终端、多宿主池、通知按钮对账与看板模型修复已有 Vitest/Android JVM 单测覆盖，但**本轮未在物理手机或在线交互式宿主上做端到端验收**。本轮执行环境为 Windows，iOS Swift 源码、`RemoteKitTests` 与 `Localizable.strings` 未用 Xcode 编译，也未在 iOS 上运行。
- Android 切机为保持同宿主不出现两条 socket，会先退役目标池连接再建新主连接。这会在桥上形成真实的 `pairedClients=0` 窗口，期间新主连接完成配对前未结算审批认领可能被撤回（已通过源码确认，未做真机验证）。
- 定时任务要求宿主挂载 `schedule` 域，而默认 web profile 常未挂载（回 `schedule-unavailable`）。桥与 `Server/go` 的推送元数据白名单中继透传代码已交付，但公网账号服务是否已部署该版本、以及经中继的真实 APNs/FCM 端到端投递本轮均未验证；实际收到的通知若缺确切 `approvalId`，审批按钮仍安全失败、点横幅只打开会话。
- 官方 App 在 App Store 的分发不含欧盟地区，这不影响源码的许可证。

## 文档

`docs/`、`Server/`、`discord/` 下的文档和决策记录是中文，两份平台指南是英文。完整清单见[文档索引](docs/README.md)。

| 文档 | 语言 | 内容 |
| --- | --- | --- |
| [`ios/README.md`](ios/README.md) | 英文 | iOS 构建、签名、配对、启动参数与测量通道 |
| [`android/README.md`](android/README.md) | 英文 | Android 构建、多宿主配对、通知与发布 |
| [`docs/protocol-v1.md`](docs/protocol-v1.md) | 中文 | 冻结的线路规格：信封、方法、主题、错误、配对与扩展 |
| [`docs/FEATURES.md`](docs/FEATURES.md) | 中文 | 功能行为细节 |
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | 中文 | 系统平面、协议内核、安全与服务端 |
| [`docs/android-architecture.md`](docs/android-architecture.md) | 中文 | Android 各域职责、恢复与安全边界 |
| [`docs/DEVELOPMENT.md`](docs/DEVELOPMENT.md) | 中文 | 工具链、构建通道、真机验证与门禁 |
| [`docs/account-and-subscription.md`](docs/account-and-subscription.md) | 中文 | 账号、订阅与权益契约 |
| [`Server/README.md`](Server/README.md) | 中文 | 服务概览、部署与安全模型 |
| [`Server/go/README.md`](Server/go/README.md) | 中文 | 端点、环境变量与中继准入 |
| [`docs/legal/README.md`](docs/legal/README.md) | 中文 | 法律页面的正文源，以及运营者需要填写的内容 |
| [`formal/REPORT.md`](formal/REPORT.md) | 中文 | 模型、反例与修复 |

## 参与贡献

- 提交前运行 `make check`。改动 `android/` 时另跑 `make android-test`，改动 `Server/go` 时跑 `go test ./...`，改动 `discord/` 时跑 `node --test discord/test/ discord/bot/test/`。
- 两个客户端都不得引入 Tailscale 或其他 VPN、传输框架，它们只使用普通 WebSocket。
- 不要提交凭据、签名密钥、配对令牌、`google-services.json` 或 `docs/evidence/` 下的任何内容。
- 非平凡的决策按[说明](.agents/notes/README.md)记录到 `.agents/notes/`。

## 许可证

Apache License 2.0，见 [`LICENSE`](LICENSE) 与 [`NOTICE`](NOTICE)。Copyright 2026 zhu1090093659。第三方库遵循各自的许可证。
