# Agent Note: 真机探测 App 的两个脚本没有入口

Status: implemented

## Problem

把根包探测 App（`dev.dsh.TailscaleMeasure`）装到真机上，曾经有三条并行写法，其中只有两条有读者：

1. [docs/measurement-protocol.md](../../../../docs/measurement-protocol.md) §2 Step 1 的行内命令，人侧协议的主路径；
2. scripts/install-on-device.sh (`scripts/install-on-device.sh`, retired)，同一件事参数化，被该文档 :105 指名；
3. `scripts/preflight.sh`（100 行）与 `scripts/measure-on-device.sh`（61 行）这一对。本记录落地时它们已被删除，下面引用的行号都是删除前的行号。

第三对只互相指：preflight.sh 的 :87 与 :92 让人「跑 ./scripts/measure-on-device.sh」，measure-on-device.sh 的 :23 与 :40 又让人「跑 ./scripts/preflight.sh」。这个环外没有任何入口——`git grep -i preflight` 与 `git grep -i measure-on-device` 在 `scripts/` 之外零命中；[Makefile](../../../../Makefile) 里出现的脚本入口只有 structure、alignment、probe、probe-relay、measure-device 五条；[scripts/check-structure.sh](../../../../scripts/check-structure.sh) 的 `REQUIRED_FILES` 也不列它们。

代价有两笔。其一，同一组事实在文档 §1、install-on-device.sh 与这一对脚本里各存一份，而且已经对不上：这一对把产物钉在 `build/DerivedDataSigned`，而 install-on-device.sh 与文档 §2 Step 1 的回退路径写的是 `build/DerivedData`。其二，这一对里真正严格的判断——devicectl 看不见设备就停、在册但状态 unavailable 也停，否则只会拿到一个 CoreDevice 4016——只存在于这两个脚本里；install-on-device.sh 当时只是把设备列表打出来。

归属者：人侧协议归 docs/measurement-protocol.md，装机脚本归 scripts/install-on-device.sh。这两个文件此前没有任何决策记录拥有它们，本轮也没有记录被取代。

## Decision

- `scripts/preflight.sh` 与 `scripts/measure-on-device.sh` 删除。人侧装机入口只剩文档 §2 Step 1 的行内命令与 install-on-device.sh 两条。
- 两道守卫都搬进 scripts/install-on-device.sh (`scripts/install-on-device.sh`, retired)，都在动手构建之前，都以 1 退出：其一，`xcrun devicectl list devices` 里根本没有这个 UDID 时，stderr 说明 devicectl 看不见它，并给出插线、信任此电脑、输锁屏密码的指引；其二，设备在册但状态列含 `unavailable` 时，打印 devicectl 报的那一行与四项指引（插线、解锁、信任此电脑、开发者模式）。两条都指回[文档](../../../../docs/measurement-protocol.md) §1.4 的前置条件清单。守卫按该脚本自己的排版与变量名重写（`==>` 前缀、两空格缩进、`DEV_LINE`、英文），不是从另一个脚本整段搬上下文。
- install-on-device.sh 的构建、签名、安装与启动流程一字未改：仍是 `xcodebuild` 带 `TEAM` 与 `-allowProvisioningUpdates` 产 `build/DerivedData`，再 `devicectl device install app`，`LAUNCH=1` 时 `--console` 启动。「换机或换 team 重新签名」这条路径的覆盖范围不变。
- [docs/measurement-protocol.md](../../../../docs/measurement-protocol.md) 原地未动：它从未引用这两个脚本，主路径 :105 只指 install-on-device.sh，所以这次删除不留断链。

## Alternatives considered

- **把两个脚本挂进 Makefile 或写进文档**：入口问题解决了，但 install-on-device.sh 已经在做同一件 install 加 launch，多挂一个入口等于把同一件事的第二份脚本变成官方入口；preflight 的五段检查又正是文档 §1 的文字版，挂回去是把文档再抄一遍到 shell。落选：不减少维护面，只是把无入口换成双入口。
- **只删 preflight.sh，留 measure-on-device.sh**：measure-on-device.sh 自己不构建，产物写死在 `build/DerivedDataSigned`，缺产物时它只说一句「找不到产物」并把体检推给 preflight.sh；拆掉一半，留下的一半在缺产物时指向一个不存在的脚本。落选。
- **反向收口：删 install-on-device.sh，只留这一对**：install-on-device.sh 是文档唯一指名的脚本，而且只有它覆盖「换机或换 team 重新签名」这条路径；这一对不构建，依赖一个只有它们自己会产出的 DerivedDataSigned 目录。落选。
- **把 unavailable 守卫抽成两个脚本共用的 helper**：为一条守卫引入第三个文件，同时保留两个入口。落选：比把守卫搬进 install-on-device.sh 多一个文件。

## Consequences

- 现状：两个脚本不存在；`git grep -i 'preflight\|measure-on-device'` 除本记录外全仓零命中（`scripts/probe-relay.mjs` 与 `scripts/deep-history-probe.mjs` 里的 preflight 是 TLS 预检，与这两个脚本无关，保留）。本记录按记录契约点名它们，是这条 grep 唯一的例外。
- `bash -n scripts/install-on-device.sh` 通过；`make structure` 通过：`REQUIRED_FILES` 不含这两个文件，手写文档的相对链接无断链。文档 §2 Step 1 的命令一字未改——本轮没有动过那份文档的任何一行。
- 失去一键环境体检：Tailscale 是否装了、是否登录、Mac 的 tailnet IP、8080 端口有没有监听、签名产物能否过 `codesign --verify`。这些事实仍逐条写在文档 §1.1-§1.5 与 §5 清单里，只是不再有一个脚本把它们合成一次判定与一张 blocker 清单。「照着文档做但装不上」的排查现在从 §1 的几条自查开始，而不是从一个脚本给出的清单开始。
- `codesign --verify` 没有替代物：产物被改动或 profile 过期时，install-on-device.sh 只会在安装阶段以一个 CoreDevice 错误失败。
- 探测 App 的「一条命令装好并抓 console」便捷路径没有等价物：文档主路径要人自己贴 §2 Step 1 的三条命令，install-on-device.sh 要 `TEAM` 且会重新构建。
- 未证明：install-on-device.sh 本轮没有真跑（要设备与签名凭据，且真跑会重建产物）；两道守卫只经过 `bash -n`、一次把 `xcrun` 换成桩的三例隔离验证（设备不可见 → 退出码 1 并打印插线指引；unavailable → 退出码 1 并打印四项指引；connected → 放行继续构建），以及人工审读，没有一条来自真实设备的失败输出。这两个脚本是只读诊断，删掉不改变 App 行为与构建——影响面在人的操作路径上。
