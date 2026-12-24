# 形式化验证报告（TLA+ / TLC 与 Z3 SMT）

> **修复闭环状态（2026-12-09 独立验收确认）**：本报告初稿记录于 `2ecfcf4`（源码修复前快照，表中所列行号对应 `106fd7f` 基线）。截至 `8c594b8`，本报告检出的全部 31 项源码反例（含全部 P0/P1）均已在对应生产代码中实质修复并落入回归测试（`Server/go` 见 `57d2470`/`3bd26d8`，`discord/` 见 `43407a9`/`75c4e70`，`RemoteKit` 见 `86ee9cd`/`7007e79`，`Remote/App` 见 `5153a00`/`9b44a04`），`bash formal/run.sh` 32/32 机检通过。

本报告基于仓库当前工作树源码的逐行核验，在 `formal/` 下构建并执行了完整的机器检查形式化验证套件：使用 TLC（TLA+ 2026.12.06 / OpenJDK 21）对 5 个并发与生命周期状态机模型同时运行 `Mode = "current"`（复现真实反例）与 `Mode = "fixed"`（穷尽无错证明），并使用 Z3 5.5.0 对 15 项数值、帧边界、策略、合并与权限不变量执行 SMT 求解。全部 32 项隐式不变量均已获得机器验证结论，`bash formal/run.sh` 总耗时约 13 秒，退出码为 0。

## 总览统计

| 维度 | 数量 | 说明 |
|---|---|---|
| 覆盖隐式不变量总数 | 32 | RK-01..RK-11 (11) / APP-01..APP-04 (4) / GO-01..GO-12 (12) / BOT-01..BOT-05 (5) |
| 现网实现直接证明成立（PROVED） | 1 项整条 + 3 项子定理 | GO-10（整条）；RK-01 解压上限、APP-04 StopVerifier、BOT-05 truncateReply（子定理） |
| 现网实现检出机器反例（COUNTEREXAMPLE_FOUND） | 31 项 | 每一项均附 TLC 反例轨迹或 Z3 SAT witness，并在修复模型上全部 PROVED（0 错误 / UNSAT） |
| TLA+ 模块（TLC） | 5 个模块 / 20 条不变量检查 | 20/20 `current` 检出反例（rc=12）；5/5 `fixed` 穷尽证明 0 错误（rc=0） |
| Z3 SMT 脚本 | 2 个脚本 / 41 条求解检查 | 覆盖 IEEE-754 Float64、64 位有符号位向量、线性整数与布尔策略模型 |

---

## 一、RemoteKit（RK-01 .. RK-11）

