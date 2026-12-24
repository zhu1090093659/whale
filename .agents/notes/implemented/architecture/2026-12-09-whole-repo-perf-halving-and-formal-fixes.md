# Agent Note: 全仓热路径架构提速、安全减半与形式化反例闭环

Status: implemented

## Problem

在 [2026-11-23 二轮热路径优化](2026-11-23-remote-frame-decode-and-derived-state-hot-paths.md) 之后，全仓追踪代码仍达 174,002 行（生产 106,763 + 测试与基准 67,239），且存在三类结构性债：

1. **残留热路径瓶颈**：`Envelope.decode` 仍经 `JSONSerialization` 构造 ObjC 对象树（4.1 MB 帧 114.6 ms），仓库内仍有 6 处高频入口残留 6-throw `JSONDecoder().decode(JSONValue.self)`；`TranscriptCache` 对私有本地缓存走 JSON `Codable` 反射（20k 行 99.6 ms）；`Server/go` 速率限制每请求争用单连接 WAL SQLite（12–23 µs/op）且 `ReadJSON` 读满 4 MiB 分配 10 MB 才校验 UTF-16；`discord/bot` 的 `extractJson` 存在 O(N^2) 回溯且 `StateStore` 用 O(N) 数组去重；`Server/go` 单测因 91 次现算 RSA-2048 密钥耗时 13.0 s。
2. **代码膨胀与历史包袱**：已完成的锁屏可行性实验根包 `MeasureKit`（含 79 MB `CTailscale` 依赖）、已因无线 `code 74` 与 Duo 模拟器删除而失效的 `Remote/UITests/`、6 个一次性脚本、线上已被 nginx 取代的 `Server/go/internal/api/legal.go`，以及大量跨文件重复样板、内联测试替身与复制 `.agents/notes/` 的长篇散文注释占去过半行数。
3. **跨子系统隐式不变量破口**：通过 [formal/REPORT.md](../../../../formal/REPORT.md) 的 TLA+/Z3 机检发现 22 类源码反例，含 5 处 P0（`Server/go` 中继单协程永久死锁、App Store V2 证书链/事务/乱序复活缺陷、`SessionStore.aligning` 布尔栈反转、中继 8 MiB 读限误杀 10 MiB 合法帧、`Outbox` 瞬断永久死锁）。

## Decision

在独立分支 `campaign-100x-halve-verify` 上分阶段提交、逐项受控复测，保全部在役发货能力（Whale 5 个主 Tab、`WhaleWidgets`、`WhaleShare`、Protocol v1、`Server/go` 账号与中继、`discord/` 社区机器人）零退化：

- **RemoteKit 与 App 提速**：新增零依赖 UTF-8 字节解析器 [UTF8JSONParser.swift](../../../../ios/Sources/RemoteKit/UTF8JSONParser.swift) 替换 `JSONSerialization` 与全部 6 处热路径残留 `JSONDecoder`（另有 2 处低频冷路径 `ServiceAddress.swift` 单次探测与 `#if DEBUG` `ThreadFixture.swift` 未动；同时消除 11-23 遗留的 3 项整数/U+FEFF 分歧）；升级 [TranscriptBinaryCodec.swift](../../../../ios/Sources/RemoteKit/TranscriptBinaryCodec.swift)（`transcripts-v7.sqlite` + 预编译 `sqlite3_stmt` + `SQLITE_STATIC`，保留 `TranscriptItem: Codable` 公开契约）；引入 CoW `Extras` 盒与单调 `_eqToken` 短路、单趟 `TurnAnchors`、UTF-8 `SourceScan` 与 `ProseBlocks`、App 侧流式增量 Prose 切分与 `RosterMemo` / 大 Diff 合并。
- **Server/go 与 discord 提速**：`Server/go` 限流迁入内存固定窗口、`ReadJSON` 改 32 KiB 池化流式 UTF-16 早停（上限 `3 * 256 KiB + 1`）、`AppStoreVerify` 加 16 KiB Header 闸与 SHA-256 链 LRU、中继 `NextWriter` 零拷贝分片、单测进程级缓存 RSA-2048 密钥与 `t.Parallel()`；`discord/` 改单趟 `extractJson`、O(1) `Set` `StateStore`、并发只读 `provision.mjs`。
- **安全减半（-53.08%）**：退役历史根包 `MeasureKit`、6 个一次性脚本、失效 `Remote/UITests/`（同步 `xcodegen` 与 [Makefile](../../../../Makefile)）及死代码 `legal.go`；提取 `scripts/fixtures/lib/mock-bridge.mjs`、[AppGroupJSONStore.swift](../../../../ios/Sources/RemoteKit/AppGroupJSONStore.swift)、[netutil.go](../../../../Server/go/internal/netutil/netutil.go) 与共享测试替身；`discord/provision.mjs` 直读 [structure.json](../../../../discord/structure.json) 消除双源漂移；清理冗余散文注释。
- **反例全量修复**：在源码中关闭全部 32 项隐式不变量检出的反例（含 `PF-13` 实测捕获的 `AdaptiveLayout.boardLaneCount(.infinity)` SIGTRAP），每条配独立回归测试。

