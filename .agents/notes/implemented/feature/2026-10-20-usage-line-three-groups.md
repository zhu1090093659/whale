# Agent Note: 输入框下方的读数改成官方那三组

Status: implemented

## Problem

合成栏下面原来是一行不分组的数字：`turn 8 / step 23  1.0M tok  cache 1.0M  ctx 255.6k`。读的人要先认出四个不同的量，再自己判断哪个和哪个是一回事。

桌面端同一个位置是三组「图标 + 一组读数」，每组内部用 `·` 分开、组与组之间留白：跑过多少、花掉多少、窗口里还剩多少。扫一眼就有层次，这正是手机这块最缺的东西。

## Decision

[UsageLine](../../../../ios/App/ComposerControls.swift) 改成三组，组内 `·` 分隔，组间 `DS.Space.l`：

| 组 | 字形 | 读数 |
|---|---|---|
| 进度 | `dashboardSpeed` | `turn 8 · step 23` |
| 花费 | `database` | `1.0M tok · 99% cached` |
| 窗口 | `percentageCircle` | `ctx 255.6k` |

- **缓存命中率是新算的**：[UsageTotals](../../../../ios/Sources/RemoteKit/ComposerWire.swift) 多记一份累计提示侧 `promptTokens`（输入加两档缓存），`cacheShare` 就是缓存读到的除以它；两个计数缺一个就是 `nil`，不拿 0 冒充。用例覆盖整条读法（单条缓存读＝命中 100%、100+900 的混合＝90%、空读数＝`nil`）。
- **官方那两个数字这里没有，就不画**：
  - `275 tok/s` 要时间戳，线路的 `usage` 不带时刻，手机自己掐表算出来的速率是这部手机的秒表，不是宿主的读数；
  - `19%` 要上下文窗口大小，协议与 `models.v1` 都不送，按猜的窗口算出来的比例是这条线最不该有的那种数字。窗口那一组因此仍报提示侧 token 数。
- 宽度不够时按 `ViewThatFits` 从外往里退：先丢进度组，再丢命中率，最后只剩窗口。
- 字形走 `DSGlyph` 并以 `.dsOpticalMark(.l4)` 落到该行小写字高中心，`make alignment` 通过。

## Alternatives considered

- **保持一行平铺，只加命中率**：省一次改动，但"哪几个数是一回事"仍要读的人自己拼。
- **用客户端时刻算 tok/s**：能凑出与桌面端同形的数字，代价是把一个本地测量冒充成宿主读数；流式批处理与重连都会污染它。落选。
- **按常见窗口（如 1M）算百分比**：得到一个像官方、但不是事实的 19%。这条线一旦会撒谎，后面每个数字都要被重新怀疑。落选。
- **窗口组画进度环而不是数字**：环要分母，没有分母的环只是装饰。

## Consequences

- 读数优先从**页面已有的消息**折出来：`assistant/message` 自带的 `usage` 与 `stream` 时间戳都在基线里（实测 loopback 探针：131 条 entry / 43 条 assistant，`data` 键为 `message,step,stream,turn,usage`），所以打开历史会话就有这张卡片，不必等本连接的第一条增量；只有一页消息都没有读数时才退回实时总量。
- `tok/s` 是宿主自己的两个时刻之差：`decodeMilliseconds = completedAt − firstTokenAt`，`tok/s = outputTokens ÷ 该毫秒数`，与桌面端 `deriveStats` 同一算法；缺时间戳就不报速率，绝不拿手机自己的秒表补。
- 计数覆盖**这一页读到的消息**（`maxMessages: 200` 与分页的窗口），不是整条持久日志；桌面端扫全部节点，所以长会话上手机的数字会比它小。这条边界写在读数语义里，不假装相等。
- 宽度不足时先丢「steps」，再丢缓存命中率，最后只剩窗口组：官方图里 tok/s 与缓存命中率是并列的两个事实，steps 是可省的第三个词。
- 上下文的百分比仍不画：协议与 `models.v1` 都不送窗口大小，`ctx <tokens>` 是唯一不猜的写法（与 [protocol-v1](../../../../docs/protocol-v1.md) 的既有约定一致）。
- 覆盖：`UsageDeltaTests` 的计数/速率/无时间戳/历史折起各一条，其中一条直接用本仓日志里那条 `reasoning-chunks` 的真实形态。
- 2026-10-29：这一行不再有"隐藏"这个状态。它此前只在 `折叠历史 ∪ 连接上的 usage` 非空时画——两者同时为空（页面行里没有 usage 块、这条连接又还没收到 usage 帧）时整行消失，而它同时是**打开用量卡的唯一入口**，于是消失的是一条控件而不是一个读数。现在恒画：没有读数时画 `—`，点开卡片仍会自己拉详情。同一轮把它移出输入面板（面板只装控件）、改为水平居中，首枚字形从 `dashboardSpeed` 换成 `dashboard`（同一族里的表盘，11pt 下更像速度表）。
