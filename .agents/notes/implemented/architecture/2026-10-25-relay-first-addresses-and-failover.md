# Agent Note: 中继优先的两条地址、拨号失败分类与一次扫码两条路

Status: implemented

## Problem

手机里存的是一个 origin（`WhaleOrigin`），而它几乎总是配对时那个局域网地址
（`ws://192.168.31.220:<port>`）。两件事让这个地址不可靠：

1. 宿主以 `--host 127.0.0.1 --port 0` 启动，端口由内核临时分配，**每次宿主重启都会变**。
   于是"保存下来的局域网地址"天然是一张会过期的票。
2. 手机一旦离开那个 Wi-Fi，这个地址就不可达；App 只会停在 `connecting`，
   屏幕上没有任何一句话说明为什么，用户看不出"换个网络"和"地址过期"的区别。

同一台 Mac 还有一条稳定地址：宿主 `GET /remote-bridge/pair/token` 已经在 JSON 里返回
`origin`（中继 `wss://<id>.dsh-market.com`），它不随宿主重启变化、跨网络可用。
旧的解析只读 `url`（局域网那条），所以这条稳定地址从来没进过 App。

第三个洞在失败本身：所有拨号失败都汇成一句"连接失败"。DNS 不解析、地址不可达、
对端回 404（根本没有 `/ios/v1` 这条路由）、凭据被拒、TLS 不被信任——
这些对人的下一步动作要求完全不同，却长得一模一样。协议线路（[protocol-v1.md](../../../../docs/protocol-v1.md)）
没变，变的是本机这一侧怎么看失败。

## Decision

1. **中继是主地址，局域网是可选的快路径。** `OriginFailover` 持有 `relay` 与 `lan` 两条，
   每个连接 epoch 先拨中继；中继失败（且失败属于"地址"类）才拨局域网，每个 epoch 每条地址最多试一次。
   理由只有一个：中继是唯一不受宿主重启与换网络影响的那条；局域网快，但它会过期。
2. **顺序不是记忆出来的。** 早先考虑过"记住最近成功的那条并优先它"，被否掉（见下）：
   把顺序交给上一次的运气，等于让一次局域网成功把跨网络的场景再赔一遍。
   台账只**记录**最近一次 live 的地址（`WhaleEffectiveOrigin`），用于启动日志回答
   "上次这台手机实际走的是哪条"，不参与排序。
3. **拨号失败类型化。** `LinkFailure` 把一次失败归成 dns / unreachable / routeMissing /
   upgradeRejected / tls / unauthorized / refused / unknown 八类，`isAddressFault` 是
   "换一条地址值不值得试"的唯一判据：地址类才换，凭据类（`unpaired`、`token-invalid`、
   401/403）不换——换一条地址治不好密码，只会把原因从屏幕上换掉。
   HTTP 状态由传输层补齐：`TransportMetricsDelegate` 在 `didCompleteWithError` 与
   `didFinishCollecting` 两处按 task 记下非 `101` 的状态，客户端在失败那一轮取走；
   `-1011 badServerResponse` 对 404 与 200 长得一样，状态是唯一能分开它们的东西。
4. **一次扫码两条路。** `BootstrapToken` 在同一个 JSON 里读 `url`（局域网，写进
   `WhaleOrigin`，仍由 [PairingVault](../../../../ios/Sources/RemoteKit/Pairing/PairingVault.swift) 负责持久化）
   与 `origin`（中继，写进 `WhaleRelayOrigin`）。配对前两条都写好，再等链路活、再花掉一次性 token。
5. **启动参数优先。** `-WhaleOrigin` / `DSH_REMOTE_ORIGIN` 是给调试与 UI 测试车道的指令，
   不是存下来的偏好：它指哪条就拨哪条，没有备选。否则本机那条 `ws://127.0.0.1:<port>`
   的调试链路会被中继顶掉，跑的是另一个实验。规则落在 `OriginFailover.standard`，可单测。
6. **拨号预算 20 s → 8 s。** 20 s 是请求超时被 WebSocket 升级继承下来的数，
   而一次拨号的职责是"答，或者让开"：局域网地址被宿主丢下后不会拒绝，它吞掉 SYN 直到超时。
   中继在真机上实测拨号 1.5–3 s、`hello` 433–524 ms（见
   [拨号成本记录](2026-10-23-ios-dial-attribution.md)），8 s 是实测最慢健康拨号的两到五倍。
7. **屏幕说人话，且区分状态。** 连接页把 `LinkFailure.sentence` 放进既有 `DSBanner`
   （角色仍是 `DSStatusRole` 的 danger/notice），走局域网时改用 notice 并明说
   "你现在在局域网上，中继没答"；局域网这条地址的"会过期、需重新扫码"作为既有
   `DSDisclosure` 的折叠说明常驻。没有新控件、没有新颜色常量、没有裸像素。

