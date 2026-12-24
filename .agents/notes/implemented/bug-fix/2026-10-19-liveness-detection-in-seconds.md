# Agent Note: 断线判定从几十秒压到二十秒

Status: implemented

## Problem

客户端判死一条死链要 **45 秒**，而它每 10 秒才醒来一次——也就是说真实的判定落在 45–55 秒之间。宿主那侧更彻底：`connection.ts` 收到 `pong` 直接丢弃，没有任何 deadline，于是一条对端永远不会再读的 socket 可以被无限期保留，连同它的 per-connection 订阅。

这两件事叠在一起，就是「网络稳定性」在用户那里的实际形状：链接早就死了，手机还显示 live 十几秒到一分钟，用户按下去没有反应。

阈值本身也是三个裸字面量（`Task.sleep(for: .seconds(10))`、`idle > 20`、`idle > 45`），既没有名字，也没有任何一条测试能驱动它们——想验证就只能真的等 45 秒。

## Decision

三个阈值变成命名常量，判定抽成纯函数：

| 常量 | 值 | 依据 |
|---|---|---|
| `livenessTickInterval` | 2 s | 只为不把 20 s 的判死量化成 20–30 s；旧值 10 s 正是这个量化的来源 |
| `livenessProbeInterval` | 8 s | 一个探活往返约 0.82 s（2026-10-19 实测单向 410 ms），只占八分之一，所以还能连续探 |
| `livenessDropInterval` | 20 s | 沉默超过这个数即判死；期间会发出两到三次探活 |

`static func livenessAction(idle:) -> LivenessAction`（`.wait` / `.probe` / `.drop`）是纯的，测试用假时钟直接钉住边界：等于区间仍在近侧（`8` → `.wait`、`20` → `.probe`），超过才升级。判死先于探测判断，避免为一个已经写死的 socket 再多花一个 tick。

**后台不是特例**：`SessionStore` 在挂起超过 10 s 后回到前台时已经会强制换新 socket，而更短的挂起不足以让 iOS 回收 socket。所以看门狗只需要回答「这条 socket 还说没说话」，把「手机睡了」与「链路死了」分开识别只会多出一条让死链看起来还活着的方式。这条理由写在 `livenessDropInterval` 的文档注释里。

日志文字一字未改：`watchdog: no frame for %.1fs, dropping the socket since=%.1fs` 与 `ping idle=Ns` 都保持原样，只是触发时机变早。

## Alternatives considered

- **只调小 45 s 这一个数**：落选。没有纯函数就仍然没有测试能钉住它，下一个改这行的人照样只能靠等；而且 tick 若仍为 10 s，20 s 的判死会被量化成 20–30 s。
- **把挂起与死链分开建模**（新增 `.suspended` 状态）：落选。`SessionStore` 已经在 10 s 挂起阈值上强制换 socket，再建一个状态等于给死链多一条豁免路径。
- **靠协议层心跳参数（`ProtocolV1.idlePingMilliseconds = 20_000`）统一客户端与宿主**：不落选，但那说的是**宿主发** ping 的节奏（§1），与客户端自己的探活判死是两件事，合并会把两个方向的时钟绑在一起。

## Consequences

- 判定延迟从 45–55 s 降到 20–22 s，探活在 8–10 s 内就发出；代价是空闲时每 8 秒多一帧 30 字节左右的 ping 与一个 31 字节的 pong。
- 宿主侧仍缺 pong 超时，所以「客户端认为死了」与「宿主认为还活着」在宿主侧仍未闭环——那一半由宿主包的改动另行记录。
- 六个新测试只钉判定逻辑，不钉真实 socket；真机上的判定耗时仍需在设备测量里另取（真机通道 `make measure-device` 已就绪）。
