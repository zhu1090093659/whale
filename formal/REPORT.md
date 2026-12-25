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

> **2026-12-25 增量更新（历史实测记录）**：上表记录的是既有 32 项历史源码审计不变量的基线。前次 worker 于 2026-12-25 在 Windows 工作树对新增自适应 P2P 选路不变量 `P2P-01 .. P2P-06`（6 条）运行 `bash formal/run.sh` 时，实测覆盖 **6 个 TLA+ 模块**（26/26 条 current 反例、6/6 个 fixed 穷尽证明）与 **3 个 Z3 脚本**（57/57 条检查，原有 41 + 新增 16），全量退出码 0，详见 §五。注意：这是**前次真实运行证据**的保留记录；其后因 Windows bash 弹窗问题与工具链不可用约束，**最近一轮仅做静态复核、未重新执行 TLC / Z3 / `formal/run.sh` 或结构门禁，不宣称本轮复跑通过**（见 §五开头「证据分层与本轮静态复核声明」）。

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

## 五、自适应 P2P 选路与升级（P2P-01 .. P2P-06，增量模型）

> 本节记录自适应 P2P 选路形式化模型与入口接入。契约定义见 `docs/transport-p2p-v1.md` §6、§8、§11。

> **证据分层与本轮静态复核声明（必读）**：
> - **前次真实运行证据（2026-12-25，保留不篡改）**：前次 worker 在 Windows 10 上用仓外工具（`C:/Users/buku/AppData/Local/Temp/whale-formal-tools/`）实际运行了 TLC 与 Z3 以及全量 `bash formal/run.sh`，得到 5.3–5.5 所列 rc、状态数与 `[PASS]` 计数。该证据属于历史运行快照，不作为后续未重跑轮次的实时通过证明。
> - **本轮静态复核（最近一轮，仅静态）**：因用户报告 Windows bash 弹窗且孤立进程已清理，明确禁止调用 `win_bash`/`pwsh` 或启动任何子进程，且当前环境 Go/Java/z3 不可用；本轮**未运行** `bash formal/run.sh`、TLC、Z3 脚本、`bash -n` 或 `scripts/check-structure.sh`，**不宣称本轮机检通过**。本轮仅用只读工具与纯文本检查完成：`.tla`/`.cfg`/`verify_peer_route_selection.py`/`run.sh`/本报告的一致性核对、动作 `UNCHANGED` 覆盖核对、6 条 current 反例轨迹逐步推演、fixed 模式不变量归纳条件人工核查，以及 Python/TLA 结构静态核对，未发现需要改动模型或脚本逻辑的问题；唯一修正为报告自身对历史实测与本轮静态复核的归属表述。

### 5.1 模型范围、抽象与假设