## Alternatives considered

- **局域网优先、失败再切中继**（本任务最初落地的版本）：落选。它假设局域网是常态，
  而宿主 `--port 0` 让这个假设在每次重启后就不成立；每次启动与每次回前台都要先赔一次
  失败拨号，赔的正是那条最可能已经过期的地址。
- **记住 last-known-good 并优先它**：落选。中继不需要记忆就是对的；而"上次成功的是局域网"
  恰恰是最容易把下一次跨网络带沟里的情况。台账留着，但只用于日志与"上次走哪条"。
- **定时探活局域网，好让快路径可用时立刻回归**：落选。给一条正在工作的链路加常驻流量与
  常驻代码，换来用户感知不到的延迟改进；快路径只有在"中继不可用"时才有意义。
- **UI 解析 `LinkState.retrying` 的字符串来区分 404 与不可达**：落选。那会让屏幕变成自己
  诊断日志的解析器；因果只有一个地方知道，就是分类器。
- **失败时补一条预检 GET 去读 HTTP 状态**：落选。每次失败多一条真实请求，还会改变线上的流量；
  从 `URLSessionTaskDelegate` 的 task 完成与 metrics 两处读响应状态是零额外流量的。
- **保留 20 s 拨号超时**：落选，理由见 Decision 6。
- **给两条地址各存一份 `BridgeConfiguration` 并并行拨号（谁先答用谁）**：落选。同一台宿主
  两条握手、两条事件流、两份 `hello`，多出来的失败模式远超它省下的那点时间。

## Consequences

- 新增两个纯值类型（`OriginFailover`/`FailoverWalk`、`LinkFailure`）与台账 `OriginLedger`，
  规则全部可无 socket 单测；`BridgeClient` 只负责把它们接进重连循环。
- `SessionStore` 多两个状态：`diallingOrigin`/`diallingRole`（这一轮在拨哪条）与
  `linkFailure`（上一轮为什么失败，live 时清掉）。屏幕读这两个，不再猜。
- 局域网地址过期这件事有了明确出口：连接页的折叠说明 + 走局域网时的 notice 都写着
  "宿主重启会换端口，扫一张新码更新局域网地址"。
- 未证明：真机上"中继不可达、局域网可用"的切换只有纯规则单测；真实 404 端点的端到端
  分类也没有跑（分类表是单测覆盖的，HTTP 状态由传输层补齐）。这两项留给设备验收。
- `Remote/README.md` 里 "758 tests" 这个数字早已过期（本次改动后是 1133 条），
  但那份README不在本任务的改动范围内，因此没有改。

## 重试 epoch

真机日志（iPhone 17 新包，2026-10-26）暴露了这个缺口：中继在 TLS 握手上被切断，循环改用局域网；
局域网超时之后，之后每一次重试都还打那条已死的局域网地址，中继再没被拨过一次。原因不在排序，在 epoch
的边界：`beginEpoch()` 只由 `start()` 与 `reconnectNow()`（plan 不是 `keepInFlightAttempt` 时）调用，
而 `walk.fail()` 在地址耗尽后返回 false，循环随即进 backoff——`tried` 没清、`role` 停在局域网，
于是"本 epoch 每条地址最多一次"变成了"此后永远只拨局域网"。

决定：

1. **地址决策收成一个函数。** `FailoverWalk.step(after:)` 是重连循环唯一的地址入口，三种答案：
   `.switched`（本 epoch 换另一条，立即拨、不花预算）、`.newEpoch`（地址已耗尽：当场 `beginEpoch()`，
   这一次进 backoff，下一次拨号回中继）、`.held`（凭据类失败：不换地址，也不结束 epoch——换一条地址
   治不好密码）。重试序列因此是 relay→lan→relay→lan 的循环，每条地址每个 epoch 仍最多一次。
2. **预算是"连续失败次数"。** 换地址不花预算，epoch 耗尽才花一次，链路变 live 时清零
   （`consecutiveFailures`）。原来换地址时 `attempt = 0`，配上重开的 epoch 会让计数永远停在 1，
   `ReconnectPolicy.maximumAttempts` 变成不可达代码：屏幕上永远停在 Reconnecting… attempt 1，
   也再没有任何状态告诉人该换网络或重新扫码。
3. **弃权之后要能把循环叫回来。** 弃权时置 `gaveUp` 并清 `runLoop`，`reconnectNow()` 见到它直接
   `start()`。否则弃权是一个没有出口的状态：`start()` 因为 `runLoop` 仍非 nil 早退，
   `reconnectNow()` 只是取消一个并不存在的 sleep，于是第八次失败之后重建按钮与回前台都拨不出任何东西。

