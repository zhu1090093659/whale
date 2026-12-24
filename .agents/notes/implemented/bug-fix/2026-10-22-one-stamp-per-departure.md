# Agent Note: 一次离开只打一次点

Status: implemented

## Problem

`SessionStore.backgrounded()` 每次都把 `backgroundedAt` 重写成"现在"，而 `foregrounded()` 用这个时间戳算"离开了多久"，据此决定要不要重建 socket。iOS 在回前台前会**再发一条 `.background`**，于是这条判据读到的是最后那一次通知到 `.active` 之间的几十毫秒。

真机实测（2026-10-22 23:28–23:30，iPhone 17）：

```
t=+10.148s LIFE scene went to the background; the socket will be reclaimed
t=+11.075s LIFE scene went to the background; the socket will be reclaimed
   ...（中间 120 秒没有任何 LIFE 行：进程被挂起）
t=+130.408s LIFE scene went to the background; the socket will be reclaimed
t=+130.856s LIFE scene active after 0.4s away; keeping the socket
```

一次两分钟的挂起被读成 `0.3–0.4s away`，走的是"保留 socket"那一支 —— 而"保留"这个判断在挂起面前本来就不该成立。这条读数是**唯一**决定要不要重建 socket 的输入，它错了，`suspensionThreshold` 就形同虚设。

发现它的路径是复现缺陷 A：测试要先让链路真的断一次，才发现无论睡 35 秒还是 120 秒，App 回来都报"0.4 秒"，从不重建。

## Decision

`backgrounded()` 只在时间戳为空时打点：一次离开一条戳，重复的 `.inactive` / `.background` 通知不覆盖它；`foregrounded()` 算完时长后按原样清空。

## Alternatives considered

- **只在 `.inactive` 打点**。落选：`.inactive` 在控制中心、通知下拉、多任务预览里都会出现，而那不是离开；用它做锚点会让每一次误触都变成一次 20 秒重连。
- **两次事件取最小值**。落选：与"只认第一次"等价，却多一个要维护的状态；而这个状态没有第二个读者。
- **在 `foregrounded()` 里另找时长来源**。落选：App 能拿到的只有场景事件，没有第二个来源。

## Consequences

- 挂起超过 `suspensionThreshold`（10 s）以后回到前台，现在真的会重建 socket —— 这本来就是设计意图，之前被这条时间戳挡掉了。
- 短暂离开（控制中心、通知中心、多任务预览）的行为不变：第一次事件就打点、`.active` 时清空，读到的仍是真实的几千毫秒。
- 这条修正让"断链保留名册"在真机上可复现：socket 在这台设备上能跨 120 秒挂起存活（实测 `LINK state=live` 从未离开），所以不复现这条判据，屏上根本进不了重连窗口。