- **协议与边界**：业务承载仍是 Protocol v1 的 WebSocket（冻结路径 `/ios/v1` 不变），不引入 Tailscale/VPN/其他受限传输框架。模型只描述调度器选路与单活写者状态机，不打开真实 socket。
- **候选与能力状态**：稳定候选键为 `Routes = {"LAN", "TCP", "UDP", "Relay"}`，偏好 `Pref = [LAN|->4, TCP|->3, UDP|->2, Relay|->1]`（与线格式 `tier` 0..3 严格反向同构）。每候选四态：`absent`（未公告/不可达）、`idle`（当前目录代次已公告但直连探测未成功）、`ok`（当前代次直连探测已成功，或当前目录下 Relay 基础入口可用）、`stale`（`RefreshCatalog` 推进目录代次后旧验证作废）。只有 `ok` 候选可被 `Connect` / `SwitchTo` 选为新活动路径。
- **UDP 条件语义（能力诚实）**：模型允许 `status["UDP"] = "ok"` 仅表示「假如未来某版本真正具备并公告了 UDP/QUIC 能力且路径探测成功」这一通用策略性质；**当前契约与实现中 UDP/QUIC 承载未实现、候选集为空，本模型通过不证明 QUIC 已实现或可商用**。`UDPNotStarved` 精确定义为：在 `Connect` 选路点，当 UDP 已验证 `ok` 且 LAN 与 WAN TCP 均非 `ok` 时，不得选择 Relay（`~udpBypassed`）；它不赋予 UDP 高于 LAN/TCP 的优先级，也不证明网络层 QoS 防饥饿。
- **`DirectBeforeRelay` 精确定义**：`~badRelayChoice`，即每次 `Connect` 选定 Relay 时若已有直连候选为 `ok` 则置位违规监控量。直连仍为 `idle`（已公告未探测完）时不阻止先以 `status["Relay"] = "ok"` 的 Relay 保底建立会话；后续直连探测成功、冷却结束且无未核对写时，由 `SwitchTo` 主动升级离开 Relay。已停留在 Relay 上经历冷却/写阻塞属于防抖保持，不算「新选 Relay」。
- **代次与单活写者**：目录代次 `epoch`（有界 `1..MaxEpoch`，`MaxEpoch = 2`）推进时所有非 `absent` 候选转 `stale` 并取消在途探测；fixed 模式同时撤销旧 writer（`active' = "None"`、`writers' = {}`），需在新 `connGen` 上 `Connect` 重建。连接/写者代次 `connGen`（有界 `0..MaxConnGen`，`MaxConnGen = 4`）在每次建立或切换连接时严格加一；`SingleActiveWriter` 要求 `Cardinality(writers) <= 1` 且所有 writer 满足 `w.r = active /\ w.g = connGen`。
- **写操作与未知写不重放**：`BeginWrite(m)`（`m \in {1, 2}`）要求当前有唯一 writer、`pendingWrite = 0` 且 `sentCount[m] = 0`，发出后 `sentCount[m] = 1`、`pendingWrite = m`。`pendingWrite` 覆盖「在途未收到权威响应或尚未核对归档」状态，直到 `ReconcileWrite` 结算。fixed 模式：① 主动切换 `SwitchTo` 要求 `pendingWrite = 0`（写期间不主动切换）；② 真实断链 `LosePath` 属于被动故障清理（关闭 writer、断开 active），允许随后 `Connect` 到可用保底路径，但保留 `pendingWrite` 且没有任何动作重发同一 mutation（不依赖服务端幂等去重假设）。
- **`StableUpgrade` 与冷却防抖**：每次 `Connect`/`SwitchTo` 成功将 `cooldown` 置为 `CooldownPeriod = 2`，仅由 `TickCooldown` 递减；`SwitchTo` 在 fixed 模式额外要求 `UpgradeUnsafe(t)` 为假，即 `status[t] = "ok"`、`cooldown = 0`、`pendingWrite = 0`、且相对已健康 active 严格满足 `Pref[t] > Pref[active]`（Relay 不会成为主动升级目标；从不主动降级/回跳，回 Relay 仅能在断链后 `Connect` 兜底）。`StableUpgrade == ~badUpgrade /\ (active \in DirectRoutes => status[active] = "ok")`。
- **`current` 参考缺陷策略**：对应旧中继优先与未围栏切换缺陷——`Connect` 不要求最优 Ready 候选（可 Relay-first）；`SwitchTo` 不检查 `UpgradeUnsafe`（可在未探测成功、冷却未归零或存在未核对写时主动切换）且采用未关闭旧 writer 的重叠写法；`LosePath`/`RefreshCatalog` 不清理旧 active 与旧 writer（陈旧租约继续存活）；提供 `ReplayWrite` 盲目重发未核对写。所有 `Mode` 分支只用于 `current`/`fixed` 对照，与仓内既有模型风格一致。
- **有界性与活性声明**：只检查**安全不变量**（`Spec == Init /\ [][Next]_vars`，无 fairness / liveness 公式，含 Stutter）；不证明「直连探测最终必成功」「冷却后必然完成升级」或 NAT 打洞成功率。

### 5.2 前次实际运行环境与工具（2026-12-25 历史记录）

- 环境：Windows 10，精简 MSYS bash（`MSYS_NT-10.0-19045`，无 `cygpath`，有 `pwd -W`）。
- Java：Eclipse Temurin JDK `21.0.13.1+2`（官方 zip，SHA-256 校验通过）。
- TLC：`tla2tools.jar`（TLA+ GitHub `v1.8.0` release 资产，SHA-256 `9b36e67cd0e1200c7c9cb7cb33ee3b23ace9df55d15e90a9a939f04a5a771ea1` 校验通过），实际启动打印 `TLC2 Version 2026.12.24.201134 (rev: cc8aa01)`。
- Z3：Python `3.15.3` + `z3-solver` `5.5.0.0`（Z3 版本 `5.5.0`；官方 wheel SHA-256 `da263914d924fae7893d4c85a6fcecfe5fd114a6db44919d38ed7b7ff7efef5c` 校验通过后离线安装到仓外 venv）。
- Windows 兼容说明：`formal/run.sh` 新增 `win_path`（仅在 `MINGW*/MSYS*/CYGWIN*` 下用 `pwd -W` 把已存在的 cfg/metadir/tla 路径转为 Java/TLC 可识别的原生反斜杠路径；macOS 分支原样返回）。该改动同时用于复跑原有 5 个 TLA+ 模块并全部通过。

### 5.3 TLC 实测结果（`formal/run.sh` 入口，2026-12-25 历史记录）