放弃的备选：

- **只改排序（把中继排得更前），不动 epoch**：正是这次缺陷，不赘述。
- **保留换地址时的 `attempt = 0`，让两条都死的手机无限重试**：落选。它把"策略弃权"在两条地址的
  手机上变成永远不可达，重连状态永远显示 attempt 1，而人需要的那句"该换网络了 / 扫一张新码"再也不会出现。
- **链路变 live 时就开新 epoch**（与本文档"epoch 在链路活时结束"的定义一致）：落选。它与"耗尽时开
  新 epoch"在"局域网掉线后先拨中继"上结论相同，只多省一次不到半秒的 backoff，代价是在拨号最热的
  那条路径上多一处状态写，并让两种开 epoch 的时机并存，规则反而更难读。
- **两条地址并行拨、谁先答用谁**：仍不采纳，理由与本文 Alternatives 一节里的同名条目相同。

## TLS 归类

同一条日志里，真实失败是 `URLError.secureConnectionFailed`（日志原文写"TLS错误导致安全连接失败"），
屏幕拿到的却是 `unreachable` 的那句话——"手机和 Mac 大概不在同一个网络"，而事实是 TLS 握不上。缺口不在
分类表：`kind(forURLError:)` 一直把 `secureConnectionFailed`、`serverCertificateUntrusted`、
`serverCertificateHasBadDate`、`clientCertificateRejected` 等归在 `tls`。缺口在原因到不了分类器：
socket 死在握手上时，`hello` 这条请求是被"连接掉了"结束的（`.disconnected` / `.timeout`），分类器
只看得到那句摘要，看不到 socket 自己抛了什么。

决定：

1. **socket 自己的错误被记下来。** `BridgeClient` 在拿到它的两处（`transmit` 的 catch、
   `receiveLoop` 的死亡分支）记下第一条，每次尝试开始时清空，并在分类时连同 HTTP 状态一起交给
   `LinkFailure.classify(..., socketError:)`——和状态一样，是"读一次就花掉"的事实。
2. **原因命名种类，摘要说明哪一帧。** 分类器里 `.disconnected` / `.timeout` / `BridgeClientError.disconnected`
   走 `naming(_:detail:socketError:)`：socket 的错误决定 `kind`，请求自己的那句话留在 `detail`
   （它说的是哪一帧丢了），例如 `hello was cut off by a dropped connection: Could not connect to the server.`。
   socket 错误归不出名字时（被取消、未知 code）退回摘要——取消是本客户端自己的拆除，不是原因。
3. **tls 的句子改说 TLS。** `tls` 现在说的是"地址答了、握手失败、这不是网络不通、换网络治不好"；
   `Kind.tls` 的注释也放宽到"握手没完成"（不一定是不受信任的证书，也可能是两侧没有共同的协议或有中间人）。
   `isAddressFault` 不变：tls 仍是地址类失败，仍触发换地址。

放弃的备选：

- **只补 `kind(forURLError:)` 的分类表**：无效。真机上那条 `URLError` 根本没走到分类器，补表不会改变
  屏幕上那句话，这正是缺陷的成因。
- **给 `BridgeRequestFailure.disconnected` / `.timeout` 带上 underlying error**：落选。它改的是与传输
  无关的请求失败枚举，十几处构造点和既有断言都要跟着改；而"这条失败属于哪个 socket"本来就是重连
  循环这一层的知识，不该下推到请求层。
- **从 `URLSessionTaskDelegate.didCompleteWithError` 读 task 的错误**：本次落选。它与 `send`/`receive`
  的抛出是同一次 task 完成的几个回调，顺序没有保证；在拿到错误的那一行直接记下，才是没有竞态的读法。
- **在 catch 里 await reader 任务的结果来保证顺序**：否决。`URLSessionWebSocketTask.receive()` 不保证
  响应取消，等它可能把 catch 挂住——把一次失败的拨号变成一次卡死的重连，比分类错更糟。

两节的验证：RemoteKit 单测 1142 条全绿（本轮新增 8 条：`FailoverWalk.step` 的三种答案、TLS 各 code 的
归类、socket 错误覆盖摘要、循环层的 relay→lan→relay 序列与弃权后重试再拨号）。未证明：没有一条真实的
TLS 握手失败端点——归类由单测覆盖，而"socket 错误确实到达分类器"由循环用例的日志细节证明
（`hello was cut off by a dropped connection: ...` 冒号后那半句只可能来自 socket）。

## 账号 vault 不得决定 origin

