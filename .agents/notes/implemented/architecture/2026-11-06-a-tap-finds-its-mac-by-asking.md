# Agent Note: 通知点进来时，手机并发问其余已配对 Mac 的名册来定位会话归属

Status: implemented

## Problem

推送载荷只有 `aps`、`w`、`s`、`st`、`url` 五个顶层键，没有第八个键，也不含任何宿主标识（见 [docs/protocol-v1.md §28.4](../../../../docs/protocol-v1.md) 与 [docs/account-and-subscription.md §10.6](../../../../docs/account-and-subscription.md)）。而多主机账本落地后（[多主机切换账本与云端 Vault 多条目架构](2026-11-01-multi-host-hosts-and-vault.md)），手机可以记住并切换多台 Mac（[HostQuota.swift](../../../../ios/Sources/RemoteKit/Hosts/HostQuota.swift)：free 档 1 台、plus/pro 档不限），每条 [PairedHost.swift](../../../../ios/Sources/RemoteKit/Hosts/PairedHost.swift) 各自持有一份凭据、缓存与会话名册。

在此之前，通知点进来时 [AppModel.swift](../../../../ios/App/AppModel.swift) 的 `landOnSession` 只拿**当前活跃那台 Mac** 的名册去核对 `s` 里的会话 id。只要手机当前停在 Mac A，而推来通知的会话活在 Mac B 上，一次点击就会被直接判成 `That session is no longer on the host`；通知横幅上的批准/拒绝与提问选项按钮、以及实况卡点进 `whale://running` 时的焦点跟随，也同样困在当前这一台 Mac 的连接上。

## Decision

在不改动推送载荷契约与桥服务的前提下，手机在「当前这台 Mac 给不出该会话」时，由客户端直接并发询问账本里其余已配对的 Mac，按名册答复决定切去哪台。核心取舍与机制如下：

**纯规则与网络拨号拆开，沉默与「没有」绝不混用。** [SessionHome.swift](../../../../ios/Sources/RemoteKit/Hosts/SessionHome.swift) 只表达不带 socket 的判定规则（单测见 [SessionHomeTests.swift](../../../../ios/Tests/RemoteKitTests/SessionHomeTests.swift)）：单台宿主的答复 `Answer` 分为 `holds`（连上且名册含该会话）、`absent`（连上且名册已读回、不含该会话）、`unreachable`（连不上、配对被拒或超时）；汇总裁决 `Verdict` 分为 `there(hostID:)`、`nowhere` 与 `unknown(unreachable:)`。合盖休眠或离开局域网的 Mac 答的是 `unreachable` 而不是 `absent`，避免把「没问到」谎报成「哪台都没有」。`SessionHome.resolve(in:probe:)` 用 `withTaskGroup` 并发询问候选列表（不含当前已读过名册的活跃 Mac），**先答 `holds` 先赢**并立即 `cancelAll()` 取消其余探针；候选为空时直接返回 `.nowhere`，不拨任何号，单 Mac 手机的行为与改之前逐字一致。

**每台候选 Mac 一条独立短连接探针，零写入、用完即拆。** [HostRosterProbe.swift](../../../../ios/Sources/RemoteKit/Hosts/HostRosterProbe.swift) 为每次询问建一个独立的 `SessionStore`，只读该条 `PairedHost` 自己的 `origin` / `relayOrigin` 与 `HostCredentialVault(hostID:)`（刻意不传 `launched` 地址，防止回退指回当前 Mac），不挂缓存、不写账本、不触发推送登记，出口统一由 `defer { store.stop() }` 挂断。单台预算固定 6 秒（`defaultBudget`），被赢家取消时立即放弃 `refreshSessions()`；名册是否真读回来以 `store.link.isLive && store.errorMessage == nil` 为准，防止把读失败留下的空数组误判为 `absent`。

**落地顺序固定为「切换 → 等新链路 live（上限 10s）→ 再推页面」。** 在 [AppModel.swift](../../../../ios/App/AppModel.swift) 的 `landOnSession` 中，当活跃 Mac 刷新名册后仍不含目标 id 时，调 `askOtherHosts(about:)` 并发探测；拿到 `.there(let hostID)` 后，先以 `switchHost(to: hostID, landing: .none)` 切换宿主（`HostSwitchLanding.none` 阻止切换流程把目标宿主上次记住的旧会话压栈），随后等待新重建的 `store.link.isLive`（上限 10 秒），最后才写入 `pendingSessionPush = id`。切换宿主会拆掉旧连接并从零重建 socket，若在链路未 live 时就先把页面推出去，`SessionDetailView` 的首次打开会落在一条仍在握手的死链上，且后续没有任何地方会替它重发一次 `open`（真机日志实测：推早了会导致页面一直停在「正在读取本会话的历史记录」，全程连一次 `session.snapshot` 都没发出；补齐这段等待后，切换后能正常看到 `SYNC aligned (open)`，热缓存一份基线 `sinceSeq` 增量回 43 163 B、空缓存一份整份回 1 551 704 B，页面直接绘出正文）。