以下为 2026-12-25 前次运行的记录（本轮仅静态核对下表 6 条反例动作链与模型守卫一致可达，未重新调用 TLC）：6 个 `current` 单项检查均以 rc=12 违反其目标不变量，`PeerRouteSelection_current.cfg`（`Inv_All`）以 rc=12 检出反例；`PeerRouteSelection_fixed.cfg`（`Inv_All`）穷尽检查 0 错误（rc=0）：

| 检查 ID | 不变量 | current 结果 | current 状态数 (generated / distinct) | 最短反例动作链（已核对日志） |
|---|---|---|---|---|
| P2P-01 | `DirectBeforeRelay` | 违反（rc=12，期望命中） | 107 / 57 | `Init -> StartProbe("LAN") -> ProbeSucceed("LAN") -> Connect("Relay")`（LAN 已 `ok` 仍选 Relay） |
| P2P-02 | `UDPNotStarved` | 违反（rc=12，期望命中） | 207 / 97 | `Init -> StartProbe("UDP") -> ProbeSucceed("UDP") -> Connect("Relay")`（UDP `ok`、LAN/TCP 非 `ok` 仍选 Relay） |
| P2P-03 | `SingleActiveWriter` | 违反（rc=12，期望命中） | 92 / 45 | `Init -> Connect("Relay") -> SwitchTo("LAN")`（旧 writer 未关，叠加 2 个 writer 且旧 `w.g != connGen`） |
| P2P-04 | `NoStaleCandidate` | 违反（rc=12，期望命中） | 90 / 43 | `Init -> Connect("Relay") -> LosePath("Relay")`（路径丢失后旧 active/writer 残留） |
| P2P-05 | `NoDuplicateMutation` | 违反（rc=12，期望命中） | 486 / 202 | `Init -> Connect("Relay") -> BeginWrite(1) -> ReplayWrite`（`sentCount[1]` 由 1 变 2） |
| P2P-06 | `StableUpgrade` | 违反（rc=12，期望命中） | 92 / 45 | `Init -> Connect("Relay") -> SwitchTo("LAN")`（`cooldown=2` 且 LAN 为 `idle` 未探测成功仍切换） |
| FIXED | `Inv_All`（6 条合取） | **证明通过（rc=0，0 错误）** | **781351 / 88380**（队列剩余 0，深度 28） | 穷尽固定策略全部可达状态；同参数直接运行日志 `Finished in 03s`，指纹碰撞估计 optimistic `3.3E-9` |

注：`run_tlc_module_cfgs` 同时运行了 `_current.cfg`（确认 rc=12）与 `_fixed.cfg`（确认 rc=0 且输出 `Model checking completed. No error has been found.`）。

### 5.4 Z3 SMT 实测结果（`verify_peer_route_selection.py`，2026-12-25 历史记录）

以下为 2026-12-25 前次运行记录（本轮静态清点脚本确有 16 处无循环 `check(...)` 调用且 `expect` 推导自洽，未重新求解）：脚本共 **16 条**求解检查，前次全部 `[PASS]` 且退出码 0（输出 `OK: all 16 peer-route Z3 checks matched expected SAT/UNSAT outcomes.`）：
- `DirectBeforeRelay` / `UDPNotStarved`（4 条）：fixed 最优 Ready 选择在任一已验证直连存在时选 Relay 为 UNSAT；UDP `ok` 且 LAN/TCP 非 `ok` 时选 Relay 为 UNSAT；current Relay-first 对应反例均为 SAT（附 witness）。
- `StableUpgrade` / `NoStaleCandidate` 升级守卫（8 条）：未探测成功、冷却未归零、存在未核对写、非严格偏好提升、目标 stale 与 fixed 升级守卫合取均为 UNSAT；current 无守卫切换在 `write_pending=True, cooldown=2, probe_ok=False` 下为 SAT（witness `target=3, active=1`）；并做两条非空性正向检查（Relay→UDP 与 Relay→LAN 安全升级守卫可满足，均为 SAT）。
- `SingleActiveWriter` 切换围栏与 `NoDuplicateMutation`（4 条）：fixed handoff（`close_old` 在前、`new_gen = old_gen + 1`）下 `open_after > 1` 为 UNSAT；current overlap 为 SAT（witness `old_gen=1, new_gen=2, close_old=False`）。fixed 派发守卫保持 `sentCount <= 1` 为 UNSAT（0/1 归纳起点）；current 未核对重发得到 `sends=2` 为 SAT。

### 5.5 前次全量复跑汇总（含既有 5 个 TLA+ 模块与 2 个既有 Z3 脚本，2026-12-25 历史记录）

