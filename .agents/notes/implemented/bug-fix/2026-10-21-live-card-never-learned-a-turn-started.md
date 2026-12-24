# Agent Note: 实况卡学不到"回合刚开始"，因为名册只在连上那一次被问过

Status: implemented

## Problem

真机联调（2026-10-21 23:37 起）抓到一个可复现的缺陷：App 在前台、socket 活着（日志里 ping/pong 正常、turn-end 通知能到），把一个已经有卡之外的新会话跑起来，**不会建实况卡**。日志时间线：

```
23:37:13.711 LIVE card for e93e02fe now says Running (running)
23:37:13.718 LIVE started a card for e3a20ed8 …
23:37:15.238 LIVE card for e3a20ed8 has a push token …
（此后 23:38:47 与 23:41 两次 session.prompt，40 秒的回合跑完，LIVE 一行都没有）
23:39:39.308 PUSH notification while in the foreground (s=session-5eee6e33…, st=turn-end)
```

**根因一句话：驱动把"谁在跑"完全压在 `SessionStore.sessions` 上，而 `sessions` 只由 `session.list` 的答复写入，App 每条连接只读一次名册——整段真机日志里只有 23:37:12.7 那一条 `session.list`，此后一个回合的开始与结束都不动任何被观察的事实，一次性观察没有可触发的变化，于是永远不会有下一次 reconcile。**

真正在回合边沿会动的是 `SessionStore.turnRunning`（本机 `session.prompt` 置 true，§2.4 的 `turn-end` 置 false），它从来没被驱动观察过。

**为什么原实现是静默失效的。** reconcile 只由"被观察事实变化"调度，而它只有真的起卡、改卡、收卡时才写日志；于是"这一趟决定什么都不做"和"根本没有这一趟"在日志里长得一模一样。再加上 `sessions` 与 UI 无关地停在上一次读取的答案上，SwiftUI 自己的观察照常刷新（会话页的 live 指示、名单上的 running 徽标都看不出异常），人眼看到的和驱动看到的不是同一份事实。这一条缺陷因此花了一整个真机会话才定位。

## Decision

四件事，都在 `Remote/App/ActivityDriver.swift` 与 `RemoteKit/SessionActivity.swift` 里：

1. **观察 `turnRunning`。** 它是这台手机上唯一在回合两个边沿都会动的事实。
2. **边沿触发一次名册重读，而且只在真的需要时读。** 纯函数 `SessionActivity.rosterNeededForTurn(turnRunning:selectedSessionID:sessions:cardedSessions:)` 回答"这份名册现在已知是旧的吗"：回合刚开始 → 打开着的会话还没有卡、名册也还没说它在跑，才需要问；回合刚结束 → 只有**那个会话自己的卡**还按旧答案写着 Running 时才需要问。每次边沿最多两次读取（第二次是 1.2 秒后的一次重试，给投影比 acceptance 慢一拍的宿主），两次花完就停止提问，不退化成轮询。
3. **名册仍然是唯一权威。** 重读只是把权威的答案问新，卡仍然由 `Roster.runningIDs` 归约出来——这次变更没有给"在跑"造第二套规则。
4. **每趟 pass 写一行 `LIVE reconcile <reason>: cards=<n> running=<m> link <state>`。** 一行，且 pass 只由被观察事实变化或一张卡结束来调度，所以不会刷屏。它的意义是把"没有这一趟"和"这一趟什么都不用做"分开——正是这次缺陷看不见的那一格。

顺手补上的第五件：观察在**每趟 pass 之前**武装，而不是只在 pass 之后。原来如果一趟 pass 在 `await`（名册读取、ActivityKit 调用）期间有事实变化，那一刻没有任何观察在岗，变化被静默丢掉；`WatchLoopTests` 用一条会在 pass 中间停住的假观察把这个顺序钉住（旧顺序下它会红：`the change made during the pass was lost`）。

## Alternatives considered

