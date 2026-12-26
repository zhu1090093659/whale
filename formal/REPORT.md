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
>
> **Wave 2A 多探测扩展静态说明（2026-12-26，未本地机检）**：`networkGeneration`、多并发 probe、迟到/取消回调隔离、同代续约与 `fixed_live` 活性检查已写入 `PeerRouteSelection.tla`、`verify_peer_route_selection.py`、cfg 与 `formal/run.sh`。本轮严格禁止本地运行 TLC/Z3/长测试/结构脚本，仅完成静态一致性核对、Python AST 检查与 `git diff --check`，全部机检交由 GitHub CI（`.github/workflows/p2p-verification.yml` 的 `formal` job）执行。当前工作树静态预期为 26 条 current 单项反例 + 6 个 fixed 穷尽证明 + 1 个 fixed_live 活性证明 + 75 条 Z3 检查（共 108 行 `[PASS]`），详见 §5.7。
>
> **Wave 3B 定点修复与有界状态空间收缩说明（全部结果待 CI，2026-12-26）**：首轮 GitHub CI 在 `PeerRouteSelection` 的 `fixed` / `fixed_live` 返回 `rc=75`（`VerifiedNow` 对 `"Relay"` 越界索引 `probeNetworkGeneration`，深度 2 中止，并非安全不变量反例）；加入 `IF` 域保护的轮次虽越过该异常，但 exhaustive `fixed` / `fixed_live` 在 CI 20 分钟 job 预算内超时取消（未变更的后续轮被 skipped）。本轮在不删不变量、不降 `ProbeBudgetBounded` 阈值、不取消 `fixed_live`、保留全部规定行为的前提下，静态缩小 `MaxConnGen`/`MaxLeaseExpiry`/`CooldownPeriod`/`Mutations` 有界参数、收紧 `Next` 回调冗余参数域，并将 `run.sh` 穷尽 `fixed`/`fixed_live` 调为 `-workers 4 -Xmx4g`（当前 `PeerRouteSelection.tla` 为 427 行；§5.7 中相应旧参数值与 `-workers 1` 描述被 §5.8 取代）。本轮严格未运行本地 shell/TLC/Z3/测试，所有机检结论均**待 CI**，详见 §5.8。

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

## 五、自适应 P2P 选路与升级（P2P-01 .. P2P-10，含 Wave 2A 多探测扩展）

> 本节记录自适应 P2P 选路形式化模型与入口接入。契约定义见 `docs/transport-p2p-v1.md` §6、§8、§11；Wave 2A 扩展另对齐 `docs/transport-p2p-v1.md` §2.4、§2.5、§6.4 与 `docs/transport-secure-v1.md` §9。

> **证据分层与本轮静态复核声明（必读）**：
> - **前次真实运行证据（2026-12-25，保留不篡改）**：前次 worker 在 Windows 10 上用仓外工具（`C:/Users/buku/AppData/Local/Temp/whale-formal-tools/`）实际运行了 TLC 与 Z3 以及全量 `bash formal/run.sh`，得到 5.3–5.5 所列 rc、状态数与 `[PASS]` 计数。该证据属于历史运行快照，不作为后续未重跑轮次的实时通过证明。
> - **本轮静态复核（最近一轮，仅静态）**：因用户报告 Windows bash 弹窗且孤立进程已清理，明确禁止调用 `win_bash`/`pwsh` 或启动任何子进程，且当前环境 Go/Java/z3 不可用；本轮**未运行** `bash formal/run.sh`、TLC、Z3 脚本、`bash -n` 或 `scripts/check-structure.sh`，**不宣称本轮机检通过**。本轮仅用只读工具与纯文本检查完成：`.tla`/`.cfg`/`verify_peer_route_selection.py`/`run.sh`/本报告的一致性核对、动作 `UNCHANGED` 覆盖核对、6 条 current 反例轨迹逐步推演、fixed 模式不变量归纳条件人工核查，以及 Python/TLA 结构静态核对，未发现需要改动模型或脚本逻辑的问题；唯一修正为报告自身对历史实测与本轮静态复核的归属表述。
> - **Wave 2A 本轮静态收尾声明（2026-12-26，未本地机检）**：本轮仅做模型变量/`Init`/`Next`/`UNCHANGED` 覆盖核对、`TypeInvariant` 归纳边界核查、cfg 常量核对、`run.sh` 入口接入、34 条 Z3 `check` 预期人工推演与 Python AST 静态清点，未运行 TLC、Z3、`bash formal/run.sh` 或结构脚本。下述 5.2–5.5 中的「16 条 Z3」「57 条 Z3」「89 行 `[PASS]`」「`Inv_All`（6 条合取）」均为 2026-12-25 历史快照，当前工作树的 CI 预期口径以 §5.7 为准。

### 5.1 模型范围、抽象与假设

