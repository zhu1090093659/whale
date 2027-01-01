# Agent Note: 单个 W1 回执迟到不得终止仍存活的多路径会话

Status: implemented

## Problem

现场 Android 帧日志中，WebRTC 仍在协商、自动 UDP 直连处于 `random-symmetric` 退避时，一个约 696 万字符的业务帧占住有序 WebSocket；随后业务快照约 15 秒超时。紧接着 `RouteBond` 以 `waiting-timeout` 结束整个 bond，WebRTC 才因会话关闭收到 `local-close`，手机重拨。WebRTC 建好后流量绕开该队列，所以连接看起来恢复流畅；没有可用辅路时则反复重连。

W1 的 `a` 是传输收据，不等待业务结果，但会排在同一个 WebSocket 的大帧之后。等待窗只应提示补送或换路，不能仅凭一个包尚未确认就断言整条连接已死。旧实现只在原包位于直连时改发主路；原包本来就在主路时，等待窗到期直接 `failWith("waiting-timeout")`。宿主侧也有相同的 12 秒关闭分支。

## Decision

- Android、iOS 与仓外 `dsh-remote-bridge` 的主路等待分支都不再调用会话失败。原包位于其它路径且主路可发送时，仍把**同一个已封存 W1 包**改发主路；否则重置等待时间并继续由原重试循环补送。
- 不重新封存、不重新发起业务 RPC。业务请求仍由各自的上层超时处理；迟到收据可以清除传输重试记录。窗口/资源上限、基础连接失活、策略关闭或显式吊销仍按原语义结束会话。
- 更新协议 §41.6 与实现状态，明确单个回执超过等待窗不是关闭条件；本项不改变大帧仍可能延迟业务响应的边界，也不以延长超时掩盖该边界。

## Verification

- Android `RouteBondStabilityTest.delayedReceiptOnPrimaryKeepsSessionAndRetriesSamePacket` 以 150 ms 等待窗验证：主路仍活时回执迟到不会调用失败回调，重发的是同一条密文。已执行定向 Gradle 测试并通过。
- 仓外仓库 `bond.spec.ts` 新增同场景，验证 100 ms 等待窗后主连接不失败且同一 W1 数据包被重试。已执行该文件，12 项通过。
- iOS `DirectUpgradeTests` 新增迟到主路回执用例；本机为 Windows，无 Swift/Xcode 工具链，未编译未运行。
- 未做运营商实网复验；大帧的业务级超时和吞吐仍待单独分片/流控改动。

## Alternatives considered

- **只把 15 秒等待窗调大。** 落选。大帧在慢链路上的排队时间没有固定上界，调到 30 或 60 秒只是把现场推迟到更大的帧。
- **关闭 WebRTC 或自动直连。** 落选。日志已证明关闭发生在 WebRTC 之后；成功建立的辅路反而避开了被大帧堵住的主路。
- **回执超时后重新发一条新 RPC。** 落选。写操作可能已经执行，未知结果不能由传输层重放。
