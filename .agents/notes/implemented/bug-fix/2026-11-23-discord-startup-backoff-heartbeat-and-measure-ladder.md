# Agent Note: Discord 机器人：启动退避与心跳存活；测量仪恢复阶梯按故障归零

Status: implemented

## Problem

对 [discord/bot](../../../../discord/bot/README.md)、[discord/provision.mjs](../../../../discord/provision.mjs) 与 Sources/MeasureKit (`Sources/MeasureKit/ProbeEngine.swift`, retired) 做只读勘察，结合线上日志量出六处：

1. **启动时第一个 REST 调用没有退避**。解析频道的 GET 只在 429 上重试，网络错误直接上抛，进程以退出码 1 结束，被 launchd 每 10 秒拉起一次。线上 16 天里 252 次「启动失败：fetch failed」对 9 次成功启动；顶层只打印 `error.message`，而 Node fetch 的网络错误 message 恒为 `fetch failed`，真正的原因在 `error.cause.code`，252 行日志彼此完全相同。
2. **网关日志字段**：`socket-error` 落的 `message` 恒为空串（线上 216 行全是），兜底 `?? 'socket error'` 永不生效；`socket-closed` 只记 code，「网络抖动」与「从未握手成功」在日志里分不开。
3. **心跳没有记账**：`HEARTBEAT_ACK` 是空 case，心跳只单向发送。对端静默消失而 TCP 还挂着时，进程会一直认为自己在线；Discord 网关文档要求两次心跳之间收不到 ACK 就以非 1000 码断开重连。
4. **只读频道名写死在代码里**：`provision.mjs` 的 `READ_ONLY_CHANNELS` 与 `structure.json` 是两套来源。在配置里给 announcements 或 changelog 改名后，权限覆盖命中不上，整表校正会把 `@everyone` 的 `SEND_MESSAGES` 拒绝位抹掉。
5. **`provision.mjs` 的请求没有超时，429 的等待没有上限**：`retry_after` 直接乘 1000，Discord 给到小时级就睡小时级；连接卡住时只能靠操作者中断。
6. **测量仪的恢复阶梯不按故障归零**：`recoveryAttempt` 只在 `start()` 里清零，同一次测量会话里第 2 次故障直接落到「新机器密钥」，累计 3 次尝试之后任何新故障立刻记 `recoveryExhausted`——而 [measurement-protocol.md](../../../../docs/measurement-protocol.md) 把阶梯描述为一次故障内的阶梯，并把 `recoveryExhausted` 解读为「tsnet 在 iOS 上进程内不可恢复，架构决策必须改」。仪器的结论会被这个计数带偏。

## Decision

- **启动**：解析频道遇到网络错误在进程内按网关重连的同一套阶梯重试（`RECONNECT.maxAttempts` 8 次，`backoffDelay` 的 1、2、4、8、16、32、60 秒），最后一次仍失败才以退出码 1 结束；`RestError`（401、403、404 一类）是确定性失败，立即上抛、不等待。顶层失败行与重试日志都带 `cause.code`。十分钟的断网从约 60 次冷启动降到约 4 次。
- **日志**：`socket-error` 去掉恒空的字段；`socket-closed` 记 reason、wasClean、这条 socket 存活的毫秒数与是否到过 READY。固定字段与事件名不变。
- **心跳存活**按 tick 计数，不看墙钟：READY 之后连续两个心跳周期一个入站帧都收不到（ACK 或任意帧都算活着），就以 4000、`no-ack` 断开并走同一套退避；READY 之前不计时。阈值 2 留了整整一个周期的余量。
- **只读频道**：`validateStructure` 断言这两个名字仍以原名作为文本频道存在，否则中文报错并拒绝执行，dry-run 与 `--apply` 都在发请求之前被拦。`structure.json` 不加字段。
- **`provision.mjs`**：每个请求带 20 秒超时（每次尝试一个独立的 `AbortSignal.timeout`），`retry_after` 封顶 60 秒；重试次数常量、报错文案与三个注入点不变。
- **恢复阶梯**抽成值类型 `RecoveryLadder`：第 1 级 preserve、其后 fresh、超过上限即耗尽；恢复成功与判自己耗尽都算这一次故障结束。MILESTONE 行格式、三个里程碑的出现时机、`close()` 永不 await、每代一个独立目录、banner 文案、`failureStreak` 的三次阈值都没动。
- **测试落点**：根包此前没有任何测试目标。`Package.swift` 增加 `MeasureKitTests`，Makefile 增加 `test-measure`；它不并入 `check`，因为根包依赖 79 MB 的 CTailscale 解析。`discord/bot/README.md` 的行为契约与 `discord/README.md` 的权限、429 两节按新行为更新。

## Alternatives considered

- **启动重试三次**（第一版）：进程只多撑约 3 秒就退出，launchd 的 10 秒节流照旧，十分钟断网仍是约 46 次冷启动，而每次启动多写两行重试日志，日志反而更多。落选，次数与节奏都取网关重连那一套。
- **启动时按状态码区分 5xx 重试**：线上故障是网络抖动而不是 5xx，加状态分类只增代码。落选。
- **把 `event.error` 序列化进 socket-error 日志**：undici 的 ErrorEvent.error 内容不稳定，属于猜测。落选，改为在 close 事件上记真实存在的字段。
- **按墙钟判心跳超时**：心跳间隔可被服务端改，墙钟要另记时刻、与时序耦合。落选。
- **把只读频道列表搬进 `structure.json`**：等于让配置有权放宽权限。落选，代码里的名字成为硬约束。
- **只在恢复成功时归零阶梯**：耗尽之后 `failureStreak` 不会回到 3，新一轮永远停在「首次即 fresh、随即耗尽」。落选，耗尽也算一次故障的结束。
- **任何一次 dial 成功都归零**：耗尽分支已经覆盖所需场景，多一处重置只增耦合。落选。

## Consequences

- discord 单测从 65 条与 35 条增加到 72 条与 40 条，自检仍是 17 项，全部在 Node 26 下通过；`--selfcheck` 不触网、缺令牌的早退不变。
- 心跳判据、启动退避、网关日志字段都没有在真实 Discord 网关上验证过（本轮不连线上服务）；阈值 2 的余量依据是「健康连接每一拍都有一条 ACK」。
- 给只读频道改名从此是硬错误。两个模板帖的测试夹具必须声明这两个频道，否则会被新守卫判为不合法。
- 429 被封顶后，日志写的是实际等待的秒数（60）而不是 `retry_after` 的原值。
- 根包的纯逻辑从此可以离线测试；测量仪这条修复没有在真机上验证（会动 Secure Enclave、锁屏与真实网络），依据是四条阶梯单测与对故障检测入口的代码阅读：`failureStreak` 只在等于阈值时触发一次，耗尽后不会形成重试循环。修复后代码行为与 `measurement-protocol.md` 第 240 行的描述一致，文档不用改。