**四个系统入口共享同一套归属判定，按钮走「黑名单豁免 + 至多一次重拨」。**
- 会话深链（`whale://session/<id>`、提问跳转、分享落点）走 `landOnSession`；
- 实况卡的运行中列表（`whale://running?focus=<id>`）先立刻弹回名册，再由 `followFocusToItsHost` 在后台刷新并按需切去持有焦点的 Mac（同样用 `landing: .none`，保留 `runningRequest`）；
- 通知横幅上的批准/拒绝与提问选项按钮走 [IntentRuntime.swift](../../../../ios/App/Intents/IntentRuntime.swift) 的 `withHome`（被 `answer` 与 `resolveApproval` 两个入口共用，`resolveHost` 传入 `AppModel.hostHolding`）：先在当前 Mac 的连接上跑一次判定闭包；**只有**闭包返回 `nil`（这台 Mac 上没这张卡）或抛出宿主级失败时，才询问其它 Mac、向赢家重拨一次并把**同一个闭包原样再跑一遍**（保证选项按目标 Mac 当前的活卡校验）。`.locked`、`.needsTheApp`、`.invalid`、`.questionGone` 四种错误采用黑名单直接抛出、**不触发探测**——前三种说明限制在手机锁屏状态（其它 Mac 的凭据同样受开机首次解锁保护）或卡片形态本身，`.questionGone` 说明提问刚才就在这台账本里；未命名的新错误默认归入宿主级失败去触发探测，因为多问一次只花 6 秒，漏问则会报错地方。当没有其它 Mac 认领（或重拨目标不可拨号）时，原样抛出第一次连接上的那个 `missing` 错误，单 Mac 与快捷指令表面的报错句子逐字节不变。

## Alternatives considered

- **在推送载荷里加宿主标识（桥把 `deviceId` 放进第八个顶层键）**：否决作为当前方案。这样最省手机侧连接时间，但必须同时修改 [docs/protocol-v1.md §28.4](../../../../docs/protocol-v1.md)、[docs/account-and-subscription.md §10.6](../../../../docs/account-and-subscription.md)、账号服务中继与 `dsh-web` 桥并同步部署两端；更重要的是，只要用户手里还有一台未升级的老宿主发不出这个键，客户端依然得保留并发问名册作为兜底。先落纯客户端探测即可独立闭环，载荷加键留作日后可选的快路径加速。
- **改 `url` 携带宿主（例如 `whale://session/<id>?host=<deviceId>`）**：否决。同样需要跨仓修改桥与协议并重新部署，且 [docs/protocol-v1.md §28.4](../../../../docs/protocol-v1.md) 已将 `url` 的形状固定为一条；其改动面与向后兼容包袱与加第八个键完全相同，没有额外收益。
- **不主动探测，只在当前 Mac 找不到时弹窗让用户自己选切去哪台**：否决。省掉了后台探针，但每次点通知都会把本该一步到位的一下点击变成「报错 → 再手动挑一次设备」，正好把多主机漫游最频繁的摩擦留给了人。
- **按推送载荷里的 `w`（工作区短名）去猜哪台 Mac**：否决。`w` 只是工作区目录的短名而非宿主标识，两台 Mac 上只要有同名目录（例如都叫 `dsh-web`）就会猜错，且猜错后静默连错机器，比直接报错更难排查。

## Consequences

- **最坏点击耗时与既有 UI 联动**：当通知指向的会话不在当前 Mac（或当前 Mac 已离线）时，一次点击最坏约耗 16 秒（当前 Mac 8 秒连接预算 + 6 秒并发探测预算 + 重拨与 settle）；探测只在「当前名册里没有这个 id」之后才发生，日常留在同一台 Mac 上的点击零额外拨号。跨 Mac 命中会调用 `switchHost`，因此既有的宿主切换提示横幅现在可能由一次通知点击触发，账本的 `active` 也会随之切到持有该会话的那台 Mac——这正是点击该通知所期望的落点。
- **已验证与未证明边界**：
  1. **真实 APNs 送达未在本机重放**：当前工作站无 APNs 签名密钥，真机取证通过启动参数 `-WhaleOpenURL` 递入同一条 `whale://session/<id>` 深链（SpringBoard 横幅那一下系统点击无法在无推送下触发），进入 App 后走的是与真实通知点击完全相同的代码路径；
  2. **通知按钮链路的运行期证据未覆盖跨机实测**：取证时没有真实的跨宿主待批审批或待答提问卡片可用，`IntentRuntime.withHome` 的两条按钮路径本次止步于构建通过、单测（[SessionHomeTests.swift](../../../../ios/Tests/RemoteKitTests/SessionHomeTests.swift)）与代码复核；
  3. **真机探测取证的起点状态**：真机取证时 App 站在一条由 `-WhaleStaleHost` 注入的「令牌已作废」账本行上，而非站在一台**连接正常但名册里不含该会话**的活 Mac 上；不过紧随其后的 `HostRosterProbe` 并发探测确实同时问到了一台活 Mac（读回 464 行名册、不含目标会话，答 `absent`）与一台活 `local1`（读回 419 行名册、含目标会话，答 `holds`），完整跑通了 `absent` 与 `holds` 同轮竞速并切机打开正文的链路；
  4. **排查中排除的伪异常**：取证期间曾观察到两次「日志里没有深链前置行的宿主切换」，对照同屏截图确认是**人手在宿主选择器整页 sheet 里点选**触发的（选择器 sheet 只能由手指点顶栏芯片打开，无自动弹出路径），已排除 App 自切。
