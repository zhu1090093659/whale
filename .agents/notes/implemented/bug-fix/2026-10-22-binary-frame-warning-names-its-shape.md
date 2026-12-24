# Agent Note: 解不开的 binary 帧要说得清它像什么

Status: implemented

## Problem

真机日志（2026-10-22 21:57–21:59）里有一条孤零零的告警：

```
t=+1703.825s ERROR board.snapshot: board.snapshot timed out
t=+1703.924s WARN  undecodable frame: malformed frame: binary frame is not raw DEFLATE
t=+1703.974s LINK  socket died: 未能完成该操作。Socket未连接 (since=0.0s)
```

30 分钟里只有这一条，而同一次运行里 text 帧成千上万。它把完全不同的五种线上形态塌成同一句话——zlib 容器、截断一字节、忘了压缩的 JSON、空载荷、gzip 容器。事后读日志的人没有任何办法把它指回发送侧还是接收侧，**这才是要修的洞**。

定性要先排除两侧：

- 桥侧只有一条 binary 出口（`dsh-web/packages/dsh-remote-bridge/src/core/envelope.ts` 的 `outboundPayloadOf` → `deflateRawSync`，1 KiB 阈值、压不小就走 text；`src/host/websocket.ts` 按 `payload.length` 算长度前缀、`Buffer.concat` 拼接、不分片），写出的载荷恒等于合规 raw DEFLATE。
- 中继（`dsh-web/market/worker/src/relay.js`）只做 `fetch` 透传、整文件没有消息级处理，"forwards bytes verbatim"；隧道是 cloudflared HTTP/2 直通；桥侧也没有 RFC 7692 permessage-deflate（自实现 WS 帧编解码，101 从不发 `sec-websocket-extensions`）。
- 客户端对合规 raw DEFLATE 一律解得开，且**没有隐藏尺寸上限**：32 KiB 线上字节解出 33.5 MB 仍成功；10 MiB 天花板只由 `Envelope.decode` 在 inflate **之后**施加。

于是这条告警的正确读法是"到达客户端的载荷不是桥写的那段字节"，而不是"某一侧有 bug"——而现有文案把五种可能压成一句，无法再往前一步。

它不致命：接收循环解不开就记 WARN 后 `continue`，socket 不由它关闭（50 ms 后那条 `socket died` 走的是 `receive()` 抛错分支，并把 `since=0.0s` 写出来是因为这条 WARN 已经把 `lastReceivedAt` 推成当时）；丢的那一帧几乎只能是那个 15 s 前就已超时的 `board.snapshot` 响应（id 68，`+1690.094` 发出），而看板在 `noteReadFailure` 之后保留旧快照、权威始终在宿主，下一次读即恢复。

## Decision

`Envelope.inflate` 的 catch 里补上线上字节的事实与它"看起来像什么"，行为不变（依旧抛 `malformed`）：

- 空载荷、zlib 头（`0x78` 且前两字节大端 % 31 == 0）、gzip 头（`1f 8b`）三句用肯定语气——计数与魔数是事实。
- `0x7b` 与"BTYPE 合法但解不开"两类降为 `looks like`：0x7b 在 RFC 1951 里是合法 fixed-Huffman 首字节，一段没压缩的 JSON 与一段断在这里的 DEFLATE 流在字节上不互斥；走到这个分支时解压已经失败过，"看起来像"是这条日志能承担的最强说法。
- 其余一律 `unrecognised`，不猜。

WARN 级别不动，`continue` 不动，线路格式不动，`ProtocolV1` 一个字不动，不做 minor 升级。

## Alternatives considered

- **把 WARN 降级或静音**。落选：那是把"定不了责"改成"看不见"，下一次同类故障连一条线索都不会留下。
- **失败后按 zlib 再解一次当兜底**。落选：会把发送侧缺陷变成静默通过，而且违反协议"无法解压的 binary 帧按畸形帧处理"这条冻结口径——一个非合规发送方从此得不到任何反馈。
- **给 binary 帧加版本字节或容器标签**。落选：要改线路格式、要一次 minor 升级、要给老宿主留分支，换来的只是"不用看 4 个字节"，一个实际故障都没修。
- **把 `EventLog` 里的 `bytes=` 一并改成线上字节数**。本轮不做：那是全局日志格式（`SEND/RECV` 每行都受影响），与这条告警不是同一个改动面。记在这里是因为它是同一个观测洞的另一层级：现在 `bytes=` 取的是解压后文本长度，所以整份日志里 `bytes=` 与 `res=` 恒等，连"某一帧是不是压缩来的"都读不出来。

## Consequences

- 下一次这条 WARN 出现时，它自己会说清往哪边查：`78 xx` → 发送侧发了 zlib 容器；`b5..` 合法却断 → 传输被截；`7b` → 忘了压缩；`1f 8b` → gzip 容器。
- 代价是那句 WARN 长约 40 字节，且 `EnvelopeError.malformed` 的字面量从此是断言面：`FrameDeflateTests` 的四处旧断言与新增的 `InflateProbeTests` 都按形态逐条钉住，改文案会红。
- **故障帧本身仍未定责**：它的线上字节数与前 4 字节在那份日志里没有记录，所以无法在 zlib 头／截断／其他之间二选一。这正是这次修复要解决的下一轮取证条件，不是这一轮能给出的结论。
- 未证明：桥未部署验证（`dsh-web` 只读，一个字节未动）；CF 边缘是否在消息级改写未抓包；运行中的宿主进程实际加载的 bridge 模块路径未从进程侧核对（源码与 `lib/` 编译产物一致）。
