# Agent Note: 账号层失败直接点名所属层与修复动作，墓碑阻断幽灵主机回流

Status: implemented

## Problem

1. **账号层网络与 TLS 失败冒充成别的层。** 真机上观察到的两句报错——「需要登录 Whale」（登录墙标题，见中文词表）与「未能找到使用指定主机名的服务器」（iOS `URLSession` 系统原句，本仓无此词条）——实际都发生在账号服务请求上。但旧版 [AccountAPI.swift](../../../../ios/Sources/RemoteKit/Account/AccountAPI.swift) 把任意底层传输错误原样塞进 `AccountAPIError.transport(String)`，`errorDescription` 直接吐出系统原句，吞掉了「这是账号服务层报错」的归属信息，让人误以为是宿主配对或中继链路出了问题。与此同时，宿主链路侧的 [LinkFailure.swift](../../../../ios/Sources/RemoteKit/LinkFailure.swift) 也未区分「服务端证书不受信」与「代理节点半路掐断 TLS 握手」，给出了模糊的排障提示。
2. **取消配对撞上账号侧删除失败时，旧主机会在下次登录时「诈尸」。** 多主机同步（见 [2026-11-01-multi-host-hosts-and-vault.md](../architecture/2026-11-01-multi-host-hosts-and-vault.md)）在取消配对时会同步调用云端删除；若此刻账号服务不可达或返回错误，本地虽已抹掉该主机，云端密文却留在表里。下次登录执行 [AccountStore.swift](../../../../ios/Sources/RemoteKit/Account/AccountStore.swift) 的 `adoptHostsFromAccount` 时，客户端会把这台已被取消配对的「幽灵主机」重新采纳回本地账本，甚至把连接拖回死地址。

## Decision

1. **账号层错误拆出明确枚举分支，文案直接点名「账号服务」与「先关节点再试」。**
   - [AccountAPI.swift](../../../../ios/Sources/RemoteKit/Account/AccountAPI.swift) 的 `AccountAPIError` 新增 `.unreachable` 与 `.tlsRejected`，由 `AccountAPIError.failure(of:)` 统一按 `URLError` 码归类：DNS/连接不可达落入 `.unreachable`，证书与 SSL 握手失败落入 `.tlsRejected`。
   - 错误描述不再裸透传系统句子，而是直接写明「账号服务」不可达或 TLS 握手被拒，并给出「先关节点再试」的可执行动作；[TeamHubAccountSignIn.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubAccountSignIn.swift) 同步保持这一诊断语义。
2. **`LinkFailure` 增加细粒度 `Cause`，保持 `Kind` 与 failover 契约不动。**
   - [LinkFailure.swift](../../../../ios/Sources/RemoteKit/LinkFailure.swift) 新增 `Cause`（`certificateRefused` / `handshakeInterrupted` / `credentialUnpaired` / `credentialRejected`），而既有 `Kind` 的八个 case 一字不改，确保 [OriginFailover.swift](../../../../ios/Sources/RemoteKit/OriginFailover.swift) 的候选切换条件（见 [2026-10-25-relay-first-addresses-and-failover.md](../architecture/2026-10-25-relay-first-addresses-and-failover.md)）与横幅动作不受波及。
   - TLS 失败的 `repair` 建议按 `Cause` 拆成两条：证书本身不匹配提示「更换证书或核对地址」，握手被外力掐断提示「先关代理/节点再试」。
3. **云端 Vault 删除失败留本地墓碑，恢复时先补删再过滤。**
   - [PairingVault.swift](../../../../ios/Sources/RemoteKit/Pairing/PairingVault.swift) 在 `delete(hostID:)` 失败时将该 `hostID` 记入本地墓碑集合（`save(_ entry:)` 成功写入同一主机时清除墓碑）。
   - `restoreReport()` 拉取云端列表前，先对墓碑里的 `hostID` 逐个调用 `deleteVault(hostID:)` 重试云端删除；若重试仍失败，在本地返回结果中按墓碑过滤掉这些条目，阻断 `adoptHostsFromAccount` 把已取消配对的主机重新塞回账本。

