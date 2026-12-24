# Agent Note: 中继每流高低水位背压、结构化失败响应与连接器平滑顶替

Status: implemented

## Problem

对照 yetone/alma-relay 的自托管中继后，判定我们现役链路的三个缺口——DO 汇合桥无每流背压在先、失败响应是 HTML/纯文本在后、换 connector socket 时全量硬失败。

## Decision

跨两仓（dsh-web 与本仓）协同落地整套流控背压、失败码收敛、连接器平滑顶替与客户端重拨机制：

1. **失败码收敛与规范化**：dsh-web 新增 `market/worker/src/relay-failure.js`，把七个码的状态、文案、可重试集合收敛成一处：`instance-offline` 503、`relay-storage-unavailable` 503、`connector-replaced` 503、`connector-closed` 502、`stream-stalled` 504、`invalid-registration` 502、`rate-limited` 429；可重试的除 `invalid-registration` 外全部带 `x-relay-retryable: 1`。
2. **每流高低水位背压**：窗口参数数值真值在 `market/worker/src/relay-limits.js`（`BRIDGE_STREAM_HIGH` / `BRIDGE_STREAM_LOW` / `BRIDGE_STREAM_STALL_MS` / `BRIDGE_STREAM_PAUSED_CAP`），窗口逻辑在 `market/worker/src/relay-bridge.js` 给每条流加窗口：HIGH 1 MiB / LOW 256 KiB，DO 超 HIGH 发 `{t:'pause',id}`、低于 LOW 发 `{t:'resume',id}`；暂停后仍接收至 HIGH+LOW 以免丢弃合规连接器的在途帧，超出部分丢弃并计数；连续 60 s 无 drain 进展则收割，HTTP 答 `stream-stalled` 504、4002 已定义但当前无触发路径。
3. **连接器优雅顶替**：换 socket 顺序改为标记 → 失败 → 关闭：旧连接名下在途流答 `connector-replaced` 503（可重试），手机 WS 关 4001，旧连接迟到的 close 事件被 replaced 标记挡住。
4. **宿主读取暂停与句柄表**：宿主侧 `packages/dsh-remote-bridge/src/host/relay-bridge-connector.ts` 收到 pause/resume 真正暂停上游读取（HTTP 响应体与 WS socket），并补上响应体句柄表，修掉流式中途取消时的上游句柄泄漏。
5. **失败响应体格式**：中继代理路径失败体一律 `{ok:false,code,message}`；例外不止离线 HTML（只有 GET 且 Accept 含 `text/html` 仍返回离线 HTML 页），还有 WS 升级被拒时的 502 纯文本（原因：URLSessionWebSocketTask 读不到升级响应体，后者已属放弃项）；注册面 429 与服务端存储失败保留旧 error 拼写供插件读取。
6. **iOS 客户端智能重试**：iOS 侧新增 `Remote/Sources/RemoteKit/RelayFailure.swift` 解析失败体与 4001/4002，可重试的中断复用既有立即重拨通道（`RetryVerdict.dialNow`），不新增退避参数、不重置连续失败计数；非可重试错误的用户可见文案逐字未变。

### 兼容矩阵

这是本轮最容易被后继者破坏的部分：
- **新 Worker + 旧 connector**：旧连接器继续发帧，DO 丢弃超限载荷并计数，不断流、不 OOM；
- **新 connector + 旧 Worker**：连接器不发新帧即行为与改动前一致。

### 提交

- dsh-web `c63b781d5`（桥侧六文件）
- dsh-web `4d6f347c6`（失败体回归锁 spec）
- dsh-web `37e14fc77`（限制常量收敛）
- 本仓 `d89cbdf`（iOS 四文件）
- 本仓 `9c0a5da`（close code 捕获点修复，该记录已有一节详述它）

## Alternatives considered

- **WS 流的背压**：放弃。Workers 运行时不暴露手机 WebSocket 的排水量（无 bufferedAmount、无 drain 事件），4002 已定义但当前无路径触发，属平台限制。
- **WS 升级失败体的 JSON 化**：放弃。URLSessionWebSocketTask 在升级被拒时不暴露响应体与响应头，客户端读不到，故两处升级路径保留原有 502 形状。
- **契约里原定的 cancel 帧**：放弃。仓库里已有 `{t:'close',id,reason}` 承载同语义，按“存在就复用”改为复用。

## Consequences

- 单流在途字节被钉在 1.25 MiB 以内（HIGH 1 MiB 加上 LOW 256 KiB 的在途余量），因此单条长流不可能再撑爆 DO；实例级上界仍是并发流数乘以该值。
- 换 connector socket 实现了平滑优雅顶替，在途流与手机端均可按可重试语义立即重拨恢复。
- 中继代理错误响应结构化，客户端具备确定性的状态码与重试判定能力。
- 老 connector 配慢手机时，被丢弃的字节会让手机收到 200 但少字节；分块响应（chunked）下客户端无法察觉，只有带 Content-Length 的响应才会暴露。

## close code 的捕获点与唤醒路径是两个独立缺陷

- 缺陷一：close code 只在 hello 请求的 catch 里读，而那个 catch 要等请求退出才轮到。
- 缺陷二（15 秒白等的真正来源）：reader 在套接字死掉时只记一笔就抛出，没有人叫醒还在等 hello 的请求，于是只能等 requestTimeout 15 秒把它带出来。只修任一条都不够。
- 修法：用 URLSessionWebSocketDelegate 的 didCloseWith 作权威捕获点并在 close 当刻推给客户端；socket.closeCode 只在没有 delegate 记录时兜底；.invalid 一律当作没有码；套接字死亡时立刻失败仍在等的请求。
- 实测（Duo 模拟器，桩在握手后 400 ms 发 close 4001）：修复前 close→重拨 15 000 ms，修复后约 19 ms；9 次死亡对 9 次重拨，无双触；日志来源标记 (record)/(task)/(delegate) 使「码从哪来」可证，实测 8/9 为 (record)、1/9 为 (task)。
- 决策：可重试中断仍计入 ReconnectPolicy 的连续失败预算，因此一个每次连接都发 4001 的中继会在约 4 秒内花完 8 次预算并进入 failed。这是刻意选择，用来避免连接器抖动时形成无上限热循环。