| ID | 判定结果 | 验证工具与输出 / 状态数 / Witness | 源码位置 | 所需修复 |
|---|---|---|---|---|
| RK-01 | COUNTEREXAMPLE_FOUND（解压上限 PROVED；尾部字节 COUNTEREXAMPLE；fixed PROVED） | Z3 (`verify_framing_and_numbers.py`): 解压上限 `<= 10 MiB` -> `UNSAT`（PROVED）；尾部字节 `current` -> `SAT`（`src_size_remaining=1`）；`fixed` -> `UNSAT` | `Remote/Sources/RemoteKit/Envelope.swift:85-171`（第 159-160 行 `COMPRESSION_STATUS_END` 未检 `stream.src_size == 0`） | 在 `case COMPRESSION_STATUS_END:` 分支校验 `stream.src_size == 0`，否则返回 `.malformed` |
| RK-02 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_framing_and_numbers.py`): 2^53 碰撞 -> `SAT`（`i1=88829776738910202, i2=88829776738910203`）；饱和溢出 -> `SAT`（`d=1*(2**63)`，`Double(Int64.max) == 2^63`）；`fixed` -> `UNSAT` | `Remote/Sources/RemoteKit/JSONValue.swift:107-116` | 在 `fromSerialized` 中先通过 `CFNumberIsFloatType` / 严格范围 `double >= -2^63 && double < 2^63` 判定整数，避免 `2^63` 饱和夹断为 `.int(Int64.max)` 且避免超 `2^53` 整数经 `Double` 坍缩 |
| RK-03 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`BridgeClientActor::Inv_RK03_NoDuplicateEmit`): `current` -> 反例（26 states / 19 distinct）；`fixed` -> 0 错误（146 states / 51 distinct）。Z3 (`verify_framing_and_numbers.py`): `seq+1` 溢出 -> `SAT`（`seq=9223372036854775807`）；`fixed` -> `UNSAT` | `Remote/Sources/RemoteKit/BridgeClient.swift:1491-1497`；`Remote/Sources/RemoteKit/SeqTracker.swift:35-49`（第 41 行 `expectedNext = seq + 1`） | 收到 `.duplicate` 时直接丢弃不再 `emit`；`SeqTracker.observe` 在 `seq == Int.max` 时拒绝或饱和，避免有符号加法陷阱 |
| RK-04 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`BridgeClientActor::Inv_RK04_NoOrphanTimeout`): `current` -> 反例（73 states / 40 distinct，`pending=FALSE` 时遗留 `timeoutAlive=TRUE` 与 `sentLeaked=TRUE`）；`fixed` -> 0 错误（146 states / 51 distinct） | `Remote/Sources/RemoteKit/BridgeClient.swift:772-791, 937-987`（第 943 行 `await socket.send` 挂起后未重检 `pending[id]`） | `transmit` 在 `await socket.send` 恢复后检查 `pending[id] != nil`，若请求已提前 `settle` / `failAllPending` 则立即返回，不写 `sentFrames` 也不启动 `timeoutTasks` |
| RK-05 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`BridgeClientActor::Inv_RK05_FailoverSafe`): `current` -> 反例（14 states / 11 distinct）；`fixed` -> 0 错误（146 states / 51 distinct）。Z3 (`verify_policy_and_entitlements.py`): `current` -> `SAT`（`base_has_id=False, ann_has_id=True, base_host=1, ann_host=0`）；`fixed` -> `UNSAT` | `Remote/Sources/RemoteKit/BridgeClient.swift:604-610`（第 608 行在 epoch 中途重置 `walk`）；`Remote/Sources/RemoteKit/OriginFailover.swift:64-67, 339-342`（`namesSameHost` 缺 ID 时返回 `true`） | `setLANAddress` 仅更新 `basePair`，推迟到 `rearmWalkIfNeeded()`（epoch 起点）重建 `walk`；`OriginFailover.following` 要求两端都解析出有效 `hostID` 且相等，阻止纯 LAN 基准被公告劫持 |
| RK-06 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`BridgeClientActor::Inv_RK06_SingleForegroundProbe`): `current` -> 反例（132 states / 59 distinct，`aliveTasks = {"t1", "t2"}` 出现孤儿探测任务）；`fixed` -> 0 错误（146 states / 51 distinct） | `Remote/Sources/RemoteKit/BridgeClient.swift:1585-1640`（第 1588 行先 `stopForegroundProbe()`，第 1596 行 `await socket.send` 挂起后第 1603 行直接覆盖 `foregroundProbe`） | 在 `await socket.send` 恢复后再次调用 `stopForegroundProbe()`（并校验当前 `socket` 未被替换）再安装新 `foregroundProbe` 任务 |
| RK-07 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_framing_and_numbers.py`): `current` -> `SAT`（`baseDelay=+0.0, powVal=+oo` 导致 `0.0 * +Inf = NaN`，`Swift.min(NaN, 15.0) = NaN`）；`fixed` -> `UNSAT` | `Remote/Sources/RemoteKit/ReconnectPolicy.swift:35-39` | 在 `delay(forAttempt:)` 中先处理 `baseDelay <= .zero` 直接返回 `.zero`，并对 `seconds.isFinite` 与指数上界做防护，确保结果绝不为 `NaN` |
| RK-08 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`SessionStoreLifecycle::Inv_RK08_AligningAndPager`): `current` -> 反例（50 states / 32 distinct，并发 `loadSnapshot` 交叉返回导致 `aligning` 锁死为 `TRUE` 且覆盖在途 `pager`）；`fixed` -> 0 错误（201 states / 74 distinct） | `Remote/Sources/RemoteKit/SessionStore.swift:5882-5912, 6198, 6323-6390` | 将布尔锁存 `wasAligning` 改为引用计数 `alignDepth`（`aligning = alignDepth > 0`），并在 `loadOlderHistory` 在途时不无条件覆盖 `pager` 状态 |
| RK-09 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`SessionStoreLifecycle::Inv_RK09_NoTransientDeadlock`): `current` -> 反例（31 states / 21 distinct，瞬时断线把 `entry.failure` 持久化置非空，队列永久停摆）；`fixed` -> 0 错误（201 states / 74 distinct） | `Remote/Sources/RemoteKit/SessionStore.swift:3615, 3701-3740`；`Remote/Sources/RemoteKit/Outbox.swift:48-54` | 区分宿主机明确拒绝（`.refused`）与瞬时传输失败（`.disconnected` / `.timeout` / `.notConnected`）：瞬时错误保持 `entry.failure = nil`，重连后自动续传 |
| RK-10 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`SessionStoreLifecycle::Inv_RK10_LiveCardNotDeleted`): `current` -> 反例（77 states / 46 distinct，对账 RPC 在途新到的活卡片被 `held.subtracting(listed)` 误删）；`fixed` -> 0 错误（201 states / 74 distinct） | `Remote/Sources/RemoteKit/SessionStore.swift:1932-1990`（第 1943 行 `await listPendingQuestions()`，第 1975-1979 行无条件淘汰） | 为每张卡片记录到达序号/世代 `cardGen`，对账返回时仅淘汰到达时间早于本次 `question.list` / `ui.list` 发起世代的卡片 |
| RK-11 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`SessionStoreLifecycle::Inv_RK11_LaunchCacheIntegrity`): `current` -> 反例（167 states / 92 distinct，并发写 `meta.json.tmp` 冲突及丢失更新）；`fixed` -> 0 错误（201 states / 74 distinct）。Z3 (`verify_policy_and_entitlements.py`): `RowMerge` 与 `WireRows` 分歧 -> `SAT`（`in_cached=True, in_changed=True, in_removed=True`）；`fixed` -> `UNSAT` | `Remote/Sources/RemoteKit/LaunchCache.swift:313-372`（第 359 行固定 `.tmp` 路径）；`Remote/Sources/RemoteKit/RowMerge.swift:128-193`；`Remote/Sources/RemoteKit/DeltaAnswer.swift:191-197`；`Remote/Sources/RemoteKit/BoardStore.swift:463-485` | 为 `LaunchCache` 增加串行队列/actor 保护 RMW 并改用唯一随机临时文件名；统一 `RowMerge.applyDelta` 与 `WireRows.fold` 对 `changed ∩ removed` 的优先级（`removed` 统一胜出或拒绝非法重叠 delta） |