## Alternatives considered

- **硬凑所有微路径 100x**：落选。单次完整 4.1 MB UTF-8 DOM 构造（Apple M5 内存带宽下限 ~5–10 ms）、硬件优化 `raw DEFLATE`、单次 ECDSA P-256 验签（~18–25 µs）、APFS 原子 rename 与公网 RTT 均存在不可压缩物理下限；仅在算法/数据结构存在数量级空间的瓶颈上冲刺 10x–317x，不弱化语义。
- **通过砍在役主 Tab 功能达到 -50%**：落选。先完成非发货历史车道退役、跨模块去重、测试替身统一与散文注释收敛后，总代码已从 174,002 降至 81,646 行（-53.08%），无需裁剪任何在役用户功能。
- **直接覆盖 `main` 分支**：落选。全程在隔离 worktree 分支按里程碑验证提交，便于逐提交审阅与回滚。

## Consequences

- **全仓代码量**：174,002 -> **81,646 LOC（-92,356 / -53.08%）**（6 类代码扩展 `.swift/.go/.mjs/.js/.sh/.py`），其中严格生产代码 106,763 -> **56,005 LOC（-47.54%）**，测试/基准/形式化脚本 67,239 -> **25,641 LOC（-61.87%，含 `formal/z3/*.py` 488 LOC）**；若计入 `.tla/.cfg/.sql` 则为 174,217 -> **83,282 LOC（-52.20%）**。
- **实测核心提速（Apple M5 / Swift 6.4 release `-O` / Go arm64 / Node 26）**：
  - `Server/go`：`TakeRateLimit` 12,309 -> **38.75 ns/op（317.7x，0 alloc）**；`AppStoreVerify/chain200` 155.0 -> **1.51 µs（102.5x，内存 -16,494x）**；`ReadJSON/huge4m` 664.3 -> **23.8 µs（27.9x，内存 -1,919x）**；`NextWriterChunk` 内存 **-666x**；`go test -count=1 ./...` 墙钟 13.02s -> **1.30 s（10.0x）**。
  - `discord/`：`state-decide-5k (hit-end)` 6.47 -> **0.03 µs（240.5x）**；`model-extract-json (500 nested)` 1,234.4 -> **11.42 µs（108.1x）**；`provision-plan-mock` 1,145 -> **316.6 ms（3.6x）**。
  - `RemoteKit`：`turn-anchors-recompute` 0.0380 -> **0.0007 ms（54.3x）**；`equality-diff-scan` 0.0416 -> **0.0012 ms（34.7x，20k 20.0x）**；`launch-cache-board-read` 5.77 -> **0.30 ms（19.3x）**；`transcript-cache-roundtrip` 99.63 -> **6.19 ms（16.1x）**；`prose-streaming-growth` 12.31 -> **0.95 ms（13.0x）**；`inner-calls-17k` 0.343 -> **0.0325 ms（10.6x）**；`decode-frame` 114.57 -> **13.90 ms（8.2x）**。
- **边界与未证明项**：`Remote/App` 视图改动通过 `xcodebuild build`（iOS Simulator）与 `check-alignment.sh` 编译/守卫验证，未在真机 iPhone 17 上重拍 UI 截图（折叠屏 Duo 模拟器已停用）；`Remote/UITests` 退役后如需自动化 UI 回归需重新建立可用通道。