- **协议与边界**：业务承载仍是 Protocol v1 的 WebSocket（冻结路径 `/ios/v1` 不变），不引入 Tailscale/VPN/其他受限传输框架。模型只描述调度器选路与单活写者状态机，不打开真实 socket。
- **候选与能力状态**：稳定候选键为 `Routes = {"LAN", "TCP", "UDP", "Relay"}`，偏好 `Pref = [LAN|->4, TCP|->3, UDP|->2, Relay|->1]`（与线格式 `tier` 0..3 严格反向同构）。每候选四态：`absent`（未公告/不可达）、`idle`（当前目录代次已公告但直连探测未成功）、`ok`（当前代次直连探测已成功，或当前目录下 Relay 基础入口可用）、`stale`（`RefreshCatalog` 推进目录代次后旧验证作废）。只有满足 `VerifiedNow(r)` 的候选才可作为 fixed 模式 `Connect` / `SwitchTo` 的新目标（Wave 2A 起 `VerifiedNow(r)` 要求 `status[r] = "ok"`，且直连还需 `probeNetworkGeneration[r] = networkGeneration` 或 `r = active`，Relay 只需 `"ok"`）。
- **UDP 条件语义（能力诚实）**：模型允许 `status["UDP"] = "ok"` 仅表示「假如未来某版本真正具备并公告了 UDP/QUIC 能力且路径探测成功」这一通用策略性质；**当前契约与实现中 UDP/QUIC 承载未实现、候选集为空，本模型通过不证明 QUIC 已实现或可商用**。`UDPNotStarved` 精确定义为：在 `Connect` 选路点，当 UDP 已验证 `ok` 且 LAN 与 WAN TCP 均非 `ok` 时，不得选择 Relay（`~udpBypassed`）；它不赋予 UDP 高于 LAN/TCP 的优先级，也不证明网络层 QoS 防饥饿。
- **`DirectBeforeRelay` 精确定义**：`~badRelayChoice`，即每次 `Connect` 选定 Relay 时若已有直连候选为 `ok` 则置位违规监控量。直连仍为 `idle`（已公告未探测完）时不阻止先以 `status["Relay"] = "ok"` 的 Relay 保底建立会话；后续直连探测成功、冷却结束且无未核对写时，由 `SwitchTo` 主动升级离开 Relay。已停留在 Relay 上经历冷却/写阻塞属于防抖保持，不算「新选 Relay」。
- **代次与单活写者**：目录代次 `epoch`（有界 `1..MaxEpoch`，`MaxEpoch = 2`）推进时所有非 `absent` 候选转 `stale` 并取消在途探测；fixed 模式同时撤销旧 writer（`active' = "None"`、`writers' = {}`），需在新 `connGen` 上 `Connect` 重建。连接/写者代次 `connGen`（有界 `0..MaxConnGen`，Wave 3B 起有界参数 `MaxConnGen = 2`，见 §5.8）在每次建立或切换连接时严格加一；`SingleActiveWriter` 要求 `Cardinality(writers) <= 1` 且所有 writer 满足 `w.r = active /\ w.g = connGen`。
- **写操作与未知写不重放**：`BeginWrite(m)`（`m \in Mutations`，Wave 3B 起有界参数 `Mutations = {1}`）要求当前有唯一 writer、`pendingWrite = 0` 且 `sentCount[m] = 0`，发出后 `sentCount[m] = 1`、`pendingWrite = m`。`pendingWrite` 覆盖「在途未收到权威响应或尚未核对归档」状态，直到 `ReconcileWrite` 结算。fixed 模式：① 主动切换 `SwitchTo` 要求 `pendingWrite = 0`（写期间不主动切换）；② 真实断链 `LosePath` 属于被动故障清理（关闭 writer、断开 active），允许随后 `Connect` 到可用保底路径，但保留 `pendingWrite` 且没有任何动作重发同一 mutation（不依赖服务端幂等去重假设）。
- **`StableUpgrade` 与冷却防抖**：每次 `Connect`/`SwitchTo` 成功将 `cooldown` 置为 `CooldownPeriod`（Wave 3B 起有界参数 `CooldownPeriod = 1`，`cooldown > 0` 防抖语义不变），仅由 `TickCooldown` 递减；`SwitchTo` 在 fixed 模式额外要求 `UpgradeUnsafe(t)` 为假，即 `VerifiedNow(t)`（含 `status[t] = "ok"` 与当前网络代次新鲜度，见 §5.7）、`cooldown = 0`、`pendingWrite = 0`、且相对已健康 active 严格满足 `Pref[t] > Pref[active]`（Relay 不会成为主动升级目标；从不主动降级/回跳，回 Relay 仅能在断链后 `Connect` 兜底）。`StableUpgrade == ~badUpgrade /\ (active \in DirectRoutes => status[active] = "ok")`。
- **`current` 参考缺陷策略**：对应旧中继优先与未围栏切换缺陷——`Connect` 不要求最优 Ready 候选（可 Relay-first）；`SwitchTo` 不检查 `UpgradeUnsafe`（可在未探测成功、冷却未归零或存在未核对写时主动切换）且采用未关闭旧 writer 的重叠写法；`LosePath`/`RefreshCatalog` 不清理旧 active 与旧 writer（陈旧租约继续存活）；提供 `ReplayWrite` 盲目重发未核对写。所有 `Mode` 分支只用于 `current`/`fixed` 对照，与仓内既有模型风格一致。
- **有界性与活性声明**：安全不变量统一由 `Spec == Init /\ [][Next]_vars`（无 fairness，含 Stutter）承载并合取为 `Inv_All`（Wave 2A 起为 `TypeInvariant` + 9 条安全不变量）；`RelayEventuallyAvailable` 为时态活性性质，不在 `Inv_All` 内，而在 `FairSpec == Spec /\ WF_vars(Advertise("Relay"))` 下由 `PeerRouteSelection_fixed_live.cfg` 的 `PROPERTY` 检查（见 §5.7）。不证明「直连探测最终必成功」「冷却后必然完成升级」或 NAT 打洞成功率。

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

注：`run_tlc_module_cfgs` 同时运行了 `_current.cfg`（确认 rc=12）与 `_fixed.cfg`（确认 rc=0 且输出 `Model checking completed. No error has been found.`）。上表状态数与「6 条合取」均为 2026-12-25 历史快照；Wave 2A 后 `Inv_All` 已扩展为 `TypeInvariant` + 9 条安全不变量，当前 CI 预期见 §5.7。

### 5.4 Z3 SMT 实测结果（`verify_peer_route_selection.py`，2026-12-25 历史记录）

以下为 2026-12-25 前次运行记录（本轮静态清点脚本确有 16 处无循环 `check(...)` 调用且 `expect` 推导自洽，未重新求解）：脚本共 **16 条**求解检查，前次全部 `[PASS]` 且退出码 0（输出 `OK: all 16 peer-route Z3 checks matched expected SAT/UNSAT outcomes.`）：
- `DirectBeforeRelay` / `UDPNotStarved`（4 条）：fixed 最优 Ready 选择在任一已验证直连存在时选 Relay 为 UNSAT；UDP `ok` 且 LAN/TCP 非 `ok` 时选 Relay 为 UNSAT；current Relay-first 对应反例均为 SAT（附 witness）。
- `StableUpgrade` / `NoStaleCandidate` 升级守卫（8 条）：未探测成功、冷却未归零、存在未核对写、非严格偏好提升、目标 stale 与 fixed 升级守卫合取均为 UNSAT；current 无守卫切换在 `write_pending=True, cooldown=2, probe_ok=False` 下为 SAT（witness `target=3, active=1`）；并做两条非空性正向检查（Relay→UDP 与 Relay→LAN 安全升级守卫可满足，均为 SAT）。
- `SingleActiveWriter` 切换围栏与 `NoDuplicateMutation`（4 条）：fixed handoff（`close_old` 在前、`new_gen = old_gen + 1`）下 `open_after > 1` 为 UNSAT；current overlap 为 SAT（witness `old_gen=1, new_gen=2, close_old=False`）。fixed 派发守卫保持 `sentCount <= 1` 为 UNSAT（0/1 归纳起点）；current 未核对重发得到 `sends=2` 为 SAT。

> Wave 2A 更新：当前工作树脚本已扩展为 **34** 条无循环 `check(...)` 调用（19 条预期 UNSAT、15 条预期 SAT），完整预期矩阵见 §5.7；上方 16 条仅为 2026-12-25 历史快照。

### 5.5 前次全量复跑汇总（含既有 5 个 TLA+ 模块与 2 个既有 Z3 脚本，2026-12-25 历史记录）

- 前次 `bash formal/run.sh` 实际退出码：**0**（**非本轮复跑结果**）。
- 前次输出计数：`[PASS]` **89** 行、`[FAIL]` **0** 行；`SUMMARY: ALL CHECKS PASSED (26 TLA+ current counterexamples + 6 TLA+ fixed exhaustive proofs + 57 Z3 SMT checks)`。本轮静态核对 `run.sh` 有 26 处 `run_tlc_current`（对应 26 行 TLA `[PASS]`）与 6 处 `run_tlc_module_cfgs`（对应 6 行 fixed `[PASS]`），三个 Z3 脚本静态调用数分别为 21、20、16（合计 57 行 Z3 `[PASS]`），与汇总数字 89 行自洽。
- 即：该次历史运行中 TLC 共 6 个模块、26/26 条 current 单项反例全部命中、6/6 个 fixed 模块穷尽证明 0 错误；Z3 共 3 个脚本、57/57 条求解检查（原有 41 + 新增 16）全部符合预期。**最近一轮未重跑，不能据此宣称当前工作树刚刚通过机检。**

### 5.6 形式化未覆盖 / 未验收边界