真机日志（iPhone 17，2026-10-26T01:40Z，用中继地址启动）：APP 行写着 setting 与 relay 都是中继、
没有局域网地址；LINK 拨中继，TLS 260ms 握手成功。接着 `VAULT adopted the account's pairing for
ws://192.168.31.220:64302` —— 宿主重启前的旧端口 —— 而
[PairingVault](../../../../ios/Sources/RemoteKit/Pairing/PairingVault.swift) 在把 pairing 交出来之前，
已经把这条地址写进了 `WhaleOrigin`。于是三处一起坏掉：设置被换成一条不再路由的地址；
`-WhaleOrigin` / `DSH_REMOTE_ORIGIN` 这类显式启动指令被 vault 覆盖，调试车道与真机验证跑的不再是
被要求的那条链路；壳还按 vault 的 origin 拆掉链路重建了一次。vault 的职责是让下一台手机不用再输一次码：
它不知道这台手机这次在哪张网、也不知道宿主重启过没有——所以它没有资格决定这台手机往哪里拨。
它是凭据的来源，不是地址的来源。

决定：

1. **规则收成一个纯值类型 `VaultAdoption`。** 输入是本机 relay、本机 lan、vault 交回的地址、本次是否
   由显式启动参数指定 origin；输出是应当采用的两条地址与四种答案之一：`overridden-by-launch`（启动
   参数在场，vault 一个字都不许改地址，只写回凭据）、`ignored-kept-relay`（vault 的地址就是本机
   relay，不据此凭空造一条快路径）、`adopted-as-lan`（其余地址最多被采纳为局域网快路径，替换既有
   那条）、`no-address`（vault 没有地址，两条都不动）。`AppModel.adoptVault()` 只剩应用规则与一行
   `VAULT` 日志（写明来源与结果），不再调用 `applyOrigin()`。
2. **vault 写凭据可以，写地址设定不行。** 启动参数在场、vault 地址与 relay 相同、或 vault 没有地址
   时，`restore()` 顺手写进 `WhaleOrigin` 的那个值被写回设置本来该有的值（新加的 `AppModel.storeOrigin`
   是本文件唯一的设置写入口）：设置是 App 对哪台宿主的唯一答案，不能被一次 restore 改掉。
3. **配对成功后 vault 里写 relay。** §6 的记录只有一个 `origin` 字段（线上格式不动），两条地址只能挑
   一条写，挑 relay：局域网地址每次宿主重启都会过期（`--port 0`），而 vault 里放一条会过期的地址正是
   这次缺陷的成因；relay 从任何网络都把手机送到同一台 Mac。代价说清楚——新手机从 vault 接手时只有中继、
   没有快路径；快路径本来就该来自扫一张现成的码。
4. **采纳为快路径不重建链路。** 只通过 `adoptLANAddress()` 交给客户端，下一次 epoch 仍先拨 relay、
   再带上它（与扫码路径同一套规则）。旧代码的 `applyOrigin()` 会拆掉正在工作的链路重建一次，这既是
   日志里那串 `LINK start` 的来处，也是 vault 决定 origin 的机械形态。

放弃的备选：

- **vault 优先（vault 交回什么就用什么）**：就是缺陷本身。它让一个既不知道网络、也不知道宿主重启过
  没有的组件去决定拨号地址，于是每次启动都可能把一台中继可用的手机拽回旧端口。
- **清空 vault（restore 之后不落地址）**：落选。vault 的用处正是新手机不必再扫码；地址一丢，新手机
  拿到的凭据没有对应地址，账号里的已配对就只剩半个事实。
- **vault 地址直接当 relay（把 relay 也交给 vault）**：落选。relay 是唯一不受宿主重启影响的那条，
  把它押在另一台手机的写入时机上，等于用跨网络能力换一次省事的继承；它的来源是扫码与本机台账
  （`WhaleRelayOrigin`）。
- **只比较 host 名，同名就跳过**：落选。这次缺陷里的地址与 relay 是同一台宿主（relay 名没变，变的是
  端口），名字一样、地址已死。规则必须是 vault 永不决定 relay，而不是 host 同名就安全。
- **改 `PairingVault.restore()` 不再写 `WhaleOrigin`**：落选。写回凭据与地址是 §6 的一半，既有单测
  就断言它写；这次的分工是 vault 写回、App 的规则决定留什么，把写回从 vault 里摘掉等于改协议职责。

验证：RemoteKit 单测 1153 条全绿（基线 1142，本轮新增 11 条，全在
`Remote/Tests/RemoteKitTests/VaultAdoptionTests.swift`：启动参数压过 vault 交回的地址、vault 的旧
局域网地址被降级为快路径而不覆盖 relay、vault 地址等于 relay 时不造快路径也不夺走既有那条、vault 无
地址时两条不变、以及日志行同时写明来源与结果）。未证明：没有再跑一遍「vault 里确实存着旧局域网地址」
的那次真机启动——规则由单测覆盖，而真机上的这一现象在下一次配对把 relay 写进 vault 之后自然消失。