---

## 二、Remote/App（APP-01 .. APP-04）

| ID | 判定结果 | 验证工具与输出 / 状态数 / Witness | 源码位置 | 所需修复 |
|---|---|---|---|---|
| APP-01 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`BridgeClientActor::Inv_APP01_TeamHubSafety`): `current` -> 反例（48 states / 29 distinct，`setHub` 异步任务登出新 `account` 且旧 `channel` catch 置空新 `currentChannel`）；`fixed` -> 0 错误（146 states / 51 distinct） | `Remote/App/Team/TeamHubModel.swift:175-198`（第 179 行未捕获旧 `account`）；`Remote/App/Team/TeamHubModel.swift:313-365`（第 346 行无条件 `currentChannel = nil`） | 在 `setHub` 中先 `let oldAccount = account` 再 `Task { await oldAccount.signOut() }`；在 `connect()` catch 分支仅当 `currentChannel === channel` 时才置 `nil` |
| APP-02 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_policy_and_entitlements.py`): `current` -> `SAT`（`payload_bytes=8193` 在检查 `<= 8192` 前即触发 `JSONDecoder().decode`）；`fixed` -> `UNSAT` | `Remote/App/UISurfaceView.swift:124-130` | 先校验 `data.count <= UISurfacePolicy.payloadBytes`（8 KiB），通过后再调用 `JSONDecoder().decode(JSONValue.self, from: data)` |
| APP-03 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`BridgeClientActor::Inv_APP03_PoolBounded`): `current` -> 反例（98 states / 50 distinct，可见卡片数超过 `capacity` 时池无界扩张）；`fixed` -> 0 错误（146 states / 51 distinct） | `Remote/App/UISurfacePool.swift:217-291`（第 231-236 行 `makeRoom()` 仅淘汰隐藏项后无条件插入） | 为 `UISurfacePool` 强制执行硬上限：若全为可见项达到 `capacity`，按 LRU 淘汰或拒绝新 `WKWebView` 分配 |
| APP-04 | COUNTEREXAMPLE_FOUND（StopVerifier PROVED；BootstrapToken COUNTEREXAMPLE；fixed PROVED） | Z3 (`verify_policy_and_entitlements.py`): `BootstrapToken.origin(of:)` -> `SAT`（`scheme_allowed=False, has_host=False`）；`fixed` -> `UNSAT`。`StopVerifier` 回执安全定理 -> `UNSAT`（PROVED） | `Remote/Sources/RemoteKit/Pairing.swift:133-179`（第 169-179 行未检 scheme 白名单与非空 host）；`Remote/Sources/RemoteKit/ActionSafety.swift:104-130` | 在 `BootstrapToken.origin(of:)` 中校验 `scheme` 属于 `{"ws", "wss", "http", "https"}` 且 `host` 非空；`StopVerifier` 状态机回执性质已由 SMT 证明成立 |

---

## 三、Server/go（GO-01 .. GO-12）

| ID | 判定结果 | 验证工具与输出 / 状态数 / Witness | 源码位置 | 所需修复 |
|---|---|---|---|---|
| GO-01 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`RelayBridgeStream::Inv_GO01_NoReaderDeadlock`): `current` -> 反例（28 states / 14 distinct，队列满且下游关闭未关 `ended` 导致唯一连接器读协程永久死锁）；`fixed` -> 0 错误（42 states / 16 distinct） | `Server/go/internal/relay/bridge.go:305-329, 421-423`；`Server/go/internal/relay/stream.go:178-183, 351-428` | 在 `serveDownstreamSocket`（及 `serveDownstreamHTTP`）入口添加 `defer stream.closeEnded()`（通过 `closeOnce` 关闭 `s.ended`），确保下游退出必然唤醒阻塞在 `push` 上的读协程 |
| GO-02 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_framing_and_numbers.py`): 下行帧超限 -> `SAT`（`payload_bytes=9928557`，加 5B 头为 `9928562 > 8388608`）；RFC 6455 关闭帧 -> `SAT`（`reason_bytes=124`，`2+124=126 > 125`）；两项 `fixed` 均 `UNSAT` | `Server/go/internal/relay/bridge.go:24, 63-69`；`Server/go/internal/relay/stream.go:31, 460-462` | 将 `maxFrameBytes` 与 `maxDownstreamFrameBytes + 5` 对齐（如 `(10 << 20) + 5`）；在 `writeDownstreamClose` 中按 UTF-8 字符边界将 `reason` 截断至 `<= 123` 字节 |
| GO-03 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`RelayBridgeStream::Inv_GO03_ReleasedNotAttached`): `current` -> 反例（21 states / 12 distinct，已释放租约仍保持附挂或可重新附挂）；`fixed` -> 0 错误（42 states / 16 distinct） | `Server/go/internal/relay/control.go:224-250`（第 244-249 行未驱逐活连接）；`Server/go/internal/relay/server.go:130-180`（第 150-161 行未检查 `lease.ReleasedAt`） | `handleRelease` 落库后主动关闭并摘除 `s.bridge` 中当前活连接器；`handleConnector` 检查 `lease.ReleasedAt != nil` 时直接回 403 拒绝附挂 |
| GO-04 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_policy_and_entitlements.py`): `current` -> `SAT`（`entry_day=0, now_day=-1, used_bytes=1`，NTP 回拨触发 `entry.day != day` 免费清零额度）；`fixed` -> `UNSAT` | `Server/go/internal/relay/quota.go:43-52`（第 48 行 `entry.day != day`） | 将跨日归零条件改为单调递增判断 `day > entry.day`，忽略时钟回拨 |
| GO-05 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`AccountAuthBilling::Inv_GO05_IdentityIntegrity`): `current` -> 反例（133 states / 78 distinct，并发解绑致 0 身份锁死、并发绑定致同 provider 双行）；`fixed` -> 0 错误（89 states / 42 distinct） | `Server/go/internal/api/auth.go:215-241, 280-303`；`Server/go/internal/store/users.go:212-224` | 将 `linkIdentity` / `unlinkIdentity` 的检查与写入纳入单一 SQLite 事务，在数据库层添加 `UNIQUE(user_id, provider)` 约束并在 `DELETE` 中使用 `WHERE (SELECT count(*) ...) > 1` |
| GO-06 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`AccountAuthBilling::Inv_GO06_SuspendedNoPaidRelay`): `current` -> 反例（87 states / 54 distinct，账号停用后仍通过旧 30 天 grant 换得 `plus` 档位）；`fixed` -> 0 错误（89 states / 42 distinct） | `Server/go/internal/api/relaygrant.go:131-140, 175-205` | 在 `handleInternalRelayGrant` / `tierOf` 中加载 `users` 行，若用户不存在、`DeletedAt != nil` 或 `Suspended == 1`，一律拒绝或降回 `free` |
| GO-07 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_policy_and_entitlements.py`): 永不过期反转 -> `SAT`（`now=1, finite_exp=2` 击败 `valueOrZero(nil)=0`）；管理员降级 -> `SAT`（`admin_rank=2, store_rank=1` 覆盖 `pro` 为 `plus`）；两项 `fixed` 均 `UNSAT` | `Server/go/internal/store/billing.go:181-235`（第 206 行 `valueOrZero`、第 218 行仅在 `best == free` 保留 admin） | 比较到期时间时将 `nil` 视为 `+Inf`（严格优于任何有限时间戳）；当现有 `source == "admin"` 且 `tierRank(current.Tier) >= tierRank(best)` 时保留管理员权益 |
| GO-08 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`AccountAuthBilling::Inv_GO08_WebhookConsistency`): `current` -> 反例（51 states / 34 distinct，去重落库后崩溃致重试静默丢单，且乱序旧 `DID_RENEW` 复活已退款订阅）；`fixed` -> 0 错误（89 states / 42 distinct） | `Server/go/internal/api/appstorenotify.go:73-174`；`Server/go/internal/store/billing.go:80-97` | 将 `InsertAppStoreEvent`、`UpsertSubscription` 与 `RecomputeEntitlement` 包裹在同一 SQLite 事务中；在 `subscriptions` 表记录并比较事件单调时间戳（如 `signedDate`），拒绝陈旧事件回写 |
| GO-09 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_framing_and_numbers.py`): `float64->int64` -> `SAT`（`claim_f64=1*(2**63)` 回卷 `MinInt64`）；`Exp*1000` 溢出 -> `SAT`（`exp_sec=1155192701567122399`）；`x5c IsCA` -> `SAT`（`sig_valid=True, issuer_is_ca=False`）；三项 `fixed` 均 `UNSAT` | `Server/go/internal/api/jwtverify.go:277-283`；`Server/go/internal/api/appstorenotify.go:208-214`；`Server/go/internal/api/relaytoken.go:82`；`Server/go/internal/api/appstoreverify.go:81-112` | 转换 `float64` 到 `int64` 前校验有限且在 `[-2^63, 2^63)` 内；`verifyRelayToken` 直接按秒比较 `payload.Exp <= time.Now().Unix()`；`verifyCertificateChain` 强制校验所有非叶证书 `BasicConstraintsValid && IsCA` |
| GO-10 | PROVED | Z3 (`verify_framing_and_numbers.py`): `UTF-8 4 MiB => UTF-16 > 256 KiB` -> `UNSAT`（数学证明成立：任何 4,194,304 字节序列的最小 UTF-16 码元数为 `ceil(4194304/3) = 1,398,102 > 262,144`，`LimitReader(4 MiB)` 永不会静默放过截断体） | `Server/go/internal/api/json.go:15-43, 102-109` | 无需修复；现网 4 MiB 读上限与 256 KiB UTF-16 码元上限的组合关系已获严格证明 |
| GO-11 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`AccountAuthBilling::Inv_GO11_RateLimitExact`): `current` -> 反例（109 states / 65 distinct，双语句拆分的 `Exec`+`QueryRow` 在并发递增时触发误拒 429，跨窗时产生限流穿透）；`fixed` -> 0 错误（89 states / 42 distinct） | `Server/go/internal/store/ratelimit.go:13-31` | 将 `INSERT ... ON CONFLICT DO UPDATE` 与读取合并为单条 `INSERT ... ON CONFLICT DO UPDATE ... RETURNING count`（或置于显式事务中） |
| GO-12 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`AccountAuthBilling::Inv_GO12_PushAndLA`): `current` -> 反例（127 states / 75 distinct，并发推送绕过 `PushMarksClear` 双发，`RetirePushActivity` RMW 竞态覆盖新注册 Live Activity）；`fixed` -> 0 错误（89 states / 42 distinct） | `Server/go/internal/api/push.go:295-312`；`Server/go/internal/store/push.go:134-160, 172-230` | 将 `PushMarksClear` + `RecordPushMarks` 合并为单一原子事务；将 `RetirePushActivity` 改为事务内读取-过滤-写回（或基于 `updated_at` 的 CAS 重试） |

---

## 四、Discord Bot（BOT-01 .. BOT-05）

| ID | 判定结果 | 验证工具与输出 / 状态数 / Witness | 源码位置 | 所需修复 |
|---|---|---|---|---|
| BOT-01 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`DiscordBot::Inv_BOT01_GatewayLivenessAndSeq`): `current` -> 反例（6 states / 6 distinct，READY 前跳过未应答心跳计数致永久僵尸挂起，且重连未清空 `#seq`）；`fixed` -> 0 错误（50 states / 24 distinct） | `discord/bot/lib/gateway.mjs:176-195, 238-252`（第 239 行 `if (this.#ready)` 门控；`#startReconnect` 未清 `#seq`） | 移除 `if (this.#ready)` 门控（并对 HELLO 前握手阶段加超时），同时在 `#startReconnect` 中将 `this.#seq = null` 与 `this.#sessionId = null` 复位 |
| BOT-02 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`DiscordBot::Inv_BOT02_ReplyCapAndStateSave`): `current` -> 反例（61 states / 32 distinct，并发事件同时通过 `count < 3` 致单帖回复超 3 条，且并发 `save()` 争抢固定 `state.json.tmp`）；`fixed` -> 0 错误（50 states / 24 distinct） | `discord/bot/lib/feedback.mjs:544-572`；`discord/bot/lib/state.mjs:118-124`；`discord/bot/index.mjs:424-433` | 按 `threadId` 串行化事件处理（或在调用模型前先占坑），并为 `StateStore.save()` 增加 Promise 串行锁与唯一临时文件名 |
| BOT-03 | COUNTEREXAMPLE_FOUND（fixed PROVED） | Z3 (`verify_policy_and_entitlements.py`): `current` -> `SAT`（`escalate=False, closure_ownerId_set=True` 时闭包 `ownerId` 泄漏进 `allowed_mentions.users`）；`fixed` -> `UNSAT` | `discord/bot/lib/feedback.mjs:774-779`（第 779 行误传闭包 `ownerId` 而非局部变量 `owner`） | 将第 779 行 `buildMessagePayload({ content, referenceId: String(message.id), ownerId })` 改为 `ownerId: owner` |
| BOT-04 | COUNTEREXAMPLE_FOUND（fixed PROVED） | TLC (`DiscordBot::Inv_BOT04_TagsFreshAndBounded`): `current` -> 反例（32 states / 20 distinct，基于旧标签快照全量 `PATCH` 覆盖版主新增标签，且未截断超出 Discord 5 标签上限）；`fixed` -> 0 错误（50 states / 24 distinct） | `discord/bot/lib/feedback.mjs:457-476, 572, 788` | 在 `editChannel` 之前重新拉取最新 `applied_tags` 合并变更，并将 `next` 长度严格限制在 `<= 5` |
| BOT-05 | COUNTEREXAMPLE_FOUND（truncateReply PROVED；composeAuthorHistory COUNTEREXAMPLE；fixed PROVED） | Z3 (`verify_policy_and_entitlements.py`): `composeAuthorHistory` 4000 字差一过丢 -> `SAT`（`len1=1, len2=3998`，拼后 4000 字却因 `code_total=4001 > 4000` 丢弃首条）；`fixed` -> `UNSAT`。`truncateReply` 上界定理（`limit >= 1`）-> `UNSAT`（PROVED） | `discord/bot/lib/feedback.mjs:221-223`；`discord/bot/lib/model.mjs:149-157` | 将 `composeAuthorHistory` 的初始长度改为 `lines.reduce((s, l) => s + l.length, 0) + Math.max(0, lines.length - 1)`（且单条超 `totalChars` 时截断到 `totalChars`）；`truncateReply` 对所有 `limit >= 1` 已获严格证明 |

---

## 五、复现方式与产物清单

执行全套验证（TLC 临时状态目录统一写入 `/tmp/formal-tools/states/`，仓库内零残留）：

```bash
bash formal/run.sh
```

产物清单（共 19 个文件，全部位于 `formal/`）：
- TLA+ 模型与配置（15 个）：`formal/tla/{RelayBridgeStream,SessionStoreLifecycle,AccountAuthBilling,BridgeClientActor,DiscordBot}.{tla,_current.cfg,_fixed.cfg}`
- Z3 SMT 脚本（2 个）：`formal/z3/verify_framing_and_numbers.py`、`formal/z3/verify_policy_and_entitlements.py`
- 执行脚本与报告（2 个）：`formal/run.sh`、`formal/REPORT.md`
