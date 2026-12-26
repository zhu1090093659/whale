# Agent Note: 安卓 AEAD 大帧兼容、连接恢复与前后台保活

Status: implemented

## Problem

新增公网 AEAD 后，安卓端在 `BridgeAeadSession.handleWireText` 把加密后的外层文本直接按协议 10 MiB 上限拒绝。合法的内层协议帧经过 AES-GCM 头和 base64url 信封后必然膨胀，任务看板等大应答因此触发“AEAD protocol error: frame exceeds maximum size”并断开重连。安卓还在进程启动时立即请求看板与预设，连接尚未 Live 的失败不会被持续保存；看板只有在已有启动缓存时才在重连后重拉。应用切到后台后本地 watchdog 停止运行，回到前台时又以旧空闲时间立即判死，表现为切屏或返回应用就重连。

## Decision

1. 安卓 AEAD 传输层不再按加密外层大小拒绝帧，与 iOS 的接收行为一致；AEAD 的版本、GCM 校验、状态机与重放保护保持原样，不对加密信封引入额外尺寸门槛。
2. `BoardStore` 每次进入 Live 都会重拉 `board.options` 与 `board.snapshot`，即使没有启动缓存；`AgentDirectoryStore` 订阅连接状态，在首次及每次重新进入 Live 时强制重拉预设。`AndroidServices` 不再在握手完成前请求这两个读接口，并会停止旧主机上的预设观察任务。
3. `MainActivity` 把可见性传给 `BridgeClient`，与 iOS 的前台恢复语义对齐。应用不可见时保留现有 socket，**但不暂停保活 ping**：宿主会在自身空闲 20 秒后发 `ping`，并要求 10 秒内有任意回帧，停掉 probe 会保证两端在后台 30 秒后失联。一次离开只记录一个时间戳；回到前台不足 10 秒时立刻发一条协议 `ping`，之后 3 秒没有收到**任意**帧就丢弃这条旧 socket 并重连；离开达到 10 秒则直接换新 socket，不再让 UI 先显示一条可能已经死亡的 Live。watchdog 的 2 秒 tick、8 秒 probe、20 秒 drop 与网络层自身的自动重连保持原值。

## Alternatives considered

- 按加密后信封的最大合法体积计算一个新的上限：曾被试探性采用，但用户明确要求与 iOS 一致取消限制；保留门槛仍会让两端在超大应答上产生不同行为，因此移除。
- 每次回到前台都无条件重连：会切断本可继续使用的 socket，也制造用户看到的无意义“连接中”，被否。
- 只让看板或预设页面在重绘时重试：后台 Store、缓存和未挂载页面仍会停留在启动竞态的失败状态，被否。

## Consequences

- 安卓不再因加密信封膨胀误杀大应答；解开后的内层协议帧仍由 `Envelope.decode` 按 10 MiB 判定。宿主仍应自行约束它生成并发送的帧，客户端不改变其信任边界。
- 看板与预设的首屏可能等待握手完成后再请求，但不再永久停留在 NotConnected 错误；每次新连接都会获得一致的新基线。
- 进程仍可运行时，短时切屏或锁屏不会因为客户端停发 ping 而被宿主判死；返回后会话会复用健康 socket，旧连接真死时会在 3 秒内被发现，不会让列表或对话请求先挂到 15 秒请求超时。进程被系统冻结时客户端没有执行机会，宿主仍会关闭连接；返回时达到 10 秒离开阈值会直接重建，避免陈旧 Live 状态。
- 回归覆盖：AEAD 大封印帧可正常解开、无启动缓存时看板随 Live 自动加载、预设随每次新 Live 重载、后台保活 probe 持续发送、短时返回探测死链以及长离开强制换 socket；完整 `testDebugUnitTest` 结果见本次交付记录。
