# Agent Note: 修复多路径协商并发双开与 W1 切换竞态

Status: implemented

## Problem

连接建立后用户立即点击按钮拉取信息时，出现刚连上就掉线再重连的现象。逐行核查双端 `BridgeClient`、`RouteBond` 与 `AutomaticDirect` 后定位出 5 处竞态/缺失保护（其中前两项被 `0ms` 启动 `tryBond`、250ms 升级轮询和移除 `pending` 守卫显著放大）：

1. **并发双开 `RouteBond` 覆写竞态**：Android `serveSession` 与 `upgradeProbeLoop`、iOS `dialAndHandshake` 与 `runUpgradeLoop` 在中继 RTT 大于升级初始间隔时会并发发出第二次 `transport.bond.v1` 请求；拿到 `offer` 后未复查 `bond == nil`，直接覆写旧实例而不停止，导致孤儿 `RouteBond` 序号/密钥冲突并触发 `bond offline` 断连。
2. **`W1.` 切换临界窗口收发竞态**：服务端在 `transport.bond.v1` 响应前后抢先发出 `W1.` 帧时，客户端尚未挂上 `bond`，会将其误送入 `aeadSession.handleWireText` 触发 close `1008` 杀链；发送侧在 Android `sendText` 与 iOS 裸 AEAD `await target.send` 期间也缺少切换互斥/排空，可能产生裸 AEAD 帧与 `W1.` 帧交错。
3. **Android 空备路仍强启 `RouteBond`**：iOS 已在 `RouteBond.init?` 拒绝无 `edges`/`direct`/`auto` 的 offer；Android 缺少等价门控，宿主无可用备路时仍强行包裹 `W1` 并重复请求 `transport.bond.v1`。
4. **iOS `consumeBond` 缺少内层解码容错**：单条损坏内层 JSON 会直接抛给外层 `catch` 拆掉整条连接，而直连 `receiveLoop` 仅记日志不断连。
5. **Android UDP 发送失败留下黑洞 lane，双端缺少细粒度断连原因**：`AutomaticDirect` 的发送协程 `break` 后未关 `outbound`/`socket`；双端 `RouteBond` 失效时未区分具体原因。

## Decision

- **双端单飞协商与空备路拦截**：Android `SocketConnection` 增加 `bondNegotiating` / `bondUnavailable`，在 `writerLock` 下原子占位并在安装前于 `writerLock -> sendLock` 内复查 `c.bond == null`，同时通过 `RouteBond.hasAlternatePaths` 拦截无可用备路的 offer。iOS `BridgeClient` 增加 `bondNegotiatingGeneration` / `bondUnavailableGeneration`，在 `await` 返回后复查 `bond == nil`，`RouteBond` 返回 `nil` 时记下本代次不可用，避免反复请求。
- **双端收发原子切换与提前帧缓冲**：协商期间到达的 `W1.` 帧暂存到有界队列（上限 32 帧），`bond` 安装后立即按序回放；Android 以单向锁顺序 `writerLock -> aead.lock -> sendLock` 保护 `sendText` 与安装动作，iOS 通过 `plainAeadSendInFlight` 排空在途裸 AEAD 发送后再挂载 `bond`（并在会话清理时唤醒所有等待者防止续体泄漏）。
- **容错、清理与可观测性**：iOS `consumeBond` 对内层 `Envelope.decode` 增加局部 `do/catch`，仅记 WARN 日志不杀链；Android `AutomaticDirect` 发送异常时立即关闭 `outbound` 与 UDP `socket` 让接收循环注销 lane；双端 `RouteBond` 新增细粒度失败原因（`onFailureReason` / `lastFailureReason`）并写入日志，涵盖 `no-live-lane`、`no-send-lane`、`waiting-timeout`、`send-buffer-limit`、`recv-buffer-limit` 与 `loop-*`。

## Alternatives considered

- **直接把 `upgradeInitialDelayMillis` 改回较大延迟**：否决。延迟只能降低并发概率，不能消除高延迟网络下 `tryBond` 与 `upgradeProbeLoop` 的真竞态，也无法阻止服务端抢发 `W1.` 帧导致的 `1008`。
- **在 `RouteBond` 构造器里直接拒绝空备路**：否决。现有单测会用仅含 `key` 的最小 offer 构造 `RouteBond` 并手动 `up(lane)`；把检查收口到 `hasAlternatePaths` 和 `BridgeClient.tryBond` 既与生产语义对齐，又保持既有测试兼容。

## Consequences

- 消除了刚连上即点按钮触发的 `RouteBond` 并发覆写、提前 `W1.` 误杀 `1008`、以及裸 AEAD/W1 交错断连；宿主无可用备路时 Android 与 iOS 行为完全对齐，保持普通 AEAD 通道不重复轮询。
- 若实际网络或对端仍发生 `RouteBond` 失效，日志将输出精确原因码，便于进一步定位。
- **验证边界**：Android 新增并发单飞、提前 `W1.` 缓冲、空备路跳过、精细失败原因 4 项回归用例并需在本地通过 Gradle 单测、Lint 与 Debug 构建；iOS 对应代码与单测已在源码树补齐，因 Windows 环境无 Xcode/Swift 工具链，尚未在本地编译运行，需在 macOS/CI 或真机复核。
