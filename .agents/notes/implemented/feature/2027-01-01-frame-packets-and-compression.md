# Agent Note: 加密前分片与压缩下行帧

Status: implemented

## Problem

现场日志显示，一个约 696 万字符的 JSON 响应在慢中继上被当作单条有序帧传输，耗时约 21 秒；排在其后的 W1 回执超过等待窗后触发了会话重建。现有 `frame.deflate.v1` 只用于未加密的 WebSocket binary 帧，AEAD 发送路径会直接加密 JSON，密文无法再压缩。仅修回执边界只能避免误断，不能降低字节数和队头阻塞。

## Decision

新增仅在客户端声明、宿主回显后启用的 `frame.packet.v1`，方向为宿主到客户端。宿主在加密前对每条 JSON 独立做裸 DEFLATE，只有转 base64url 后明显更小才采用；超过 64 KiB 字符或采用压缩时，写成带 `id/i/n/e/d` 的 `pkt` 包装。每个分片继续是普通文本帧，分别经过现有加密和 W1，不修改方法、事件、单写者、加密算法或协议 minor。

宿主保持业务帧顺序，第一个分片同步写出，其余每轮事件循环写一个，以便底层回执/探测插入；客户端只负责在解密后、Envelope 解码前完成有序重组。两侧限制未完成消息数、分片数、保留字节和解压输出；乱序、畸形、嵌套或超过 10 MiB 的输出被丢弃。旧客户端不声明能力，原路径不变。

## Verification

- 宿主 `frame-packet.spec.ts`：压缩往返、非 BMP Unicode、分片大小、上下界、解压炸弹、能力只向声明方回显，以及真实连接经排队路径发送大型事件；宿主完整 106 个测试文件（1412 项通过、6 项跳过）、类型检查、Lint 与测试纪律门禁通过。
- Android `FramePacketsTest` 覆盖同一编解码边界和非 BMP 文本；全量 `testDebugUnitTest` 与 `lintDebug` 通过。
- iOS 新增源码与 `FramePacketsTests`，但当前 Windows 无 Swift/Xcode，未编译未运行。
- 真机、运营商中继和长时间流量收益未验证；本轮结论仅来自源码、宿主/JVM 测试与现场日志。

## Alternatives considered

- 在加密后压缩或启用 WebSocket permessage-deflate：密文不可压缩，且当前承载没有扩展协商入口。
- 把 W1 等待窗继续调大：只能推迟队头阻塞，不能减少传输压力。
- 复用 `frame.deflate.v1` 作为安全连接内包装：已声明该能力的旧客户端无法识别，必须新增能力。
- 把所有分片同步写入 socket：大队列仍在，底层回执仍可能被堵；改为有序逐片调度。

## Consequences

下行 JSON 通常缩小，单条大响应不再作为一个不可分割单位传输，但增加了包装开销和压缩 CPU。客户端到宿主的大载荷当前仍走原路径；这不是双向压缩或通用流式 RPC。
