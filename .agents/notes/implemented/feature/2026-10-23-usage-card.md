# Agent Note: 用量那行变成可点控件，卡片按三块画

Status: implemented

## Problem

[UsageLine](../../../../ios/App/ComposerControls.swift) 是一行读数：几回合、花掉多少、缓存命中率、上下文占了多少 token。它把四件事压成一句，也因此只能到此为止——窗口有多大、输入与输出各花了多少、这条路由背后的余额还够不够，一行放不下。

更关键的是，后两件里有两项客户端**根本没有**：窗口大小只在宿主的 `request/context` 事件里，余额在宿主自己的 provider 凭据背后。老记录（[2026-10-20 的三组读数](./2026-10-20-usage-line-three-groups.md)）当时明确否掉了"按常见窗口猜一个百分比"，理由现在仍然成立：猜出来的 19% 会让这一行上每个数字都被重新怀疑。

所以要么承认"这两项永远不该上手机"，要么给它们一条自己的线路和一块自己的面。

## Decision

协议上按 [protocol-v1 §31](../../../../docs/protocol-v1.md#31-用量卡片扩展2026-10-23独立变更) 追加能力名 `usage.v1` 与两个只读方法，客户端把读数行做成可点控件，点开是从底部弹出的用量卡片。

**三块，各自决定画不画。**

1. Context：已用 tokens 是宿主读数折出来的 `contextTokens`；**有窗口才画百分比与进度条**，没有就只画 tokens。组成估算（`System x · Tools y · Messages z · estimated`）只在桥说 `estimated: true` 时认——缺这个标志的算术不是读数。
2. This conversation：Input / Output / Cache hit 三列加一行 `N turns · input includes cache hits`。`UsageTotals` 因此新增 `outputTokens` 求和（[ComposerWire](../../../../ios/Sources/RemoteKit/ComposerWire.swift)）：既有实现只累加提示侧。
3. DeepSeek balance：`total` 大字、topped-up 与 granted 分列、右上 `Top up`、底部一行本机阈值（默认 ¥5，低于阈值时余额用警示色）。

**渲染决策是一个纯值。** [UsageCard](../../../../ios/Sources/RemoteKit/UsageWire.swift) 决定每一块画不画、每个字符串长什么样，[UsageCardSheet](../../../../ios/App/UsageCardSheet.swift) 只负责摆位置。所以"没有窗口时会不会冒出百分比""`unsupported` 时第三块会不会留空壳"是单元测试回答的问题，不是截图回答的问题。

**能力门的两半。** 客户端声明 `usage.v1`（追加在既有能力之后，任何既有名字不移动）；宿主不公告时一帧不发，卡片照开、只画前两块、不留"不支持"的噪声。这一档与"宿主回了 `unsupported`"在屏幕上长得一样，是刻意的：两件事都只是"那台 Mac 上没有这个数"。

**阈值是本机设置**，存 `UserDefaults`（`WhaleUsageLowBalanceThreshold`），不上 wire：何时提醒是这个人的偏好，不是宿主的事实。

## Alternatives considered

- **把窗口与余额继续塞进那一行。** 行宽 402pt，`ctx 255.6k · 19% · ¥42.80 · ↑¥50` 会先把回合计数挤掉；而且余额是宿主往返，一行读数不该有网络时序。落选。
- **按常见窗口猜一个百分比。** 老记录已经否过一次，理由不变：这条线上任何一个会撒谎的数字，代价是整行读数不再被相信。落选。
- **余额走手机自己的账号服务（Billing 域）。** 那段代码回答的是 App 订阅，不是 provider 路由背后的 API 余额；把两者混在一个"余额"字眼里，读的人会以为订阅付款能充 API。落选。
- **卡片用 `ProgressView` 画占比。** 设计系统里唯一的进度原语是不定式转圈，它没有"占多少"的形态；用 `Capsule` 自己画一条是唯一的诚实做法，代价是这是本卡片新增的唯一一个形状（记录在案，不是自造令牌：颜色与高度都取自 `DSColor` / `DS.Space`）。
- **把 `composition` 的 `estimated` 当装饰。** 桥的估算是"字符数 ÷ 4"，如果客户端把它画成宿主读数，卡片就在替桥冒充精度。宁可整块不画。
- **阈值写进宿主。** 一个 Mac 上多个操作者时，"低于多少提醒"会互相覆盖；而且它本来不需要跨设备。落选。

## Consequences

- **能力名单末尾加一个名字，代价是十二处位置断言要 +1。** 这是本仓既有做法（`dropLast(N)` 从尾数第 N 个），本次按同一规则机械调整：`AgentChannelTests`、`CommandsTests`、`DeepHistoryTests`、`FrameDeflateTests`、`PendingCardRetentionTests`、`PushRegistrationTests`、`SquadsTests`、`TopicThreadTests`、`SnapshotSinceTests`、`EnvelopeTests`、`QuestionsTests`，以及冻结帧里那段 `cap` 数组原文。
- **DEBUG 有 fixture**（`-WhaleUsageFixture full|nowindow|nobalance|legacy`）：本机没有服务 `usage.v1` 的桥，不装作有就只剩降级态可验。fixture 只换线路另一端，store 与卡片都是发布的那些。
- **两条读数是"每次打开卡片读一次"**：窗口随每回合变，余额的节流在宿主侧 60 秒缓存。没有主题、没有推送，卡片关掉就不再有任何请求。
- **`Unknown-session` 与 `{}` 是两件事**：前者是会话不存在（既有错误码），后者是会话在、两个数都取不到。客户端对两者都只是不画，但日志里分得清。
- **卡片与那一行共享同一份折起的读数**（`UsageTotals.folded(from:)` 优先，实时总量兜底）：两处数字必须相等，否则同一屏会说出两个"花掉多少"。这条依赖写在卡片的入参注释里，不靠约定。
- 未做项见 [protocol-v1 §31.6](../../../../docs/protocol-v1.md#316-本次未做)：无余额推送与轮询、无 `usage.history`、阈值不上 wire、不做 tok/s、币种只画 CNY/USD，桥侧实现属另一张卡。