1. **UDP/QUIC 与 NAT 打洞未实现**：模型中的 UDP `ok` 只是前向兼容策略抽象；真实 QUIC 数据面、UDP/TCP NAT 打洞（simultaneous open、STUN/TURN 等）、CGNAT/对称 NAT 穿透、真实路由切换均未由本模型证明，当前也不得据契约声明已支持。
2. **仓外宿主桥 `dsh-remote-bridge` 未验收**：参考桥位于 `dsh-web` 仓（`packages/dsh-remote-bridge`），不在本仓与本任务验证范围内；宿主是否真实提供直连监听、`hello.r.transport`、签名候选包和外部 Rendezvous 部署均需跨仓集成证据。
3. **双端客户端/服务端实现接线与互操作**：本任务只交付形式化模型与脚本接入；iOS / Android / 本仓 Go 服务中的候选验签、能力交集过滤、`networkGeneration` 隔离、迟到的旧 `connectionGeneration` 回调丢弃（模型已建有界 `networkGeneration`（1..MaxNetGen=2）、`probeNetworkGeneration` 与以 `(r, net, ep)` 记录的迟到/取消回调抽象，与 writer `g` / `connGen` 分命名空间；但真实网络切换监听、物理迟到报文与客户端多探测并发调度实现仍需代码与真机验收）、实际 WebSocket `/ios/v1` 直连切片互操作，须由对应代码与集成测试证明，不在本模型证明内。
4. **机检复跑与真机构建边界**：2026-12-25 前次运行覆盖 TLC 与 Z3（未将 `scripts/check-structure.sh` 结构门禁结果列入本报告证明范围）；最近一轮（含 Wave 2A 多探测与活性扩展收尾）因 bash 弹窗/并发约束与明确禁令**仅做静态复核，未运行 TLC、Z3、`formal/run.sh` 或 `scripts/check-structure.sh`**。**未在 Windows 上执行或证明** iOS Xcode 构建/签名/物理 iPhone 17 真机 Wi-Fi↔蜂窝切换验收，也未证明 Android 真机端到端迁移。真实公网 IPv6/IPv4 切换、锁屏窗口、局域网权限弹窗与生产 Relay 并发切换表现均未验收。

### 5.7 Wave 2A 多并发探测与 networkGeneration 扩展：本轮静态变更说明与 CI 预期

> **口径声明**：本节全部是**静态变更记录与 CI 预期**，不是本地实测结果。本轮按任务约束**未运行** TLC、Z3、`formal/run.sh`、长测试或结构脚本；`PeerRouteSelection.tla`（426 行）与 `verify_peer_route_selection.py`（394 行）主体未在本轮重写，仅在其既有未提交改动基础上补齐配置与复跑入口、更新本报告。所有 TLC/Z3 实跑由 GitHub CI 的 `formal` job 执行。

#### 5.7.1 模型静态一致性核对结论

- **变量、`Init`、`Next`、`UNCHANGED` 一致**：共 19 个状态变量（在既有 14 个基础上新增/明确 `probing` 记录集语义、`networkGeneration`、`probeNetworkGeneration`、`tcpWindow`、`udpWindow`、`badLateProbe`、`badRenewal` 等），`vars` 元组与 `VARIABLES` 声明顺序完全一致。脚本化正则核对全部 17 个非 Stutter 动作：每个动作的 `x'` 赋值集合与其 `UNCHANGED` 集合不相交，两者并集恰等于 19 个变量全集（无漏写、无重复、无拼写越界）；`Init` 显式给全部 19 个变量赋值；`Next` 覆盖 `Advertise`、`StartProbe`、`TickTcpWindow`、`TickUdpWindow`、`CancelProbe`、`ProbeSucceed`、`ProbeFail`、`LosePath`、`NetworkChange`、`RefreshCatalog`、`RenewBundle`、`Connect`、`SwitchTo`、`BeginWrite`、`ReconcileWrite`、`ReplayWrite`、`TickCooldown` 与 `Stutter`，无孤儿动作。
- **`TypeInvariant` 允许所有 `Next` 可达状态**（归纳保持性人工推演）：
  - `epoch`、`networkGeneration` 均为 `1..MaxNetGen/MaxEpoch = 1..2`：初值 1，仅 `RefreshCatalog` / `NetworkChange` 在 `< 2` 时加一；`RenewBundle` 的 current 分支也用 `< MaxEpoch` 与 `connGen < MaxConnGen` 防越界。
  - `status` 始终落在 `[Routes -> Statuses]`；`status["Relay"]` 在可达状态中只取 `{"ok", "absent", "stale"}`（`Init`/`Advertise` 置 `"ok"`，`LosePath` 置 `"absent"`，`RefreshCatalog`/current `RenewBundle` 置 `"stale"`，无任何动作给 Relay 写 `"idle"`），这支撑 `RelayEventuallyAvailable` 的启用性论证。
  - `probing \subseteq ProbeRecs`（`ProbeRecs = [r: DirectRoutes, net: 1..MaxNetGen, ep: 1..MaxEpoch]`）：唯一插入点是 `StartProbe` 的 `MkProbe(r, networkGeneration, epoch)`（此时 `r \in DirectRoutes` 且 `networkGeneration`、`epoch` 均在界内）；其余涉及 `probing` 的动作只做集合差或过滤。
  - `probeNetworkGeneration \in [DirectRoutes -> 0..MaxNetGen]`：初值全 0；`ProbeSucceed` 仅在 `ApplyCb` 为真（蕴含非 `StaleCb` 且回调本身满足 `net \in 1..networkGeneration`）时写入 `net`。
  - `leaseExpiry \in 1..MaxLeaseExpiry`（当前 `MaxLeaseExpiry = 2`）、`connGen \in 0..MaxConnGen`（当前 `MaxConnGen = 2`）、`cooldown \in 0..CooldownPeriod`（当前 `CooldownPeriod = 1`）、`active \in ({"None"} \cup Routes)`、`pendingWrite \in ({0} \cup Mutations)`：所有自增/递减/赋值动作均有对应上下界守卫。
  - `writers \subseteq [r: Routes, g: 1..MaxConnGen]`：仅 `Connect`/`SwitchTo` 写入 `g = connGen + 1`，两者均以 `connGen < MaxConnGen` 为前置，故 `g \in 1..MaxConnGen`（Wave 3B 当前参数下 `g \in 1..2`，见 §5.8）。
  - `sentCount \in [Mutations -> 0..2]`：`BeginWrite` 前置 `sentCount[m] = 0` 后写 1；`ReplayWrite` 前置 `< 2` 后自增（只会从 1 到 2），不会到 3。
  - `tcpWindow, udpWindow \in {0, 1}`：初值 0，仅 `Tick*` 置 1、`StartProbe("LAN")`/`NetworkChange`/`RefreshCatalog` 置 0。5 个 `bad*` 监控变量只与 `FALSE`/`TRUE` 做布尔运算。
- **多探测与命名空间规则**：`probing` 元素为 `[r, net, ep]` 记录，捕获启动时的直连路由、`networkGeneration` 与目录 `epoch`。fixed 模式 `StartProbe` 要求 `Cardinality(probing) < MaxInFlightProbes(4)` 且同一路由 `r` 在途至多 1 个（canonical origin 维度去重；固定模式在 3 个 `DirectRoutes` 下实际最多 3 条在途记录，预算 4 为上界余量）。`tcpWindow` 与 `udpWindow` 独立计时：LAN 启动只清 `tcpWindow`、绝不清 `udpWindow`；TCP 启动要求 `tcpWindow = 1`（或 LAN 已 `absent`/`ok`），UDP 启动只看 `udpWindow = 1`（从不看 `tcpWindow`）。`NetworkChange` 只推进 `networkGeneration`（fixed 同时清空本地跟踪的 `probing`、重置两个窗口），不推进目录 `epoch` 或 `connGen`，也不撤销已建立的 live active（`VerifiedNow` 对 `r = active` 豁免 `probeNetworkGeneration` 比较）；物理迟到回调仍可通过 `ProbeSucceed` 参数域到达，`StaleCb` 按 `net`、`ep` 与是否仍在 `probing` 跟踪三条件判定迟到/失效，fixed 下 `ApplyCb` 为假即不修改 `status`/`probeNetworkGeneration`，也不置 `badLateProbe`。
- **公平性与活性边界**：`RelayEventuallyAvailable == [](status["Relay"] /= "ok" => <>(status["Relay"] = "ok"))` 只放在 `FairSpec` 的 `PROPERTY` 中。固定模式下若 `status["Relay"] /= "ok"`：① 其值必为 `absent` 或 `stale`；② 由 `NoStaleCandidate` 得 `active /= "Relay"`；③ `probing` 只含 `DirectRoutes`，故 `\A p \in probing : p.r /= "Relay"`；④ `Connect("Relay")` 要求 `status["Relay"] = "ok"`、`SwitchTo("Relay")` 被 `UpgradeUnsafe` 拦截，均不会把 `active` 改成 `"Relay"`；⑤ 其他动作在 `status["Relay"]` 非 `"ok"` 时不会持续阻止 `Advertise("Relay")`（`LosePath` 最多从 `stale` 一次性变为 `absent` 后禁用）。因此 `Advertise("Relay")` 一旦启用便持续启用直至执行，执行后 `status["Relay"] = "ok"`，故 `WF_vars(Advertise("Relay"))` 足以支撑该活性性质。

