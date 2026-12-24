# Agent Note: 帧压缩能力 frame.deflate.v1

Status: implemented

## Problem

中继链路上的成本结构是「字节」而不是「往返」。2026-10-19 用 `make probe-relay` 实测（5 样本中位数）：一个往返约 **410 ms**，吞吐约 **240 KB/s**。于是 `session.list`（153937 B）耗时 1099.6 ms、`session.snapshot`（518373 B）耗时 2496.7 ms；同一条载荷走 loopback 只要 101 ms 与 6.8 ms。拟合出的 `t ≈ 0.41 s + 字节/240 KB/s` 对两条大响应都成立，说明名册里 64%、基线里 86% 的时间都花在搬字节上。

而这些字节几乎全是可压缩的 JSON：重复的键名、成百上千条同形状的会话行、整段助手文本与工具输出。

permessage-deflate 用不了，有两条互相独立的理由：客户端 `URLSessionWebSocketTask` 没有设置 `Sec-WebSocket-Extensions` 的 API，扩展头根本发不出去；宿主 `ws-frames.ts` 也直接拒绝带 RSV 位的帧，101 响应从不发 `sec-websocket-extensions`。所以压缩只能由协议自己承载。

## Decision

新增能力名 `frame.deflate.v1`（[协议契约 §20](../../../../docs/protocol-v1.md)）：声明了该能力的连接，服务端可以把下行帧改成 WebSocket **binary** 帧，载荷是 `deflateRaw(原 JSON 文本)`（RFC 1951 裸 DEFLATE，等级 6）。

四条边界写死在契约里：

- **只在声明后**：未声明的连接零 binary 帧，行为逐字不变（公告不是协商）。
- **只在服务端→客户端**：上行仍是 text。绑定一端的风险最小，且上行体积比下行小一到两个数量级。
- **阈值 1024 字节，压不动就回退 text**：绝不允许为了「用上新能力」而发出更大的帧。
- **10 MiB 上限按解压后计**：判定点仍在解析前，与 §1 同源。

`hello.r.minor` 由 7 提到 8，能力名追加在 `capabilities` 末尾，既有槽位一格没动。

## Alternatives considered

- **permessage-deflate**：落选，且不是偏好问题而是不可能——客户端发不出扩展头，服务端拒绝 RSV 位。要支持它得同时改 iOS 的网络栈（做不到）与宿主的帧层。
- **在中继 worker 上压缩**：落选。中继只做反向代理，改它要动 Cloudflare 部署；而且压缩应当是生产数据的一方的责任，worker 压缩会把 CPU 成本放到边缘、把协议知识放到两处。
- **只做载荷裁剪**（`session.snapshot.trim.v1` / `.page.v1` 默认化）：不落选，但**不够**。实测已声明这两个能力的探针仍然拿到 518 KB 的基线——那份内容本身就是一个大会话，裁不出量级差；裁剪是下一步的补充，不是替代。
- **zlib 容器（带 adler32 尾）而不是裸 DEFLATE**：落选。裸流少 6 字节且与 Apple 的 `NSData.CompressionAlgorithm.zlib`（实际是裸 DEFLATE）直接对齐，两侧都不用自己剥头。

## Consequences

- 客户端接收路径必须单一化：text 与 binary 只差「解压一步」，其余（10 MiB 上限、日志、解码）看到的是同一段文本。
- 每帧独立压缩、不共享窗口：小帧不压，大帧各压各的，实现简单且没有跨帧状态。
- 压缩比与耗时以真机/中继实测为准，数字落在 `docs/evidence/` 的测量卡里，不在本记录里复述。