**在 store 里把 "prompt 被接受" 当成本地 `agentRunning = true` 的乐观投影。** 落选：那等于给"谁在跑"造第二份规则（本仓明令禁止），而且名册是宿主的答案，本地改写会在下一次真读时被推翻，用户看到的是徽标闪一下。也让这次变更越出边界（要改 `SessionStore`）。

**定时轮询 `session.list`。** 落选：耗电，而且会撞上本仓已有的"不投票、只读事实"的纪律；`turnRunning` 的边沿已经是一个真实事件，不需要假装它是时钟。

**把 `turnRunning` 并进 `Roster.runningIDs`（"本机在跑的会话也算在跑"）。** 落选：同样是把两个权威搅成一个；卡会说"Running"，而名册行不亮，或者反过来。这次只把 `turnRunning` 当"该去问名册了"的触发器。

**只加日志、不改行为。** 落选：日志让下一次定位变快，但缺陷本身还在。

**把观察改成定时重挂（每 N 秒重新武装一次）。** 落选：那是把"没有事件"伪装成"事件"，而且每次重挂都要付一次事实读取，却没有解决"名册停在旧答案"这个真正的缺口。

## Consequences

- 本机发起的回合：实测 0.76 秒起卡（`23:54:46.781 session.prompt` → `23:54:47.541 LIVE started a card for f0f4e968`），令牌随之登记。回合结束时 1.5–2.5 秒内收卡（`23:55:29.357` 边沿 → `23:55:30.077 ended the card for f0f4e968`）；改动前那张卡会一直写着 "Running"，直到 15 分钟舍弃规则。
- 代价：每个回合边沿最多一次额外的 `session.list`（delta 应答，实测 325 字节 / 约 650 毫秒），结束边沿同样一次。
- **仍然是洞：宿主侧自己发起的回合。** 不是这台手机发的 prompt，`turnRunning` 不会动，名册也不会自己刷新——这类回合仍然不会起卡。补它需要一条"回合开始"的推送事件（§28 只推 `turn-end`），是另一个变更。
- 未证明：Mac 发起回合不起卡这一条只靠代码推理，没有真机复现过；锁屏上的多卡表现仍未验证。
- 那行 `LIVE reconcile …` 从此是这类问题的第一证据：有 pass 没起卡，与没有 pass，现在在日志里是两件事。

## 2026-10-22 追加：又两处缺陷，其实是一个缺口

### Problem

真机联调又报到两条，看起来是两个毛病：

- **缺陷一：已经不在系统里的卡，其令牌还留在登记的集合里。** 桥的设备行从 23:58:33 起一直带着 `8DC46E6B → session f0f4e968`，而那张卡对应的回合 23:55:29 就结束了；App 挂起期间集合一个字节都没再变。§29.4 要求这个集合是"当前活着的卡的完整集合"。
- **缺陷二：同一会话结束一张卡后，下一个回合起不了卡。** 23:58:55 在 Test Session 跑了一个 60 秒回合，23:59:46 岛是空的，此后也没有新的 `push.register`。

**根因（一句话）：驱动从来不看系统对这张卡的答复。** `slots` 只在 `finish` 里被移除，而 `finish` 的前提是 App 醒着、并且仍然相信这张卡活着：`card.update` 失败是被吞掉的（这是有意的），所以进程内部没有任何东西能区分"卡收到了这次更新"与"那张卡早就没了"。

两个缺陷共享这一个漏洞，但触发点不同，这也是它们必须分别查证的原因：

| | 写进集合的那一步 | 占住位置的那一步 |
|---|---|---|
| 缺陷一 | `liveActivityTokens` 直接由 `slots` 算出来；而 `adoptKeptCards` 把 `Activity.activities` 里的**每一项**都当成活卡收下——包括系统已经收走、只剩对象还没释放的那些。收下后 `observeTokens` 立刻把它的令牌再读一遍并 publish。 | — |
| 缺陷二 | — | `starting(from:existing:)` 的 `existing` 是 `Set(slots.keys)`：一张死卡也占一个名额，而且它的会话被判为"已经有卡了"，新回合永远开不出卡。 |

现场证据（真机日志，2026-10-22 00:03）：