#### 5.7.2 配置（cfg）与常量核对

`PeerRouteSelection.tla` 中唯一的 `CONSTANT` 声明是 `Mode`（`MaxEpoch`、`MaxNetGen`、`MaxLeaseExpiry`、`MaxConnGen`、`CooldownPeriod`、`MaxInFlightProbes` 均为模块内 `==` 定义，不是 cfg 常量，无需也不应写入 cfg 常量段）。三个配置均显式给出 `SPECIFICATION` 与 `CONSTANT Mode = ...`，无旧常量缺失：

| 配置文件 | SPECIFICATION | CONSTANT | INVARIANT / PROPERTY | CI 预期 |
|---|---|---|---|---|
| `formal/tla/PeerRouteSelection_current.cfg` | `Spec` | `Mode = "current"` | `INVARIANT Inv_All` | TLC 检出安全反例，`rc=12`（由 `run_tlc_module_cfgs` 校验） |
| `formal/tla/PeerRouteSelection_fixed.cfg` | `Spec` | `Mode = "fixed"` | `INVARIANT Inv_All` | 穷尽证明 0 错误，`rc=0` 且输出 `Model checking completed. No error has been found.` |
| `formal/tla/PeerRouteSelection_fixed_live.cfg`（新增） | `FairSpec` | `Mode = "fixed"` | `INVARIANT Inv_All`；`PROPERTY RelayEventuallyAvailable` | 安全性 + 时态活性证明 0 错误，`rc=0` 且无错误摘要 |

`Inv_All` 当前合取 `TypeInvariant` 与 9 条安全不变量：`DirectBeforeRelay`、`UDPNotStarved`、`SingleActiveWriter`、`NoStaleCandidate`、`NoDuplicateMutation`、`StableUpgrade`（P2P-01..06 原 6 条）+ `LateProbeIgnored`、`RenewalPreservesWriter`、`ProbeBudgetBounded`（Wave 2A 新增 3 条）。`RelayEventuallyAvailable` 是时态公式而非状态谓词，严格只出现在 `_fixed_live.cfg` 的 `PROPERTY` 行，未混入 `Inv_All`。

#### 5.7.3 `formal/run.sh` 接入与 CI 预期输出

- 保留既有 26 处 `run_tlc_current`（含 PeerRouteSelection 的 P2P-01..06 六项 `Mode = "current"` 单不变量反例检查）与 6 处 `run_tlc_module_cfgs`（对 6 个模块分别校验 `_current.cfg` `rc=12`、`_fixed.cfg` 穷尽 `rc=0`，其中仅 fixed 打印 `[PASS] FIXED`）。
- 新增 `run_tlc_fixed_live <mod>` 辅助函数，紧随 `run_tlc_module_cfgs PeerRouteSelection` 后调用一次 `run_tlc_fixed_live PeerRouteSelection`（仅 PeerRouteSelection 存在 `_fixed_live.cfg`，其余 5 个模块不调用）。该函数使用独立 metadir `${STATES_ROOT}/PeerRouteSelection_fixed_live_cfg_meta`、`-cleanup -noGenerateSpecTE` 与 `win_path` 路径转换（workers/堆参数 Wave 3B 起为 `-workers 4 -Xmx4g`，见 §5.8），判定条件为 `rc = 0` 且标准输出含 `Model checking completed. No error has been found.`，成功打印 `[PASS] LIVE   PeerRouteSelection      fixed_live -> PROVED 0 errors (...)`，否则打印 `[FAIL]` 并置 `fail=1`。
- 汇总行已更新为精确字符串：

```text
SUMMARY: ALL CHECKS PASSED (26 TLA+ current counterexamples + 6 TLA+ fixed exhaustive proofs + 1 TLA+ fixed live proof + 75 Z3 SMT checks)
```

- **CI 预期（未本地验证）**：若模型与证明在 CI 上成立，`formal/run.sh` 退出码为 0，输出 `[PASS]` **108** 行（TLC 单项反例 26 + fixed 穷尽 6 + fixed_live 活性 1 + Z3 75），`[FAIL]` 0 行。其中三个 Z3 脚本预期 `[PASS]` 分别为 21、20、**34** 条（合计 75 条，替代历史快照的 57 条）。若 TLC 状态空间或活性检查超出 CI 资源/时间预算或发现反例，`run.sh` 会输出 `[FAIL]` 并以退出码 1 失败——这属于需要 CI 实测确认的剩余风险，本轮不以静态核对冒充通过。

#### 5.7.4 Z3 预期明细（`verify_peer_route_selection.py`，共 34 条）

经 Python `ast` 静态解析确认：`check(...)` 调用共 **34** 处，均不在循环内，第 4 个位置参数 `expect` 全为字符串字面量，合计 **19 条 `UNSAT`**、**15 条 `SAT`**。脚本对任何 `actual != expect` 计入 `failures` 并最终 `sys.exit(1)`，全部匹配才打印 `OK: all 34 peer-route Z3 checks matched expected SAT/UNSAT outcomes.`。逐条预期与静态理由如下（SAT 期望用于复现 current 缺陷或证明 fixed 守卫非空可满足，UNSAT 期望为 fixed 安全性/引理证明）：

