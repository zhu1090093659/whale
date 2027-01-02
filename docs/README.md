# Whale 文档 · 总目录

<p align="center">
  <strong>Whale（DeepSeek Harness (DSH) 手机遥控客户端）的规格、架构与开发文档</strong><br>
  <em>功能 · 架构 · 协议 · 开发 · 账号与订阅 · 审核 · 历史记录</em>
</p>

第一次了解 Whale，先读[根 README](../README.zh-CN.md)。这里收录的是更深一层的内容：怎么工作、接口怎么约定、怎么构建和验证。

<div align="center">

[按目的查找](#按目的查找) · [现行文档](#现行文档) · [协议与契约](#协议与契约) · [平台与服务指南](#平台与服务指南) · [上架与法律](#上架与法律) · [历史记录](#历史记录) · [维护规则](#维护规则)

</div>

## 按目的查找

| 我想 | 先读 | 再读 |
| --- | --- | --- |
| 搭好环境并跑通检查 | [DEVELOPMENT.md](DEVELOPMENT.md) | [ios/README.md](../ios/README.md)、[android/README.md](../android/README.md) |
| 弄清某个功能该怎么表现 | [FEATURES.md](FEATURES.md) | [ui-liquid-glass.md](ui-liquid-glass.md) |
| 理解系统怎么分层、数据怎么走 | [ARCHITECTURE.md](ARCHITECTURE.md) | [android-architecture.md](android-architecture.md) |
| 实现或修改一个协议方法 | [protocol-v1.md](protocol-v1.md) | [contract-dsh-api.md](contract-dsh-api.md) |
| 部署账号或中继服务 | [Server/README.md](../Server/README.md) | [Server/go/README.md](../Server/go/README.md) |
| 运行个人自建中继 | [安装、邀请与故障排查](standalone-relay.md) | [实施方案](plan-standalone-relay.md) · [验证边界](transport-implementation-status.md) |
| 发布新版本（iOS / Android / 双端迭代） | [release-process.md](release-process.md) | [android/README.md 的 Releases 一节](../android/README.md#releases) |
| 准备 App Store 提交 | [app-review-notes.md](app-review-notes.md) | [asc-manual-checklist.md](asc-manual-checklist.md) |
| 知道某个设计为什么这样定 | [.agents/notes/](../.agents/notes/README.md) | 下方的历史记录 |

## 现行文档

随代码一起更新，描述当前状态。

| 文档 | 内容 |
| --- | --- |
| [FEATURES.md](FEATURES.md) | 功能行为细节：会话流、工具卡片、看板、小队、微前端、系统集成、多宿主、移动 Agent 运维台（minor 23）与订阅 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 三个平面的拓扑、RemoteKit 协议内核、安全模型、Go 服务端、渲染沙箱与多宿主/双向终端桥接架构 |
| [android-architecture.md](android-architecture.md) | Android 各域职责、连接恢复、安全、推送与验收边界 |
| [DEVELOPMENT.md](DEVELOPMENT.md) | 工具链、构建通道、真机验证、门禁与提交规则 |
| [release-process.md](release-process.md) | 统一双端发版流程：分支回合、版本递增、快照与 CI、TestFlight 可装判据、授权边界 |

## 协议与契约

两端和服务端共同遵守的约定。已冻结的内容只能追加，不能改动既有含义。

| 文档 | 状态 | 内容 |
| --- | --- | --- |
| [protocol-v1.md](protocol-v1.md) | 已冻结，只追加扩展 | 协议 v1 的唯一规格：信封、方法、主题、错误、配对、能力协商与各项扩展（最新追加 §42–§44：minor 23 运维台/终端/推送偏好、子代理寻址与重连对账、看板模型与失败语义） |
| [contract-dsh-api.md](contract-dsh-api.md) | 勘察快照（DSH 0.2.0-rc.2） | DSH 宿主自身的 HTTP 与 WebSocket 接口 |
| [account-and-subscription.md](account-and-subscription.md) | 生效中 | 账号 API、数据库表、订阅与权益、配对保险库、推送中继、Google Play |
| [ui-liquid-glass.md](ui-liquid-glass.md) | 生效中 | iOS 的视觉与控件规范 |
| [measurement-protocol.md](measurement-protocol.md) | 历史规格 | 已退役的锁屏测量仪的实测步骤 |

## 平台与服务指南

| 文档 | 内容 |
| --- | --- |
| [ios/README.md](../ios/README.md) | iOS 构建、签名、配对、启动参数与测量通道（英文） |
| [android/README.md](../android/README.md) | Android 构建、配对、FCM、Play Billing 与发布（英文） |
| [Server/README.md](../Server/README.md) | 服务端概览、部署、管理页与安全模型 |
| [Server/go/README.md](../Server/go/README.md) | 端点、环境变量与中继准入 |
| [discord/README.md](../discord/README.md) | 社区频道开通与反馈归集 |
| [discord/bot/README.md](../discord/bot/README.md) | 反馈机器人 |
| [formal/REPORT.md](../formal/REPORT.md) | TLA+ 与 Z3 模型、反例与修复 |

## 上架与法律

| 文档 | 内容 |
| --- | --- |
| [app-review-notes.md](app-review-notes.md) | 提交给 App Store 审核的中英文说明 |
| [asc-manual-checklist.md](asc-manual-checklist.md) | App Store Connect 里需要人工完成的配置 |
| [legal/README.md](legal/README.md) | 法律页面的来源，以及运营者需要填写的内容 |
| [legal/privacy-policy.md](legal/privacy-policy.md) | 隐私政策正文，由账号服务渲染 |
| [legal/terms-of-service.md](legal/terms-of-service.md) | 服务条款正文，由账号服务渲染 |

## 历史记录

以下文档保留写成时的状态，不随代码更新，其中的路径和命令可能已经失效。

### 方案

- [plan-ios-remote.md](plan-ios-remote.md)：iOS 遥控器的总体任务与里程碑。
- [plan-ios-rooms.md](plan-ios-rooms.md)：会话房间与子代理线程。
- [plan-ios-platform.md](plan-ios-platform.md)：灵动岛、小组件与通知。
- [plan-ios-agents.md](plan-ios-agents.md)：智能体名册与派发。
- [plan-foldable-adaptation.md](plan-foldable-adaptation.md)：折叠屏适配。
- [plan-interactive-replies.md](plan-interactive-replies.md)：`ui.v1` 可交互回复。
- [plan-prose-annotation.md](plan-prose-annotation.md)：正文选择与批注。
- [plan-transport-latency.md](plan-transport-latency.md)：跨洋传输提速。

### 审计与验收

- [ui-audit-2026-10-19.md](ui-audit-2026-10-19.md)：iOS 界面审计。
- [ui-liquid-glass-audit.md](ui-liquid-glass-audit.md)：视觉改造的验收结论。
- [feedback-2026-11-02-ui-group.md](feedback-2026-11-02-ui-group.md)：一轮界面反馈的处理。
- [m2-acceptance.md](m2-acceptance.md)：M2 阶段端到端验收。
- [ios-m2-evidence.md](ios-m2-evidence.md)：iOS 闭环与后台挂起恢复。
- [device-evidence-2026-11-01.md](device-evidence-2026-11-01.md)：真机验证记录。

原始日志和截图在本机的 `docs/evidence/`，因为可能含有会话内容而不进版本库。

## 维护规则

- **一个事实只写一处**：细节写在归属文档，其他地方用链接引用。
- **现行文档写当前状态**：为什么这样改写进[决策记录](../.agents/notes/README.md)，不写进这里。
- **语言**：`docs/`、`Server/`、`discord/` 用中文；两份平台 README 用英文；根 README 中英两份同步修改。
- **链接必须有效**：`make structure` 会检查相对链接。