```
00:03:27.398 LIVE adopted the card the system kept for f0f4e968   ← 系统已收走的卡照样被收下
00:03:27.442 LIVE card for f0f4e968 has a push token …            ← 死卡的令牌被重新读进集合
00:03:27.442 LIVE card for f0f4e968 now says Running (running)    ← 对一张已经不在的卡"更新"成功（失败被吞）
00:03:30.578 LIVE ended the card for f0f4e968 (facts changed)     ← 三秒后才因为名册改口而被收掉
```

中间那三秒正是缺陷一的窗口；调度者那一轮里这个窗口没有被关掉（App 挂起），于是死卡的 id 一直留在设备行里，而它占的位置让 23:58:55 的回合起不了卡。

### Decision

把"这张卡系统还留着吗"变成一个**有名字、可测的输入**，然后让所有读 `slots` 的地方都读它：

1. **RemoteKit 里定义四个状态**（`SessionActivity.SessionActivityCardState`，取值就是 ActivityKit 的四个 case 名）与 `isUp`：`active`/`stale` 算在，`dismissed`/`ended` 不算——stale 的卡还在锁屏上，只是不再声称知道现在。
2. **`SessionActivity.tokensToRegister(_:)`** 只让还活着的卡进集合（§29.4），按 activityId 排序。
3. **`SessionActivity.cardedSessions(_:)`** 只把还活着的卡算作占位，喂给 `starting(existing:)`。
4. **驱动侧先问系统再判断**：`pruneCardsTheSystemTookDown()` 在每趟 pass 的最前面把系统已收走的卡从 `slots` 里删掉（不调 `end`——系统已经收走了），并重发集合；`adoptKeptCards` 只收 `isUp` 的；`observeTokens` 在 publish 之前先看状态，死卡直接走 prune。
5. **30 秒一次的本地存活检查**：App 挂起期间系统可能把卡收走，而 `card.update` 的失败不留痕；一个只问系统、不发帧、不联网的半分钟自查，是让"死卡占位"最多存活 30 秒的那条保险。没有卡时它自行退出，不常驻。

### Alternatives considered

**只在 `finish` 时更仔细地清理。** 落选：`finish` 的触发是"我们决定结束"，而死卡的定义是"系统先结束了、我们还不知道"——两者没有交集。

**把 `Activity.activities` 当作唯一真相（不用 `slots`）。** 落选：`Activity.activities` 给不出我们已经发过的内容、令牌与舍弃计时器；它只能回答"在不在"，那正是这次加进来的那一项。

**只补发一次 `push.register` 把死令牌覆盖掉。** 落选：那治的是症状，死卡仍然占着会话的位置（缺陷二），下一回合照旧起不了卡。

**靠桥在 410 时删令牌兜底（§29.4 已有）。** 落选：410 只在桥真的去推那张卡时才出现；卡已经不在时桥根本没有内容可推。

### Consequences

- 缺陷一：集合只由还活着的卡组成；`adoptKeptCards` 会为被忽略的卡写一行日志（`ignored a card the system kept for ……: it is dismissed`）。
- 缺陷二：死卡最多占位 30 秒（本地存活检查的间隔），之后自动让位；00:03 那次实测里名册那趟先到，三秒内就完成了。
- 代价：一个 30 秒的本地计时器（只在有卡时存在，不发帧、不联网），以及每趟 pass 对每张卡读一次 `activityState`（纯内存）。
- **仍然未证明**：本轮完整验收里 D 一步（挂起期间回合结束、卡应被推送收掉）**没有发生**。原因在桥侧：`dsh-remote-bridge` 只在有订阅者的 follow 流里才知道回合结束（`src/core/connection.ts:2343-2344`，`push.notify` 与 `noteTurnEnd` 都只在那里调用），App 挂起后订阅消失，于是没有 `end` 推送。桥的设备行在 00:13 仍是 3 个令牌、没有 410，说明不是"推了被拒"，而是"没有可推的时机"。按边界这条不在本仓修，已报给调度者。