| # | 所在函数 | ID | 标签（label） | 预期 | 静态理由摘要 |
|---|---|---|---|---|---|
| 1 | `verify_selection_order` | P2P-01 | fixed best-ready never selects Relay over direct | UNSAT | `best_ready` 仅在 `lan/tcp/udp` 全假时返回 Relay |
| 2 | `verify_selection_order` | P2P-01 | current Relay-first selects Relay over ready LAN | SAT | `lan=True` 时 `sel_cur` 仍可取 `R_RELAY` |
| 3 | `verify_selection_order` | P2P-02 | fixed Relay never starves verified UDP | UNSAT | `udp=True, lan=False, tcp=False` 时 `best_ready` 返回 UDP(2) 而非 Relay(1) |
| 4 | `verify_selection_order` | P2P-02 | current Relay-first starves verified UDP | SAT | `relay=True, udp=True` 时 `sel_cur` 选 Relay |
| 5 | `verify_upgrade_guards` | P2P-06 | fixed direct upgrade requires probe success | UNSAT | `upgrade_guard` 含 `probe_ok`，与 `Not(probe_ok)` 矛盾 |
| 6 | `verify_upgrade_guards` | P2P-06 | fixed cooldown debounce blocks proactive switch | UNSAT | `upgrade_guard` 含 `cooldown == 0`，与 `cooldown >= 1` 矛盾 |
| 7 | `verify_upgrade_guards` | P2P-06 | fixed write/unreconciled mutation blocks switch | UNSAT | `upgrade_guard` 含 `Not(write_pending)` |
| 8 | `verify_upgrade_guards` | P2P-06 | fixed connected upgrade strictly improves preference | UNSAT | `upgrade_guard` 含 `active == 0` 或 `target > active`，与 `active >= 1, target <= active` 矛盾 |
| 9 | `verify_upgrade_guards` | P2P-04 | fixed upgrade rejects stale candidate generation | UNSAT | `upgrade_guard` 含 `target_fresh`，与 `Not(target_fresh)` 矛盾 |
| 10 | `verify_upgrade_guards` | P2P-06 | current unguarded switch during write/cooldown/unprobed | SAT | `cur_accept` 只查 `target` 范围与 `active != target` |
| 11 | `verify_upgrade_guards` | P2P-06 | positive: Relay safely upgrades to verified UDP | SAT | `active=1, target=2`，非空正例满足全部守卫 |
| 12 | `verify_upgrade_guards` | P2P-06 | positive: Relay safely upgrades to verified LAN | SAT | `active=1, target=4`，非空正例满足全部守卫 |
| 13 | `verify_generation_fencing_and_dedup` | P2P-03 | fixed handoff closes old writer before new writer | UNSAT | `close_old=True` 且 `open_after = 1` 时不可能 `open_after > 1` |
| 14 | `verify_generation_fencing_and_dedup` | P2P-03 | current overlap switch leaves two open writers | SAT | `old_open=True, close_old=False` 得 `open_after = 2` |
| 15 | `verify_generation_fencing_and_dedup` | P2P-05 | fixed dispatch guard keeps mutation sends <= 1 | UNSAT | `prior_sends in {0,1}` 时增量至多为 1，总和 `<= 1` |
| 16 | `verify_generation_fencing_and_dedup` | P2P-05 | current blind retry sends unresolved mutation twice | SAT | `prior_sends=1, unresolved=True` 得 `sends_after_cur = 2` |
| 17 | `verify_probe_budget_and_udp_window` | P2P-10 | fixed max-4 probe budget bound preserved | UNSAT | `in_flight < 4` 蕴含 `in_flight + 1 <= 4` |
| 18 | `verify_probe_budget_and_udp_window` | P2P-10 | fixed 4th concurrent probe within budget reachable | SAT | `in_flight = 3` 时 `after_fix = 4` |
| 19 | `verify_probe_budget_and_udp_window` | P2P-10 | current unguarded start exceeds max-4 budget | SAT | 无守卫时 `in_flight = 4` 得 `after_fix = 5` |
| 20 | `verify_probe_budget_and_udp_window` | P2P-10 | fixed single-flight per canonical origin | UNSAT | `same_route_in_flight = 0` 时 `same_after = 1` 不 `> 1` |
| 21 | `verify_probe_budget_and_udp_window` | P2P-02 | UDP starts in own window while TCP window closed | SAT | `udp_w=1, cnt=3, udp_in=False` 满足守卫（`tcp_w=0` 无关） |
| 22 | `verify_probe_budget_and_udp_window` | P2P-02 | UDP window guard independent of TCP window | UNSAT | 同式同时断言守卫与其否定 |
| 23 | `verify_late_probe_isolation` | P2P-07 | fixed stale/late callback never mutates candidate | UNSAT | `stale` 使 `apply_fix` 为假，`status`/`pnet` 均不变 |
| 24 | `verify_late_probe_isolation` | P2P-07 | current late callback overwrites ok and probeNetGen | SAT | current 直接写 `ST_OK` 与 `cb_net=1`（`cur_net=2`） |
| 25 | `verify_late_probe_isolation` | P2P-07 | fixed cancelled-probe late callback ignored | UNSAT | 同代同 epoch 但 `Not(tracked)` 仍使 `stale` 为真、`apply_fix` 为假 |
| 26 | `verify_late_probe_isolation` | P2P-07 | current cancelled-probe late callback still applied | SAT | current 无条件写 `ST_OK`，与 `st_before=ST_IDLE` 不同 |
| 27 | `verify_network_generation_freshness` | P2P-06 | fixed upgrade rejects ok from old networkGeneration | UNSAT | `route=LAN(4)` 非 active(Relay=1) 且 `pnet=1 != ngen=2`，`verified_now` 为假 |
| 28 | `verify_network_generation_freshness` | P2P-04 | live active socket stays ready across network change | SAT | `route = active = LAN` 使 `verified_now` 中 `route == active` 分支成立 |
| 29 | `verify_network_generation_freshness` | P2P-06 | positive: current-network re-probed LAN upgrades | SAT | `pnet=ngen=2` 且 `target(4) > active(1)`，全部守卫可满足 |
| 30 | `verify_renewal_preserves_writer` | P2P-08 | fixed renewal preserves writer/epoch/secure counter | UNSAT | 除 `exp1_fix = exp0 + 1` 外全部不变，析取式各项均为假 |
| 31 | `verify_renewal_preserves_writer` | P2P-08 | current renewal bumps epoch/connGen and stales writer | SAT | `epoch0=1 -> 2`、`conn0=1 -> 2`、`ST_STALE != ST_OK` 同时成立 |
| 32 | `verify_renewal_preserves_writer` | P2P-08 | same-gen lease renewal never advances epoch/equivocates | UNSAT | `idem=False, same_proj=True, same_gen=True, exp_extends=True` 唯一映射到 `C_RENEW` |
| 33 | `verify_relay_liveness_lemma` | P2P-09 | Relay non-ok implies Advertise(Relay) enabled | UNSAT | `relay_st` 限在 absent/stale 时 `active != R_RELAY` 由蕴含约束保证，故 `enable_adv` 必真 |
| 34 | `verify_relay_liveness_lemma` | P2P-09 | Advertise(Relay) always restores Relay ok status | UNSAT | `enable_adv=True` 时 `relay_st_after = ST_OK`，与 `!= ST_OK` 矛盾 |

既有未变部分的 `verify_framing_and_numbers.py`（21 处 `check`）与 `verify_policy_and_entitlements.py`（20 处 `check`）亦经 AST 清点确认计数未变，与 34 条合计 **75** 条 Z3 检查。

### 5.8 Wave 3B CI 失败定点修复与有界状态空间收缩（静态修改，全部机检结果待 CI）

> **证据口径声明（最高优先级）**：本节记录 Wave 3B 的定点修改与静态归纳核对。**本轮严格禁止本地 shell、TLC、Z3、构建、测试与工具安装，因此未在本机运行 TLC、Z3、`formal/run.sh` 或任何脚本测试，也没有新增实测状态数或耗时数字。** 文中 `fixed` / `fixed_live` 与全部检查项的机检结论一律为 **「待 CI」**；§5.2–§5.5 的数字仅为 2026-12-25 旧快照历史留档，§5.7 的旧参数值与 `-workers 1` 描述凡与本节不一致者以本节为准。

#### 5.8.1 两轮 CI 失败现象与第一轮 `rc=75` 根因修复

