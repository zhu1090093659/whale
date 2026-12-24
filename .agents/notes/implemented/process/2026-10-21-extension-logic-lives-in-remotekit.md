# Agent Note: 扩展的纯逻辑住 RemoteKit，因为门禁只能在 Mac 上跑

Status: implemented

## Problem

`make check` 由三件事组成：结构校验、`cd Remote && xcrun swift test`、对齐守卫。中间那一步只编 SwiftPM 包里的三个 target（RemoteKit、RemoteKitBench、RemoteKitTests）。

于是有一个不显眼但持续扩大的盲区：**App target 与两个扩展不在里面**。到 2026-10-21 这一批为止，App 38 文件 / 18,954 行、Widgets 7 文件 / 916 行、ShareExtension 3 文件 / 715 行——共 48 文件 / 20,585 行零自动化覆盖，而这一批自己新增了 4,448 行。

想补一层"给 App target 加单测 target"是没用的：**这台机器没有模拟器**（2026-10-19 连运行时一起删了，见 [AGENTS.md](../../../../AGENTS.md)），设备又常锁着，App-hosted 测试要么跑不起来要么永远跳过——那不是门禁，是一扇永远关着的门。

## Decision

**能离开 UIKit/SwiftUI 的逻辑，一律住 RemoteKit。** 扩展与 App 里只留"把值画出来"和"把动作接上去"。

这一批搬走的三块：

| 搬走的东西 | 落到 | 现在覆盖它的测试 |
|---|---|---|
| 小组件的时间与状态文案（`As of …`、`1 running · 1 waiting`、四种空态句子、locale 钉在 en_US） | `RemoteKit/WidgetCopy.swift` | `WidgetCopyTests` 8 条 |
| 快照折成行（在跑 → 等答 → 其余、组内保持文件序、截断、`writtenAt` 换算） | `RemoteKit/WidgetRoster.swift` | `WidgetRosterTests` 12 条 |
| 分享草稿的 schema（version 1、`sortedKeys` + `withoutEscapingSlashes`、1 小时过期、UTI→扩展名、24 小时 `prune`） | `RemoteKit/ShareDraft.swift` | `ShareDraftTests` 11 条 |

两条执行细节值得写下来：

1. **时间戳的"活"必须留在视图里。** 搬走的是前缀与格式样式（值类型），扩展里仍然是 `Text(date, format: style)`；改成 `Text(字符串)` 会丢掉系统按时钟重绘的能力，15 分钟刷新之间那个戳会僵住。
2. **容器读写那一层注入目录（`URL`）。** 于是 11 条草稿测试在临时目录里跑真实读写（往返、staging 残留、version 2 拒绝、坏字节、3599/3600/3601 秒的过期边界、24 小时 `prune` 边界），而不是把文件系统 mock 掉。

2026-10-30 补一处同类：**App 的相对时间**。Foundation 的 `.relative` 跟随设备语言，同一个英文界面上就印出了「5天前」。18 处调用点收敛到 [`RemoteKit/RelativeTime.swift`](../../../../ios/Sources/RemoteKit/RelativeTime.swift) 的一个函数，locale 钉 en_US，presentation 仍由调用点选（`.named` 的 `yesterday` 与 `.numeric` 的 `1 day ago` 都保留），`RelativeTimeTests` 4 条覆盖过去三档、零距离的 `now`、跨天的两种写法，以及"设备语言改不动词"（全部 ASCII）。**与上面第 1 条不冲突**：那条约束的对象是小组件的 timeline 条目——值类型交给系统按时钟重绘；App 的行本来多数就是先 `formatted()` 再画（18 处里 11 处如此），而 `Text(_:format:)` 会用视图环境的 locale 覆盖样式上钉的 locale（见[岛上那两张脸](../feature/2026-10-22-island-card-faces-and-display-name.md)），要保证英文只能落在字符串上。

搬移的核对方法也留档：把搬前与搬后的源码各自剥掉注释、抽出全部字符串字面量、排序后 diff。两处 diff 为空，第三处 8 行差异全部是"插值拆成前缀"这一种变换，词与格式参数一字未改。

## Alternatives considered

**给 App target 加单测 target 并纳入 `make check`。** 落选：没有模拟器、设备又锁着，这类测试在本机无法稳定运行；纳入门禁只会得到"永远红"或"永远跳过"。

**给两个扩展各建一个测试 target。** 同上，而且扩展不能独立安装，运行依赖宿主 App。

**不搬，靠人工 review + 真机验收。** 落选：这一批已经证明这条路会漏——48 文件里那些"文案与格式"最容易悄悄漂移（改一个字、换一个 locale、把 · 换成 -），而它们在真机上要滚到对应槽位才看得见。

**把 UI 也搬进 RemoteKit（用 SwiftUI 的可测包装）。** 落选：RemoteKit 的目标是"能在 Mac 上跑"的协议与规则内核，塞进 SwiftUI 会让它依赖界面框架，和"不许链 Tailscale"那条同类的边界就守不住了。

## Consequences

- 扩展侧从 916 + 715 行降到 665 + 486 行；新增 31 个测试 / 3 个 suite，全量 764 → 795。
- 仍然在门外的：App target 的装配逻辑（`AppModel` 的落地分发、delegate 胶水）、视图本身、以及 `Remote/UITests` 的 11 文件 / 4,579 行。这部分只能靠读代码与真机，写在这条里免得下一个人以为"有测试"。
- 一个必须持续的约束：**以后往扩展里加逻辑，先问它能不能住 RemoteKit**。这条一旦破例，盲区会重新长回来。
- 搬家顺手暴露了一处重复：`AppModel` 里原有一份私有 `ShareDraft` 读结构，与新实现重叠，已删掉改用 RemoteKit 的那一份。
