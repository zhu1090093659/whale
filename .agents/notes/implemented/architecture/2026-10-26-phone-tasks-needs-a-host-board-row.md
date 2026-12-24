# Agent Note: 手机的 Tasks 卡在两处：一行 insert，和桥的一句 hello

Status: implemented

## Problem

2026-10-26：手机 Whale 的 Tasks 页一个任务也加载不到，而宿主机上 `~/.dsh/task-board/ledger-v2.json` 里有 362 个任务。
真机 hello 的能力清单里没有 `board.v1`，而 App 只认这一个能力名（`Remote/Sources/RemoteKit/ProtocolV1.swift` 的 `boardCapability`）。

## 核实（一）：声明 board.v1 的插件从来没有被挂载

- 声明它的是 `@linxin666/dsh-task-board-remote`：两个座位（桥的 `remoteBridge`、看板的 `taskBoard`）都在时才
  `registerMethods({ capability: 'board.v1' })`。
- 该包装着但从未被挂载：desktop profile 的 `cordis.patch.yml` 里没有它的行，五个历史备份里
  `grep task-board-remote` 出现次数全是 0，与当天的连通性改动无关。
- 两个座位都在：宿主上 `GET /api/task-board` 返回 401 而不是 404，说明任务板宿主半是挂着的。

## 核实（二）：挂载之后仍然不够——桥不公告扩展能力

第一处修掉、宿主重启后，真机 hello 里依旧没有 `board.v1`。给插件构建产物加临时探针（已还原）后，
宿主启动的写盘日志依次出现 `apply-entry` / `inject-bridge-fired` / `seat=ok` / `registered-board-v1`：
**插件已经挂载并注册成功**。

问题在桥：`dsh-remote-bridge/src/core/connection.ts` 的 hello 直接回 `[...SERVED_CAPABILITIES]`，
而那是 `protocol.ts` 里的静态只读数组，桥全包对 `board.v1` 零命中。插件注册了，桥却不公告，
手机只能判定这宿主不支持 Tasks。

## Decision

两处各修一处，都不在 App 侧：

1. **让行存在且被信任**：把 `@linxin666/dsh-task-board-remote` 纳入家族聚合包
   （dsh-web `packages/dsh-web-all/aggregate.yml` 的 `patchFrom` 与 `deps`，紧跟 `../dsh-remote-bridge`）。
2. **让桥公告它**：`RemoteBridgeRegistry` 新增只读 `capabilities()`，hello 改成注册表能力与
   `SERVED_CAPABILITIES` 的并集，每条连接每次现算；协议自己的名字保持原顺序在前，扩展名按字典序追加、重名一次。

## Alternatives considered

- **把 `board.v1` 写进 `SERVED_CAPABILITIES` 常量**：最省事也最坏。桥不是这个能力的作者；写进常量后，
  没挂看板插件的宿主也会公告 `board.v1`，而 `board.snapshot` 会回 unknown-method——能力清单唯一不能说的一种谎。
  每加一个插件面还要再改一次常量，正是这道扩展缝要反对的耦合。
- **profile 里的顶层 `- id:` 行**：只按 id 合并既有行、不新建行。隔离 home 的 `dsh --dump-config` 实测：
  `- insert:` 块出 id+name 两行，顶层写法一行也不出。
- **靠 profile 的独立行挂在 profile 层**：行会被宿主的版本兼容闸按下（`Exact-version exemption: not active`），
  插件页看不到它、用户也点不到豁免；家族聚合行才是这一族的一致归属。
- **把并集缓存成进程级常量**：后注册的扩展会被永久漏掉，hello 是每连接一次的事实来源。

## Consequences

- 端到端已验证（真机 iPhone 17，中继路径）：hello 帧的 `capabilities` 末尾出现 `board.v1`，随后
  `ACTION board.snapshot (since) -> mode=reset rows=363, 2993140B in 1339ms; revision 3659` 与
  `board.changed 3659`——手机上的 Tasks 第一次是**宿主数据**而不是磁盘缓存。
- 任何想给手机提供 Tasks 的 profile 都要有这一行；漏了它的症状是 Tasks 全空且 hello 里没有 `board.v1`，
  这个组合本身就是判据，不必先怀疑网络或配对。
- 能力公告现在是通用的：任何插件方法表门控的能力都会出现在 hello 里，与协议自身能力去重合并。
- patch 与 bundle 都不支持热生效：`dsh-hmr` 的文件监听不触发 recompose、plugin-manager 直写被鉴权挡住，
  只能重启宿主。