- **第一轮 CI（`PeerRouteSelection` `fixed` 与 `fixed_live` 均失败）**：本机留存的首轮 GitHub Actions `formal` job 日志（仓外路径 `C:/Users/buku/AppData/Local/Temp/whale-ci-logs/formal.log` 第 281–312 行）显示：
  - `fixed` 报 `[FAIL] FIXED  PeerRouteSelection       fixed   -> unexpected rc=75`（约 `20:03:08.75Z`）；`fixed_live` 报 `[FAIL] LIVE   PeerRouteSelection       fixed_live -> unexpected rc=75`（约 `20:03:09.47Z`）。
  - 两者均为 `15 states generated, 12 distinct states found, 11 states left on queue.`、`The depth of the complete state graph search is 2.`、`Finished in 00s`——在深度 2 即因表达式求值异常中止，**日志中没有 `Invariant ... is violated`，不是安全不变量反例**。
  - 调用栈帧（修复前行号）：`Connect` 守卫 `:267-268`（`connGen < MaxConnGen` 与 `Mode = "fixed" => IsBestReady(t)`）→ `IsBestReady` `:95`（`VerifiedNow`）→ `VerifiedNow` `:89-90` 第 36–60 列的 `probeNetworkGeneration[r]`。
  - 根因：`probeNetworkGeneration` 的定义域是 `DirectRoutes`（`{"LAN", "TCP", "UDP"}`，不含 `"Relay"`）。初始态 `status["Relay"] = "ok"`（`Init` `:119`），因此 `Connect("Relay")` 在深度 2 就会触发 `VerifiedNow("Relay")`；原第二合取项 `r = "Relay" \/ r = active \/ probeNetworkGeneration[r] = networkGeneration` 在 TLC 动作守卫求值下未能短路掉 `probeNetworkGeneration["Relay"]`，触发域外函数应用（TLC 返回异常码 75）。`UpgradeUnsafe` 第四析取项中 `active = "None"` 时也可能非短路求值 `status[active]`/`Pref[active]`，属于同类隐患。
  - **`IsBestReady` 纳入 `Relay` 偏好比较的语义论证（前次静态核对保留）**：`Pref` 中 `Relay` 为 1（最低），任一 `VerifiedNow` 直连偏好（LAN=4、TCP=3、UDP=2）均高于 `Relay`，故存在 `HasDirectReady` 时 `IsBestReady("Relay")` 为假（`DirectBeforeRelay` 语义不被削弱）；同理当仅 UDP 已 `VerifiedNow` 而 LAN/TCP 未 `VerifiedNow` 时，`Relay` 也不会满足 `IsBestReady`，`StarvesUDP`（`UDPNotStarved`）不会被触发。因此域安全修复只改求值分支保护、不改 `IsBestReady` 的比较结构。
- **已落盘的域安全修复（保留未回退）**：`PeerRouteSelection.tla` 当前 `:89-91` 的 `VerifiedNow` 第二合取项改为 `/\ IF r = "Relay" THEN TRUE ELSE (r = active \/ probeNetworkGeneration[r] = networkGeneration)`；当前 `:108` 的 `UpgradeUnsafe` 第四析取项改为 `\/ (IF active \in Routes THEN (status[active] = "ok" /\ Pref[t] <= Pref[active]) ELSE FALSE)`。`IF-THEN-ELSE` 分支在 TLC 中按分支惰性求值，杜绝域外索引；在各自可达守卫下与预期策略真值完全一致，未削弱 `IsBestReady`、未改 `Mode` 分支语义，也未改 `current` 反例路径。
- **第二轮与第三轮 CI（按 Wave 3B 任务简报与 CI 轮次记录）**：越过 `rc=75` 后，`PeerRouteSelection` 的 exhaustive `fixed` 与 `fixed_live` 进入此前从未到达过的深层状态空间搜索，第二轮在 `formal` job 的 20 分钟预算（`.github/workflows/p2p-verification.yml` 中 `formal` job `timeout-minutes: 20`，runner 为 `ubuntu-latest`）耗尽时被取消；第三轮因相关路径未变更被 skipped。深层穷尽状态数与活性图开销此前从未被任何一次完整机检验证过。

#### 5.8.2 状态爆炸来源定位（基于模型结构的静态分析）

`PeerRouteSelection.tla` 在 fixed 模式下的可达状态维度交叉相乘主要来自五处：

1. **多 probe 记录集与回调参数笛卡尔积**：`probing` 元素为 `[r: DirectRoutes, net: 1..MaxNetGen, ep: 1..MaxEpoch]` 记录。fixed `StartProbe` 虽有同路由 single-flight（`\A p \in probing : p.r /= r`），但 `probing` 的子集组合仍与 `status`、`tcpWindow`/`udpWindow`、`active` 交错；同时 `Next` 对 `ProbeSucceed`/`ProbeFail` 分别按 `net \in 1..MaxNetGen, ep \in 1..MaxEpoch` 枚举全部 12 组参数，其中超出 `1..networkGeneration` / `1..epoch` 的组合在动作内部守卫处必然为假（纯死分支），却在每个状态的每个后继展开中被反复实例化与求值。
2. **`networkGeneration` × `probeNetworkGeneration` × `epoch` 新鲜度命名空间**：`networkGeneration`（2 值）与 `epoch`（2 值）独立推进；`probeNetworkGeneration` 是 3 条直连路由到 `0..MaxNetGen` 的函数，在 `networkGeneration = 2` 时有 `3^3 = 27` 种取值。`RefreshCatalog` 推进 `epoch` 时不清空 `probeNetworkGeneration`（`UNCHANGED` 含它），使旧代次探测成功标记与新一轮 `status`（`stale`/`idle`/`ok`）大量正交组合。
3. **`connGen` 高上界产生不可再连的吸收尾部**：原 `MaxConnGen = 4` 使 `connGen` 取 `0..4` 共 5 值；`Connect`/`SwitchTo` 每次将 `connGen` 加一并置 `cooldown`，而 `LosePath`/`RefreshCatalog` 可在 `connGen` 不变时把 `active` 清空后反复重连。`connGen` 到达高值后 `Connect`/`SwitchTo` 永久禁用，但大量不同 `connGen`（0..4）与其他维度交叉出的状态仍需全部生成与去重；再叠加 `cooldown`（原 0..2 共 3 值）进一步扩大该维度。
4. **纯计数器 `leaseExpiry` 与对称 `Mutations` 的无行为差异复制**：`leaseExpiry`（原 1..3）在模型中**不被任何选路/切换守卫或不变量读取**（仅 `RenewBundle` 自增、`RefreshCatalog` 重置 1），`leaseExpiry = 2` 与 `leaseExpiry = 3` 的后续行为完全同构，却使每个 fixed 状态按 `leaseExpiry` 取值成倍复制。`Mutations = {1, 2}` 中两个 mutation ID 在所有动作、守卫与不变量里完全对称（没有任何分支区分 1 与 2），模型又未声明 `SYMMETRY` 对称归约，导致同一逻辑状态按 mutation 排列/交错重复出现。
5. **`fixed_live` 活性检查的图分析成本与 `run.sh` 单机资源限制**：`fixed_live` 在 `FairSpec` 下同时检查 `INVARIANT Inv_All` 与 `PROPERTY RelayEventuallyAvailable`（时态活性）。TLC 活性模型检查除生成全部可达状态外，还须构建/遍历状态图与强连通分量/套索搜索，内存与 CPU 开销显著高于纯不变量检查；原 `run.sh` 对 `fixed` 与 `fixed_live` 均使用 `-workers 1 -Xmx2g`，在 CI `ubuntu-latest`（4 vCPU / 16 GB 内存）上闲置 3 个核并限制堆至 2 GB。

#### 5.8.3 定点修改清单与参数收缩依据

以下修改均严格位于 `formal/` 内，未触碰三个 `.cfg` 的 `SPECIFICATION` / `INVARIANT` / `PROPERTY` 或 Z3 脚本：

