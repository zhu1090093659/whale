# Agent Note: 主连接地址与凭据只随激活宿主账本走

Status: implemented

## Problem

多宿主账本里激活宿主是 `local1`（`origin` 已是正确中继 `91bfa...`），但主连接冷启动后却拿着 `local1` 的 Keychain token 去拨 Mac 的中继 `8957...`，被桥端 AEAD `resolveSecret` 判为查无此 token，报 `http=101: handshake-failed: AEAD handshake refused: handshake-failed`；切机有时能连、重启或隔一段时间又复发。

根因是主连接 origin 与凭据 vault 有两个来源且优先级写反：`AppModel.init` 与 App Intents 的 `ConnectionDescriptor.current` 先读全局单配对遗留键 `WhaleOrigin`，再套 `OriginFailover.standard(stored:relay:)`（两侧 hostID 不同返回 `stored`），而凭据 vault 却按 `ledger.activeID` 取；手动在连接页「应用并重连」又只改全局 `WhaleOrigin` 和内存 `activeOrigin`，不回写激活宿主在账本里的 `origin`。此外启动后 `adoptVault` 把云端旧版单配对 `snapshot` 的 token 写进第一个 `vaultHostID` 为空的宿主（恰好可能是另一台 `Mac`），并把 `snapshot.origin` 无条件当 LAN 快路径合入主连接（LAN 在拨号顺序里排第一），且异步回写 `WhaleOrigin`。

## Decision

- 主连接地址与凭据只有一个权威来源：`HostLedger.active`。新增纯函数 [OriginFailover.ledgerPlan](../../../../ios/Sources/RemoteKit/OriginFailover.swift) 与 [forHost](../../../../ios/Sources/RemoteKit/OriginFailover.swift)，冷启动 `AppModel.init`、切机 `move` 与 `ConnectionDescriptor.current` 共用同一规则：有激活宿主时 `pair` 取 `active.origin` / `active.relayOrigin`，`credentialHostID` 恒为 `active.id`；全局 `WhaleOrigin` 与 `OriginLedger.relay` 只在账本无激活宿主时兜底。启动把解析出的地址写回 `WhaleOrigin` 保持同步。
- 连接页手动改激活宿主地址走 `HostLedger.updateOrigin`（新增于 [HostLedger.swift](../../../../ios/Sources/RemoteKit/Hosts/HostLedger.swift)）：同时写账本与全局键，新地址若与旧 `relayOrigin` 不同宿主则清掉旧 `relayOrigin` 防遮蔽；重建仍绑定 `active.id` 的凭据 vault，缓存目录用该宿主的 `forHost`。匹配账本其它宿主改用严格的 `OriginFailover.host(_:matches:)`（精确 origin 或相同 16 位中继 ID），输入其它已保存宿主的中继/次中继地址一律走 `switchHost` 切账本，不再造出「旧 activeID 名义 + 新 origin + 无凭据 vault」的混合态。
- 旧版云保险库 `snapshot` 只落到 `snapshot.origin` 匹配到的账本宿主（`OriginFailover.hostMatchingVaultOrigin`；仅当账本恰好 1 个宿主且无匹配时才回退旧 `vaultHostID` 为空条目），找不到匹配就不写任何宿主凭据；`snapshot.origin` 只在属于当前激活宿主时才允许作为 LAN 候选，且不再异步回写 `WhaleOrigin`。`PairingVault.restore` 自身写旧槽的契约由既有测试锁定、保持不变；多宿主运行态不再消费旧 Keychain 槽与脏 `WhaleOrigin`。
- 本次不改动 [多宿主前台池](../architecture/2026-12-28-multi-host-foreground-pool-and-aid-push.md) 的池连接与切换交接规则，只约束主链路本身的地址与凭据来源；进程详情展示沿用 [会话过程收进时间线](../feature/2026-12-30-session-work-surfaces.md)。

## Alternatives considered

- **只手动把连接页地址改成 `local1` 新中继**：临时有效，但账本 `active.origin` 未更新或保险库再次写脏全局 `WhaleOrigin` 后，下次冷启动/快捷指令仍复发（真机实测旧包每次启动日志均为 `setting=wss://8957...`）。
- **修改 `PairingVault.restore` 不再写旧 origin 槽**：`PairingVaultMultiHostTests` 明确把该副作用作为单配对恢复契约断言；保留该契约、在多宿主消费侧彻底改走账本优先，边界更清晰也不破坏旧恢复语义。
- **把 `defaultOrigin` 硬编码中继改掉**：默认值只在无账本兜底时用到，与本次串台的根因无关，避免顺手改无关默认行为。

## Consequences

- 主连接与 Siri/快捷指令不再出现 A 宿主 token 拨 B 宿主中继导致的 `AEAD handshake refused: handshake-failed`；磁盘上残留的旧 `WhaleOrigin` 不再影响启动拨号。
- 回归测试在 `ios/Tests/RemoteKitTests/HostLedgerTests.swift` 的 `MainLinkIsolationTests`：覆盖脏 `WhaleOrigin` 下启动绑定激活宿主 origin 与同宿主 token、严格同源匹配（LAN 与中继不互判同宿主）、保险库归属匹配（不按空 `vaultHostID` 猜目标）与 `updateOrigin` 同步。