# Agent Note: 两把没有入口的一次性量具

Status: implemented

## Problem

`scripts/` 里曾有两支脚本，`git grep` 在 `scripts/` 之外零命中，也没有 Makefile 目标。下文引用的行号都是删除前的行号。

其一，`scripts/relay-cache-check.sh`（69 行）：量中继路径上静态资源的缓存头。它把三个常量都指向仓外的本机状态——`DIST` 默认 `/opt/homebrew/lib/node_modules/@deepseek-ai/dsh/node_modules/@deepseek-ai/dsh-web-frontend/dist`（:15），中继 id 从 `~/.dsh/remote-web-ui-registry/*.json` 读（:20-21），本地端口从正在跑的 `cloudflared` 命令行里抠（:22-23）。它量的是 dsh-web 前端产物经 Cloudflare 中继的 `cache-control` 与 `cf-cache-status`（:37-50），与仓里两个 Swift 包没有任何 import 关系；它给出的结论也没有落进任何文档（`git grep cf-cache-status -- docs/` 零命中）。

其二，`scripts/probe-delta.py`（105 行）：协议 v1 §15 增量应答的端到端探针。它要 python 的 `websockets` 与 `cryptography`（:13-17），仓里没有任何文档写这两个包怎么装；默认地址写死 `ws://127.0.0.1:58882/ios/v1`（:19）。

它也不是 2026-10-18 那份证据的产生者：提交 2efe145 的信息写「the probe that produced it」，但 `docs/evidence/2026-10-18-device-delta-run.md` 里的原文是 App 侧格式（:9-21 的 `t=+…s ACTION …` 行），而这个脚本打印的是 `list#1`、`list#2`、`jobs` 那一套（:86-103）。

同族的其它探针都有入口或文档读者：[scripts/ios-probe.mjs](../../../../scripts/ios-probe.mjs) 在 [Makefile](../../../../Makefile) :39（`probe` 目标），[scripts/probe-relay.mjs](../../../../scripts/probe-relay.mjs) 在 :44（`probe-relay` 目标），scripts/board-probe.mjs (`scripts/board-probe.mjs`, retired) 由 2026-10-17 的记录指名，scripts/composer-parity-e2e.mjs (`scripts/composer-parity-e2e.mjs`, retired) 由 [docs/protocol-v1.md](../../../../docs/protocol-v1.md) :404 指名，scripts/deep-history-probe.mjs (`scripts/deep-history-probe.mjs`, retired) 由同文件 :929 指名。

代价：174 行不能按文档跑起来的维护面停在仓里。每个新读者都要先花一次全仓 `git grep` 证明它们没有调用者，而 probe-delta.py 的依赖在任何一台装了本仓其它工具的机器上都不成立（两个第三方 python 包未进任何清单）。

归属者：`scripts/` 的入口清单归 [Makefile](../../../../Makefile) 与 [docs/protocol-v1.md](../../../../docs/protocol-v1.md)；这两个文件此前没有任何决策记录拥有它们，本轮也没有记录被取代。

## Decision

- 两个文件删除：`scripts/relay-cache-check.sh` 与 `scripts/probe-delta.py`。
- 明确放弃的能力：中继缓存头的对照量具（`cache-control` 与 `cf-cache-status` 的 before/after 对比）；仓内可直接跑的 §15 增量端到端探针（ES256 配对握手加 `session.list since` 加 `jobs.list` 一次跑完）。
- 不动的东西：协议 v1 的 delta 承诺本身（冻结契约）与它的客户端测试；docs/protocol-v1.md 指名的 composer-parity-e2e.mjs 与 deep-history-probe.mjs 也保持原样，本轮没有改动 `scripts/` 里其它任何文件。

## Alternatives considered

- **把 relay-cache-check.sh 挂进 Makefile**：[Makefile](../../../../Makefile) :1 写明每条命令只包装仓里已有的工具；这个脚本的常量落在另一个项目的安装路径与运行态上（cloudflared 进程、插件注册表），挂进来会让本仓的入口依赖别人的本机状态。落选。
- **把 probe-delta.py 按 probe-relay 的方式挂成 make 目标**：同族四个探针都是零依赖 node 脚本，为一个量具引入 python 第三方依赖（且未在任何文档写明安装）不划算。落选。
- **保留 probe-delta.py 当作 §15 的可复算证据**：证据已经冻结在 docs/evidence/2026-10-18-device-delta-run.md，而且那不是它打印的日志；delta 行为另有客户端测试与真机日志覆盖。落选。
- **只删 probe-delta.py，留 relay-cache-check.sh**：两者都是零入口，留一个还要每次证明它没人调；relay-cache 的常量指向仓外，留着更容易让人以为它与本仓构建有关。落选。

## Consequences

- 现状：两个文件不存在；`grep -rn 'relay-cache\|probe-delta' . --include='*.md' --include='*.sh' --include='*.py' --include='Makefile'` 除本记录外零命中。本记录按记录契约点名它们，是这条 grep 唯一的例外；两个名字在此以代码片段而不是相对链接出现，所以结构校验不会去要求那两个路径存在。
- 结构校验通过（`make structure` → `bash scripts/check-structure.sh`）：这两个文件不在 `REQUIRED_FILES`（[scripts/check-structure.sh](../../../../scripts/check-structure.sh) :25-47），手写文档的相对链接无断链。
- [docs/protocol-v1.md](../../../../docs/protocol-v1.md) 与 `docs/evidence/2026-10-18-device-delta-run.md` 一字未改：冻结契约与已验收证据不重写。
- 将来若要在仓内复算一次「delta 应答比 reset 小两个数量级」，得重写一次 ES256 配对握手，约 40 行。这是删掉量具的真实代价。
- 删的是量具不是契约：docs/protocol-v1.md 里 delta 的承诺与客户端测试都不动，所以这次删除不改变任何上线行为。
- relay-cache 那次判断的结论没有落在任何文档里，因此删掉它不丢失已验收证据；反过来说，将来要复核中继缓存就得从零再写一次。
- 未证明：`make check` 的完整三条腿没有整体跑（本轮可用的结构校验只有一次，结构腿跑过并通过；`Remote/RemoteKitTests` 与对齐守卫与这次删除仓外量具无关，未跑）。这两支脚本在删除前也没有被本轮跑过一次——它们是零入口量具，本轮只以「全仓零命中 + 不在 Makefile 与 REQUIRED_FILES 里」判定无人调用。
- 明确未做：`.agents/notes/implemented/process/2026-10-16-make-and-structure-gate.md` :11 那句脚本清单（「6 个脚本…中继缓存对照…」）不随这次删除更新。同一句里「一次性体检」「真机测量」两项已被并行会话的删除变成过去式，只改我这一项会留下一条自相矛盾的清单，超出本次改动边界。