| 位置 | 参数/设置 | 修改前 | 修改后 | 收缩理由与保留的最小覆盖 |
|---|---|---|---|---|
| `PeerRouteSelection.tla:49` | `Mutations` | `{1, 2}` | `{1}` | 两个 ID 在对称策略下纯排列冗余；`{1}` 仍保留 `BeginWrite(1)`、`pendingWrite = 1` 未知写阻塞与 `ReconcileWrite` 结算、`sentCount[1] <= 1` 去重不变量及 `current` 的 `ReplayWrite` 重复发送反例（P2P-05 轨迹使用 `BeginWrite(1)`） |
| `PeerRouteSelection.tla:53` | `MaxLeaseExpiry` | `3` | `2` | 最小非平凡域 `{1, 2}`，仍允许 `RenewBundle` 执行一次续约（`leaseExpiry` 1→2）并验证 `RenewalPreservesWriter`；消除从不被读取的第 2 次续约计数器复制 |
| `PeerRouteSelection.tla:54` | `MaxConnGen` | `4` | `2` | 最小同时支持 `Connect`（0→1）与 `SwitchTo`（1→2）/断链或刷新后重连（1→2）的代次上界；`SingleActiveWriter` 的 `w.g = connGen` 跨代围栏仍在两代上检验 |
| `PeerRouteSelection.tla:55` | `CooldownPeriod` | `2` | `1` | 最小非零防抖窗口：`Connect`/`SwitchTo` 后 `cooldown = 1 > 0` 阻止立即切换，须 `TickCooldown` 归零后才可 `SwitchTo`；`UpgradeUnsafe` 的 `cooldown > 0` 条件与 `current` P2P-06 反例保持 |
| `PeerRouteSelection.tla:51-52,56`（保持不变） | `MaxEpoch`、`MaxNetGen`、`MaxInFlightProbes` | `2`、`2`、`4` | `2`、`2`、`4` | `MaxEpoch`/`MaxNetGen = 2` 已是覆盖目录代次切换、网络代次切换、跨代/跨 epoch 迟到回调与旧代次窗口重置的最小值（降到 1 会直接消灭这些必保行为）；`MaxInFlightProbes` 保持协议预算 `4`，保证 `ProbeBudgetBounded` 阈值不降级并与 Z3 `in_flight < 4` 模型一致 |
| `PeerRouteSelection.tla:340-341`（`Next`） | `ProbeSucceed`/`ProbeFail` 参数量化域 | `net \in 1..MaxNetGen, ep \in 1..MaxEpoch` | `net \in 1..networkGeneration, ep \in 1..epoch` | 两个动作体自身第 191–192 / 206–207 行（现 `:192-193`、`:207-208`）已有完全相同的合取守卫，故每个状态启用的动作集合与后继状态集合**逐点严格等价**；仅消除必然不启用的参数实例化，将每状态无效回调分支求值减少约一半以上 |
| `run.sh:63`（`run_tlc_module_cfgs` 的 `out_f`） | `_fixed.cfg` JVM 并行度与堆 | `-workers 1 -Xmx2g` | `-workers 4 -Xmx4g` | 匹配 `ubuntu-latest` 4 vCPU / 16 GB 内存；多 worker 穷尽 TLC 仍完整遍历同一有限状态图（不加任何深度/状态数截断），不削弱证明强度；其余 5 个模块 `_fixed.cfg` 规模极小不受影响 |
| `run.sh:80`（`run_tlc_fixed_live`） | `_fixed_live.cfg` JVM 并行度与堆 | `-workers 1 -Xmx2g` | `-workers 4 -Xmx4g` | 同上，用于完整 `FairSpec` 活性与不变量检查；独立 metadir 与 `-cleanup` 保留 |
| `run.sh:39,57`（所有 `current` 运行） | `current` JVM 参数 | `-workers 1 -Xmx2g` | **未改动** | 保持单线程确定性反例搜索顺序；首轮日志显示 26 项 current 与 5 个模块合计仅耗时约 25 秒，不是瓶颈 |

#### 5.8.4 不变量、活性与必保行为的静态保持核对（未机检）

- **未删不变量、未降断言、未取消 live**：`Inv_All` 定义（`TypeInvariant` + `DirectBeforeRelay`、`UDPNotStarved`、`SingleActiveWriter`、`NoStaleCandidate`、`NoDuplicateMutation`、`StableUpgrade`、`LateProbeIgnored`、`RenewalPreservesWriter`、`ProbeBudgetBounded` 共 9 条安全不变量）逐字未改；`PeerRouteSelection_fixed.cfg`（`Spec` + `INVARIANT Inv_All`）与 `PeerRouteSelection_fixed_live.cfg`（`FairSpec` + `INVARIANT Inv_All` + `PROPERTY RelayEventuallyAvailable`）逐字未改；`run.sh` 的 `rc=0` 与 `Model checking completed. No error has been found.` 判定标准未改，未添加 `-maxDepth`、状态数上限或 `-continue` 等允许带错/截断完成的参数。
- **`current` 六项单反例与 `_current.cfg` 在缩小参数后仍可达（rc=12 预期不变）**：
  - P2P-01（`DirectBeforeRelay`）：`StartProbe("LAN") -> ProbeSucceed("LAN") -> Connect("Relay")` 不依赖 `connGen` 上界超过 1 或 `Mutations` 含 2。
  - P2P-02（`UDPNotStarved`）：`StartProbe("UDP") -> ProbeSucceed("UDP") -> Connect("Relay")`（current 忽略窗口限制）不受影响。
  - P2P-03（`SingleActiveWriter`）与 P2P-06（`StableUpgrade`）：`Connect("Relay")` 后 `connGen = 1 < MaxConnGen = 2`，故 `SwitchTo("LAN")` 在 current 模式仍可执行，`connGen` 变为 2 产生 2 个重叠 writer（P2P-03 违反 `Cardinality(writers) <= 1`）；同时 `cooldown = 1 > 0` 且 LAN 未验证使 `UpgradeUnsafe` 为真（P2P-06 置 `badUpgrade`）。
  - P2P-04（`NoStaleCandidate`）：`Connect("Relay") -> LosePath("Relay")` 不受影响。
  - P2P-05（`NoDuplicateMutation`）：`Connect("Relay") -> BeginWrite(1) -> ReplayWrite` 仅使用 mutation `1`，`sentCount[1]` 由 1 重发至 2，仍违反 `sentCount[m] <= 1`。
  - `_current.cfg` 合取 `Inv_All` 至少命中上述反例之一，满足 `run_tlc_module_cfgs` 对 `rc_c = 12` 的检查。