4. **墓碑的判据换过两次，最终落在「行身份 + 账号作用域」。** 初版按 `hostID` 索引，跨账号会误删；第二版改用「删除时刻 + 一小时容差」，仍是代理变量——账号 B 名下写得更早的同键行照样满足。终版由 [PairingVault.swift](../../../../ios/Sources/RemoteKit/Pairing/PairingVault.swift) 的 `isStale` 判定三件事：行键相同；两边 `accountID` 非空且相等（墓碑无账号时退回行身份判据，两边都非空但不等则直接为假）；墓碑记了行字节时字节必须相同。账号身份由新增的 `accountScope` 形参提供（默认 `{ nil }`，既有构造点不受影响），[AppModel.swift](../../../../ios/App/AppModel.swift) 的两处构造点（`init` 与 `rebuildAccountTransport`）都接上 `AccountStore.session?.user.id`——只接第一处等于把问题挪到「改账号服务地址之后」。
5. **`save(_ entry:)` 不再清墓碑。** 原先清墓碑意味着别人账号一次配对就能取消本账号待办的删除。
6. **团队链路保住 TLS 的下一步。** [TeamHubAccountSignIn.swift](../../../../ios/Sources/RemoteKit/TeamHub/TeamHubAccountSignIn.swift) 把 `.tlsRejected` 拆成独立 case `accountServiceTLSIntercepted`，句子给出「先关代理/节点，再试；还失败才是证书」，不再与「名字解析失败」合成同一句「检查连接」。

## Alternatives considered

- **被推翻的候选根因一：`relay claim 502` 限流导致连不上**。核实后排除：事发时服务端在线，旧 claim 路径早已废弃并固定回 404；且 `relay/claim` 只由宿主调用以申请租约，手机端从不调用该接口。
- **被推翻的候选根因二：「广播出去的 origin 是死的」**。核实后排除：用普通 HTTP GET 探测会合点拿到 404 是 Worker 对非 upgrade 请求的正常协议形态，发起真实 WebSocket 握手能够正常拿到宿主的 `hello`。
- **顺手修改 `GitHubOAuth`（[GitHubSignIn.swift](../../../../ios/Sources/RemoteKit/Account/GitHubSignIn.swift)）的既有错误语义**：落选。该模块承担独立的外部 OAuth 契约（见 [2026-10-30-github-oauth-is-not-this-services.md](../architecture/2026-10-30-github-oauth-is-not-this-services.md)），改动会打断既有断言，且与本次账号层传输定位无关。
- **在本轮重写 [OriginFailover.swift](../../../../ios/Sources/RemoteKit/OriginFailover.swift) 的地址协商逻辑**：落选。本次问题是错误归因被吞与云端墓碑缺失，重写地址协商会让变更范围失控，如需调整应另开独立卡片。

## Consequences

- **已验证**：单测覆盖账号层错误分类与点名文案（[AccountAPIFailureTests.swift](../../../../ios/Tests/RemoteKitTests/AccountAPIFailureTests.swift)）、链路 `Cause` 细分与双分支修复建议（[LinkFailureDiagnosisTests.swift](../../../../ios/Tests/RemoteKitTests/LinkFailureDiagnosisTests.swift)）、以及 Vault 删除墓碑的重试与过滤闭环（[PairingVaultDeletionTests.swift](../../../../ios/Tests/RemoteKitTests/PairingVaultDeletionTests.swift)）。
- **仍删不掉的路径（三条，均已确认）**：
  - **先退出登录再取消配对**：`signOut` 已清掉会话，`accountScope` 只能答 `nil`，`fetchVaults` 又抛 `missingSession`，于是墓碑是「无字节、无账号」的一条，永远不花。用户报的顺序是「先取消配对、再退出登录」，不受此条影响；要修得在账号侧缓存最后一次登录的 user id。
  - **删除记忆列表按 `hostID` 去重与清除**：A 的墓碑挂着时 B 对同一 host 的墓碑记不下来，A 删成功后还可能清掉 B 的墓碑。修法是把列表键改成 `(accountID, hostID)`，需要改 `PairingDeletionStore` 协议。
  - **墓碑无字节时只凭「账号 + hostID」删除**：若期间同账号下另一台手机把该 Mac 重新配过，那条新行也会被删——没有字节就无法区分二者，这是该分支能成立的前提。

- **未证明**：
  - **「取消配对 → 退出登录 → 重新登录 → 重新配对」四步真机闭环未走完**：人工执行的那次取消配对在应用日志里没有留下 `HOST forgot` 记录；随后的重新配对虽在链路侧成功，但账号侧 Vault 写入返回了 `internal`，未能拿到云端删除与重登过滤的端到端真机读数；
  - **账号层新错误文案无改后真机读数**：真机日志里只有一条改动前的 TLS 拨号失败读数，改动后的 `.unreachable` / `.tlsRejected` 分支由单测覆盖，未在真机上复现抓屏。