- 前次 `bash formal/run.sh` 实际退出码：**0**（**非本轮复跑结果**）。
- 前次输出计数：`[PASS]` **89** 行、`[FAIL]` **0** 行；`SUMMARY: ALL CHECKS PASSED (26 TLA+ current counterexamples + 6 TLA+ fixed exhaustive proofs + 57 Z3 SMT checks)`。本轮静态核对 `run.sh` 有 26 处 `run_tlc_current`（对应 26 行 TLA `[PASS]`）与 6 处 `run_tlc_module_cfgs`（对应 6 行 fixed `[PASS]`），三个 Z3 脚本静态调用数分别为 21、20、16（合计 57 行 Z3 `[PASS]`），与汇总数字 89 行自洽。
- 即：该次历史运行中 TLC 共 6 个模块、26/26 条 current 单项反例全部命中、6/6 个 fixed 模块穷尽证明 0 错误；Z3 共 3 个脚本、57/57 条求解检查（原有 41 + 新增 16）全部符合预期。**最近一轮未重跑，不能据此宣称当前工作树刚刚通过机检。**

### 5.6 形式化未覆盖 / 未验收边界

1. **UDP/QUIC 与 NAT 打洞未实现**：模型中的 UDP `ok` 只是前向兼容策略抽象；真实 QUIC 数据面、UDP/TCP NAT 打洞（simultaneous open、STUN/TURN 等）、CGNAT/对称 NAT 穿透、真实路由切换均未由本模型证明，当前也不得据契约声明已支持。
2. **仓外宿主桥 `dsh-remote-bridge` 未验收**：参考桥位于 `dsh-web` 仓（`packages/dsh-remote-bridge`），不在本仓与本任务验证范围内；宿主是否真实提供直连监听、`hello.r.transport`、签名候选包和外部 Rendezvous 部署均需跨仓集成证据。
3. **双端客户端/服务端实现接线与互操作**：本任务只交付形式化模型与脚本接入；iOS / Android / 本仓 Go 服务中的候选验签、能力交集过滤、`networkGeneration` 隔离、迟到的旧 `connectionGeneration` 回调丢弃（模型未单独建 `networkGeneration` 变量与迟到回调队列，仅以 writer `g` 与 `connGen` 表达连接代次围栏）、实际 WebSocket `/ios/v1` 直连切片互操作，须由对应代码与集成测试证明，不在本模型证明内。
4. **机检复跑与真机构建边界**：2026-12-25 前次运行覆盖 TLC 与 Z3（未将 `scripts/check-structure.sh` 结构门禁结果列入本报告证明范围）；最近一轮因 bash 弹窗禁令与工具链不可用**仅做静态复核，未运行 TLC、Z3、`formal/run.sh` 或 `scripts/check-structure.sh`**。**未在 Windows 上执行或证明** iOS Xcode 构建/签名/物理 iPhone 17 真机 Wi-Fi↔蜂窝切换验收，也未证明 Android 真机端到端迁移。真实公网 IPv6/IPv4 切换、锁屏窗口、局域网权限弹窗与生产 Relay 并发切换表现均未验收。

---

## 六、复现方式与产物清单

执行全套验证（默认工具路径为 macOS 既有约定；`STATES_ROOT` 可指向仓外目录，TLC 临时状态不写仓库）：

```bash
bash formal/run.sh
```

前次于 2026-12-25 在 Windows 上的实际复跑命令（历史记录，本轮未执行；新机器需先将 `JAVA` / `TLA_JAR` / `PYTHON` / `STATES_ROOT` 指向本机对应可用路径，且 `STATES_ROOT` 应指向新的仓外临时目录）：

```bash
cd "C:/Users/buku/Documents/deepseek-harness/whale/.agents/worktrees/dsh-76fd2217-7ff7"
T="C:/Users/buku/AppData/Local/Temp/whale-formal-tools"
export JAVA="$T/jdk21/jdk-21.0.13.1+2/bin/java.exe"
export TLA_JAR="/c/Users/buku/AppData/Local/Temp/whale-formal-tools/tla2tools.jar"
export PYTHON="$T/venv/Scripts/python.exe"
export STATES_ROOT="/c/Users/buku/AppData/Local/Temp/whale-formal-tools/states-full-2"
mkdir -p "$STATES_ROOT"
bash formal/run.sh
```

产物清单（`formal/` 下共 **23** 个文件）：
- TLA+ 模型与配置（18 个）：`formal/tla/{RelayBridgeStream,SessionStoreLifecycle,AccountAuthBilling,BridgeClientActor,DiscordBot,PeerRouteSelection}.{tla,_current.cfg,_fixed.cfg}`
- Z3 SMT 脚本（3 个）：`formal/z3/verify_framing_and_numbers.py`、`formal/z3/verify_policy_and_entitlements.py`、`formal/z3/verify_peer_route_selection.py`
- 执行脚本与报告（2 个）：`formal/run.sh`、`formal/REPORT.md`