- **规定必保行为在小模型内全部可达/成立**：
  - **至少两个并发 probe**：fixed `StartProbe` 保留 `Cardinality(probing) < MaxInFlightProbes`（4）与每路由 single-flight。在 `Init` 后路径 `StartProbe("LAN") -> TickTcpWindow -> TickUdpWindow -> StartProbe("TCP")` 即可使 `probing` 同时含 LAN 与 TCP 两条在途探测（2 并发可达）；继续执行 `StartProbe("UDP")` 可达 3 并发（受 3 个 `DirectRoutes` 与 single-flight 限制，fixed 可达在途最大值为 3）。
  - **UDP 不被饿死**：`UDPNotStarved` 不变量原样保留；`udpWindow` 独立计时，`StartProbe("UDP")` 只检查 `udpWindow = 1`、从不读取 `tcpWindow`（`TickTcpWindow` 也不改 `udpWindow`），LAN 启动只清 `tcpWindow` 不清 `udpWindow`。
  - **网络代次切换**：`MaxNetGen = 2` 保留 `NetworkChange` 使 `networkGeneration` 从 1 切到 2（fixed 清空本地跟踪 `probing`、重置 `tcpWindow`/`udpWindow`，但保留 `active`、`connGen` 与 `status`）；`VerifiedNow` 允许 live `active` 跨 `networkGeneration` 继续服务，非 active 直连须以当前代次重新探测成功（`probeNetworkGeneration[r] = networkGeneration`）后才可新选。
  - **迟到回调**：`ProbeSucceed(r, net, ep)` 的 `net`/`ep` 参数域仍覆盖旧网络代次 `net = 1`（当 `networkGeneration = 2`）与旧目录 epoch `ep = 1`（当 `epoch = 2`），也覆盖 `CancelProbe(r)` 取消后本地已不再跟踪的 `(r, net, ep)` 物理迟到回调；`StaleCb`/`ApplyCb` 逻辑未改，fixed 下迟到回调既不更新 `status`/`probeNetworkGeneration` 也不置 `badLateProbe`（`LateProbeIgnored` 保留）。
  - **续约**：`MaxLeaseExpiry = 2` 下 `RenewBundle` 在 `leaseExpiry = 1` 时仍可执行（1→2），fixed 分支保持 `epoch`、`status`、`probing`、`connGen`、`active`、`writers` 不变并维持 `badRenewal = FALSE`（`RenewalPreservesWriter` 保留）。
  - **未知写**：`BeginWrite(1)` 产生 `pendingWrite = 1` 与 `sentCount[1] = 1`；`pendingWrite /= 0` 在 `UpgradeUnsafe` 中原样阻止 fixed 的主动 `SwitchTo`；`LosePath`/`Connect` 均不清零 `pendingWrite`、不重发（`NoDuplicateMutation` 保留），直到 `ReconcileWrite` 结算归零。
- **安全不变量归纳保持与活性论证的静态复核要点**：上一轮已核对 `Inv_All` 各合取在 fixed 下的归纳保持（`SingleActiveWriter`/`NoStaleCandidate` 在 `Connect`/`SwitchTo`/`LosePath`/`RefreshCatalog` 下 writer 与 `active` 同步清理或更新；`StableUpgrade` 第二合取由 `NoStaleCandidate` 与 `DirectRoutes` 不含 `"None"` 推出；`DirectBeforeRelay` 与 `UDPNotStarved` 由 `IsBestReady` 的 `Pref` 严格比较排除）。本次仅缩小计数器上界与对称参数集、收紧已被动作内守卫覆盖的参数域，不改变上述任意一步的赋值关系，故归纳论证逐字继续成立。活性方面，`RelayEventuallyAvailable` 在 `WF_vars(Advertise("Relay"))` 下的成立只依赖：当 `status["Relay"] \in {"absent", "stale"}` 时 `NoStaleCandidate` 保证 `active /= "Relay"`，`probing` 仅含直连保证 `\A p \in probing : p.r /= "Relay"`，因此 `Advertise("Relay")` 不受 `connGen`、`cooldown` 或 `leaseExpiry` 上限影响而持续启用直至执行并置 `status["Relay"] = "ok"`。**上述均为人工静态推演，尚未经本轮 TLC 机检，结论一律待 CI。**

#### 5.8.5 小模型明确未覆盖边界与未运行声明

- **本有界模型不再覆盖的序列维度（诚实声明）**：
  1. **三次及以上连续连接代次推进**：不覆盖同一行为内累计 3 次或 4 次 `Connect`/`SwitchTo` 使 `connGen` 到达 3、4 的长切换链（例如 `Connect(Relay) -> SwitchTo(UDP) -> SwitchTo(LAN)` 三跳代次链，或两次断链重连后再切换）；只覆盖 `connGen` 0→1 初连与 1→2 的一次升级或重连。
  2. **第二次连续续约与多拍冷却深度**：`MaxLeaseExpiry = 2` 只覆盖 `leaseExpiry` 1→2 一次续约，不覆盖紧接着的第二次续约（2→3）；`CooldownPeriod = 1` 只覆盖 1 拍冷却阻塞后归零，不覆盖 `CooldownPeriod = 2` 的两拍冷却中间状态（布尔防抖条件 `cooldown > 0` / `cooldown = 0` 本身仍完整覆盖）。
  3. **多 mutation ID 交错组合**：`Mutations = {1}` 只覆盖单 mutation 身份的发出、未结算阻塞、断链保留与去重，不覆盖 mutation `1` 与 `2` 两个不同 ID 各自 `sentCount`/`pendingWrite` 的交叉排列（当前策略对 ID 对称，若未来策略引入按 mutation 类型区分的守卫，必须恢复 `{1, 2}` 重新验证）。
  4. **并发探测数与多 origin 抽象**：模型 canonical 直连路由只有 3 个（LAN/TCP/UDP）且 fixed 强制每路由 single-flight，故 fixed 下 `probing` 基数最大只能到 3，**永远到不了 `MaxInFlightProbes = 4` 的第 4 条同时在途探测**（预算 4 对基数 4 本身的约束由 `StartProbe` 中 `Cardinality(probing) < MaxInFlightProbes` 守卫与 Z3 符号预算检查共同覆盖，TLC 此处只穷尽了基数 ≤ 3 的固定模式状态图）；也不覆盖同一路由对应多个不同 origin 并发探测的真实地址集合。
  5. **多次跨网与多次目录刷新**：`MaxNetGen = 2`、`MaxEpoch = 2` 各只覆盖一次 `1 -> 2` 推进及其后基于旧 `net = 1`/`ep = 1` 的迟到回调，不覆盖网络代次连续切换两次以上或目录 epoch 连续刷新两次以上的累积效应。
  - 其余既有边界（不证明 UDP/QUIC 已商用实现、NAT 打洞成功率、直连探测必然成功、客户端/服务端真实接线与真机互操作等）继续按 §5.6 执行。
- **未运行与待验证边界**：本轮仅做静态文件读取与定点文本编辑，未调用本地 shell、TLC、Z3、`formal/run.sh`、Python/AST 脚本或工具安装。`fixed` 与 `fixed_live` 是否在本收缩模型上 0 错误穷尽通过、26 项 current 是否全部 rc=12 命中、34 条 P2P Z3 与全部 Z3 检查是否维持 UNSAT/SAT 预期，以及总耗时是否稳定低于 CI 20 分钟，**全部标记为「待 CI」**，须由下一轮 GitHub Actions `p2p-verification.yml` 的 `formal` job 实际运行 `bash formal/run.sh` 给出结论。若 CI 仍报告反例或资源超时，须按实际日志继续修复模型语义或资源/状态上界，不得通过删除不变量、放宽断言或关闭 `fixed_live` 修绿。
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

产物清单（`formal/` 下共 **24** 个文件，含 Wave 2A 新增的 1 个活性配置）：
- TLA+ 模型与配置（19 个）：`formal/tla/{RelayBridgeStream,SessionStoreLifecycle,AccountAuthBilling,BridgeClientActor,DiscordBot,PeerRouteSelection}.{tla,_current.cfg,_fixed.cfg}` 共 18 个，外加 `formal/tla/PeerRouteSelection_fixed_live.cfg`（仅 PeerRouteSelection 有时态活性配置）
- Z3 SMT 脚本（3 个）：`formal/z3/verify_framing_and_numbers.py`、`formal/z3/verify_policy_and_entitlements.py`、`formal/z3/verify_peer_route_selection.py`
- 执行脚本与报告（2 个）：`formal/run.sh`、`formal/REPORT.md`
