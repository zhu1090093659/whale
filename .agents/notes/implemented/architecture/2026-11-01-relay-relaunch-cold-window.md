# Agent Note: 冷启动八秒窗口内的一次自建会合点重连

Status: implemented

## Problem

[订阅档位中继路由](2026-11-01-subscription-tier-relay-routing.md) 落地后，付费链路的走向由宿主在
`hello.r.relay` 里公告，客户端按 [protocol-v1 §37.7](../../../../docs/protocol-v1.md#37-订阅档位中继路由2026-11-01独立变更)
只在**下一轮连接纪元**采用公告。冷启动那一刻档位未经验证（`GET /v1/me` 要排在首帧之后），因此首拨永远走
`WhaleOrigin`／部署缺省（`dsh-market.com`）——这条本身是对的，并且本次改动保留。

问题出在"下一轮纪元"由谁造成：它只能来自一次外部事件——看门狗判定掉线、从后台回到前台、或人在设置页点一次
Reconnect。于是这个特性**唯一服务的那群用户**（plus/pro + 自建宿主）每次开 App 都要多等一次重连才上自建会合点，
手感上就是"付费用户比免费用户多一次握手等待"。

还有一处使这条路径更不稳：宿主首轮公告可能在首次 `hello` 时就被丢弃——`BridgeClient.adoptRelayAnnouncement` 的
准入读的是 `RelayAnnouncement.permits`，档位未知时为 false，于是那一轮既不采用、也不写入账本。所以真正稳定复现的
情形是第二次及以后的启动：账本（`WhaleRelayAnnouncement`）里已经有上一轮记下的公告。

## Decision

新增纯值类型 `RelayRelaunchSwitch`（`Remote/Sources/RemoteKit/OriginFailover.swift`），输入是调用方已经握着的几个
事实，输出三选一：`switchNow` / `wait` / `never`，另带一个 `reason` 标签，一行对应判定表一行。判定顺序：

| 序 | 事实 | 结论 | reason |
|---|---|---|---|
| 1 | 带 `-WhaleOrigin`／`DSH_REMOTE_ORIGIN` | never | `launched-origin` |
| 2 | 本次启动已切过 | never | `already-switched` |
| 3 | 未登录／free／档位未知（沿用 `RelayAnnouncement.permits`） | never | `tier` |
| 4 | 账本里没有公告 | never | `no-announcement` |
| 5 | 当前 pair 的首选就是公告地址 | never | `already-on-it` |
| 6 | 本次启动已发出过 `session.prompt` | never | `prompt-sent` |
| 7 | 本次启动还没有 live 过 | wait | `not-live-yet` |
| 8 | `age ∉ [0, 8]` | never | `window-closed` |
| 9 | 以上都通过 | switchNow | `cold-window` |

- **窗口锚在本次启动的第一次 live，不是最近一次。** 8 秒（`RelayRelaunchSwitch.coldWindow`），`age <= 8`。
  锚在"最近一次"等于把"冷启动"这条约束删掉：任何一次掉线重连都会重开窗口，用户正在干活时也会被判进来。
  `age` 为负（时钟回拨）读成窗口已关，因为"刚刚"正是花掉这次切换的那个读法。
- **三个触发点**：`AppModel.probeAccount`（启动那次 `GET /v1/me`）、`AppModel.signIn` / `signInWithGitHub`
  （档位在这两处同样被确认），以及 socket 的 live 边。前两个负责"档位先到、链接后到"，第三个负责"链接先到、
  档位后到"——两边都覆盖，是因为 `GET /v1/me` 与 WebSocket 握手谁先完成不确定。
- **`BridgeClient` 只加两处最小暴露**：`onBecomeLive(_:)`（回调携带 live 时刻，因为窗口要从它开始量）与
  `hasWrittenPrompt()`。`session.prompt` 只在 `transmit` 一处离开这个客户端，所以"这次启动是否发过提示词"只有
  socket 能回答；它不是按连接计的——上一根 socket 上写下的回合仍然是回合。
- **切的动作**：先把公告 `adoptAnnouncement` 交给 client（否则新纪元的 pair 还是它正要离开的那个地址），再
  `reconnectNow(reason: "the announced rendezvous")`。后者与 `SessionStore.reconnect()`（设置页与各处 rebuild
  控件背后的那一行）是同一个调用，只是理由换成这个开关自己的：日志是"谁要了一次 socket"的记录，
  写 `user` 等于记下一个没人点过的点击。
- **每次启动最多一次**：标志在动作之前置位，之后无论那次重连成功与否都不再切。
- **free／未登录／档位未知**：判定在第 3 行停住，不写日志、不动 socket，这四类启动与改动前逐字相同。

## Alternatives considered

- **`init` 里读账本、首拨直接拨自建**：否决，与 [既有记录](2026-11-01-subscription-tier-relay-routing.md) 的取舍一致。
  启动瞬间档位未经验证，盲拨可能撞 `403`／`502` 并把首屏拖慢。本记录保留"首拨永远走具备通用可达性的地址"，
  只把"下一轮纪元"从被动等改成主动造一次。
- **不设窗口，档位确认且账本有公告就换**：否决。那会在应用跑到第十分钟、回合正在流式输出时拉断 socket，
  一次误切打断的是正在进行的回合，代价远大于省下的一次重连。
- **把窗口锚在"最近一次 live"**：否决，理由见 Decision 第二条。
- **只靠 8 秒、不加 `session.prompt` 那条硬条件**：否决。`SessionStore.adoptLink` 在**同一个 live 边**上调
  `pumpOutbox()`，离线期间排队的提示词可以在 live 之后几毫秒内上线——仍在窗口内。那条条件正是窗口保证不了的那一格。
- **在 `SessionStore` 上新增"本次启动是否发过 prompt"的可见字段**：否决。`SessionStore` 不在这次改动的边界内；
  且"某一帧是否离开过"本来就是 socket 的事实。
- **再加一个 `signals()` 消费者听 live 边**：否决。`signals()` 只有一个消费者（`SessionStore`），第二个会顶掉第一个。
- **让视图在 `link` 变化时触发判定**：否决。判定进视图就不可测，且这里要的是带时刻的 socket 事实，不是一次重绘。

## Consequences

- 付费用户冷启动省掉那一次额外重连：档位确认后（通常 0.5–2 s，窗口给到 8 s）直接在新纪元落到自建会合点。
  窗口内没有回合可被打断（第 6 行还兜了一次）。
- **被牺牲的是 roster 的第一次读，而且看得见**：若切换恰好落在 `session.list` 在途时，那一帧会随 teardown
  一起失败，roster 上闪一条 `session.list: …` 的失败条，约 1 s 后由下一个 live 边撤回（`SessionStore.adoptLink`
  的既有设计），名册随即重读。这与今天"人在设置页点一次 Reconnect"造成的观感逐字一致，只是不再需要人去点；
  没有改成"等名册读完再切"，因为那要把判定伸进 `SessionStore` 的在途读状态里，而这条判据不属于本类型。
- free／未登录／档位未知／带 launch 参数四类启动：判定在前六行内停住，不写日志、不动 socket。
- 每次启动最多一次切换，公告地址不可用时不会在两个地址之间来回弹。
- **未证明**：真机上"付费 + 账本已有公告"的冷启动实测没做（本机没有可用的付费档位与自建宿主）。
  三个触发点覆盖了两种到达顺序，但没有一条真机日志证明它确实在 8 秒内发生过。
- **规格待补**：§37.7 现在写着"验证档位后，公告在下一轮连接纪元生效"。本次在客户端加了"冷启动窗口内自造这一轮"，
  规格上应补一句；`docs/` 不在这次改动的边界内，留给下一轮。
