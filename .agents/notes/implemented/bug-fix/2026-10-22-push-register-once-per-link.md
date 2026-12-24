# Agent Note: 一条 socket 上一份载荷只发一条 push.register

Status: implemented

## Problem

真机日志（2026-10-22 21:57–21:59，`Documents/dsh-remote-2026-10-22-1792675738.txt`）里 `t=+1740.400s` 同一毫秒有 7 条 id 81–87 的 `push.register`，载荷完全相同（192 B，无活卡令牌），7 条全部 ok。同一次运行里 `+1642.635s` 4 条、`+195.950s` 3 条，来自活卡令牌集合变化。

原因不在方法本身（§28.3 的注册是幂等的，重复写只是重复写），在于**触发路径没有闸门**：一次回前台同时惊动三条路 —— `foregrounded()` 换 socket 后 `store.link` 变化、`resync()` 重新武装观察、活卡令牌集合变化 —— 每条都走到 `PushRegistrar.register(token:)`，而它每次都会调 `SessionStore.registerPush` 发一帧。那 7 条里没有一条是"该发的"，它们只是同一份事实被说了 7 遍。

## Decision

去重的键是**（链路代次，载荷）**，判据不是时间，所以既没有定时器也没有去抖：

- 代次只在 `store.link` 由非 live 变成 live 的上升沿 +1。按观察回调次数累加是不行的：一次回前台会连着回调好几次，代次会退化成"回调次数"，7 条就成了 7 个代次里的 7 条。
- 载荷就是 `PushRegistration.Request` 本身（`Equatable`）：device token、environment、bundle、locale、活卡令牌集合全在里。
- 同代次同载荷：正在飞 → 并进同一个 `Task` 等它的答案；已经 registered → 跳过并记一行日志。发帧仍然只有一次。
- 载荷变了（活卡集合变了、token 变了）照发一条：§29.4 要求每次集合变化一条。
- 换代次照发一条：§28.6 rule 4 的"每次回来一条"仍然成立。
- **失败不写记忆**：§28.6 rule 5 的重试必须还能把这条帧发出去；只有 `.registered` 才记。

纯逻辑在 RemoteKit（`PushRegistration.Ledger`：`nextEpoch()` / `begin(epoch:request:)` / `settle(epoch:request:outcome:)`），"等"由一个 `Task` 在 App 层承载。`SessionStore.registerPush` 一字未动，仍是唯一发帧处、仍记它那行 ok/failed 日志 —— 去重发生在它之前。

## Alternatives considered

- **只在 in-flight 期间去重**。落选：日志里那 7 条确实是并发的（.299 发、.900 齐回），能压掉这一批；但触发点只要晚一步落在第一条 settle 之后就会漏一条，判据依赖时序而不是事实。
- **严格"一次回前台一条"**。落选：活卡令牌集合中途变化会被压到下一次回前台，§29.4 的"每次集合变化一条"被削弱；而且"回前台"在 App 层没有可靠的计数器可用。
- **把去重塞进 `SessionStore.registerPush`**。落选：那把 UI 的触发策略写进了协议方法的语义里，而 §28.3 的方法本身是幂等的，它不该知道调用者是回前台还是点设置里的 retry。
- **按时间窗口去抖**。落选：窗口大小是拍的，而且"两条之间隔了多久"与"该不该再发"没有因果关系。

## Consequences

- 一次回前台从 7 条变 1 条的实测由交付时那次复现给出；本记录只写机制。
- Settings 里手点 retry 在同一条 socket、同一份载荷下会走跳过：上一次已经 registered、UI 也已经是那个状态，再发一帧幂等写没有信息量；失败时记忆为空，照样会发。
- 观察不到的 down→up（整个回落再回来发生在一次观察窗口内）不换代次，那一次注册会被跳过。实际重连必经 connecting/retrying、窗口是秒级，风险低但未在真机证过。
- App 层那张 `(代次, 载荷) → Task` 的表由评审与类型检查覆盖，**没有**机器覆盖：`RemoteKitTests` 引不到 UIKit 层。Ledger 侧的跨代规则（旧回执整笔丢弃、不动新代次的在飞表）有测试钉着；App 侧那一行删表语句只有阅读保证。
- 日志新增两行（`link is live again; registration generation N` 与 `already landed ... not sending it twice`）："什么都没发"从此在日志里能看见。
