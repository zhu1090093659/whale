# Agent Note: 先把入口做出来，再谈实时——iOS 生态接入的五条裁定

Status: implemented

## Problem

用户要 Whale「跟 iOS 的生态体系完全结合起来」：灵动岛、快捷指令、小组件这一路。这不是加装饰，而是两个既存事实撞在一起。

1. **App 在系统层不存在。** 只有应用与 UI 测试两个 target，没有 URL scheme、没有 App Intent、没有扩展、没有通知（2026-10-21 `grep` 零命中）。灵动岛、小组件、快捷指令缺的是入口本身，不是样式。
2. **socket 只在 App 活着的进程里。** [Info.plist](../../../../ios/App/Info.plist) 明确不申 `UIBackgroundModes` 并写了理由（后台模式只会掩盖这个 App 存在的意义——重连路径），[WhaleApp.swift](../../../../ios/App/WhaleApp.swift) 在场景切换时主动断链。

于是"系统替我看着会话"有一道物理上限：任何入口显示的要么是刚更新的事实（进程活着），要么是一份快照，要么必须靠推送。把三种保质期混为一谈，做出来的就是一排会撒谎的组件。

## Decision

方案与逐条核实证据见 [docs/plan-ios-platform.md](../../../../docs/plan-ios-platform.md)，落地拆成 P0-P4 五个阶段。五条裁定：

1. **按紧迫度分配入口面积，不按实现难度。** L0（审批两分钟沉默等于拒绝、timed 提问带 `expiresAt`）> L1（`agentRunning`）> L2（`turn-end`）> L3（名册看板）。今天 L0 只有屏内一张卡，离开 App 完全不可见——这是最大的一处断点，也是推送那一节刻意留白的洞。
2. **P0 一个 target 都不加。** URL scheme + 深链 + 图标快捷方式 + 六个 App Intent + Siri 短语 + Spotlight 索引全部落在 App target 内，零 entitlement、零协议改动，交付的是"系统里真的有这个 App"。[词汇与落地的取舍见另一条记录](../architecture/2026-10-21-deep-links-and-system-entry-points.md)。
3. **Live Activity 与小组件一起做，因为 UI 都长在 widget extension 里。** 「只做灵动岛」不是更小的方案，它跟小组件共用同一块新地基（新 target + App Group）。
4. **实况卡必须允许自己变旧。** `ActivityContent.staleDate` 是硬要求：没有推送时它终将停止更新，让它到点标旧，比让一张死了二十分钟的卡继续显示"正在跑"更诚实。
5. **推送与 L0 耦合，先答再实现。** 协议 §3 与 §11.3 规定只有在至少一个已配对客户端在线时桥才认领审批/提问，所以手机挂起后 L0 根本不会流到这台手机上。不改认领语义，推送只能救 L1/L2——[协议那一节](../../../../docs/protocol-v1.md) 把这条写成显式的已知限制。

## Alternatives considered

**加后台 socket / keep-alive 换真实时。** 落选：那条"不加后台模式"的注释是决策不是疏漏，iOS 也不保证后台 socket 存活；用户看到的会是随机断掉的实时，比诚实的快照更坏。

**把会话状态搬到服务器，手机上只读服务器。** 落选：第二权威。协议 v1 的全部设计前提是宿主唯一权威（§14 不伪造跨会话全局表、§24 不按启发式判过期），服务器存一份就变成"哪份是真的"需要仲裁。

**先做推送，再补入口。** 落选：通知点开去哪？入口是眼睛、推送是电话。而且推送最贵（账号密钥 + 协议新章节 + 宿主侧发送器 + 隐私口径），不该压在第一个里程碑上。

**一次性做完所有入口。** 落选：App Group 能否自动签出当时未验证，一旦签不出来整批报废。分阶段让第一个交付完全不依赖 entitlement。

**只做灵动岛（用户第一个提到的）。** 落选：Live Activity 的 UI 必须长在 widget extension 里，跳不过新 target 与 App Group；单独做等于把地基和成品焊死在一起，验不出失败在哪一层。

**BGAppRefreshTask 轮询当"穷人的推送"。** 暂列备选：系统不保证时点，且会撞上同一条 Info.plist 否决，要采用必须先改写那条注释。

## Consequences

- 工程从 2 个 target 变 4 个；签名从通配 profile 改为团队托管（[取代记录](../architecture/2026-10-21-signing-capabilities-and-wildcard.md)）。
- P0-P3 全部落地，P4 的协议与桥侧已交付、客户端已接线，但**一次真实投递都没证明过**：没有 `.p8` 密钥，实测只到 `403 InvalidProviderToken`。
- **真机证据仍然是零。** App Group 标识符必须人工在开发者门户注册，在那之前带签名的设备构建通不过，所有真机行为（深链推页、小组件渲染、灵动岛、分享面板、通知点开）都只有代码与产物证据。
- 两处刻意留白写在这里免得被当成遗漏：**L0 的离线覆盖**（要先改 §3/§11.3 认领语义）、**灵动岛上的按钮**（要先承认 intent 对扩展可见这件事意味着把连接与凭据带进扩展，得先拆）。
- 一处偏离：回答待答提问是"选提问 + 说选项"而不是下拉枚举，因为 AppEntity 的选项 query 看不到同一个 intent 的另一个参数（SDK 无此能力）。
