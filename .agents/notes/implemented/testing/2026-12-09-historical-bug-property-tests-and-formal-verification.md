# Agent Note: 历史缺陷全量属性测试与 32 项隐式不变量形式化验证

Status: implemented

## Problem

全仓 846 次提交与 66 份 bug-fix 记录中沉淀了 244 次缺陷修复（含 153 条行为/协议/状态/存储/并发/安全/解析类缺陷），此前仅 3 处 `RemoteKitTests` 使用了无 shrinker 的种子随机测试，`Server/go` 与 `discord/` 为 0 属性测试；跨协议帧、Actor 重入、SQLite 事务与 Discord 并发回调中的隐式不变量缺乏机器可检验的证明或反例搜索。

## Decision

建立两层确定性、零重外部运行时依赖的验证体系：

1. **历史缺陷属性测试家族（`PF-01`..`PF-20`）**：
   - 将全量 244 条缺陷修复透明分账：91 条纯视觉/文案/注释/脚本/已撤回宣传片列账排除；152 条在役行为缺陷 100% 映射到 20 个确定性种子属性测试家族（`PF-21` 随根包 `MeasureKit` 退役）。
   - Swift 侧落地 [PropertyTestSupport.swift](../../../../ios/Tests/RemoteKitTests/PropertyTestSupport.swift)（`SplitMix64` + 整数/列表 delta-debugging shrinker）及 `PF-01`..`PF-13`（[PropertyTestsCore.swift](../../../../ios/Tests/RemoteKitTests/PropertyTestsCore.swift)、[PropertyTestsSyncAndCards.swift](../../../../ios/Tests/RemoteKitTests/PropertyTestsSyncAndCards.swift)、[PropertyTestsCodecAndLayout.swift](../../../../ios/Tests/RemoteKitTests/PropertyTestsCodecAndLayout.swift)），40 条测试总运行 48 ms；Go 侧落地 [property_test.go](../../../../Server/go/internal/api/property_test.go)、[netutil_test.go](../../../../Server/go/internal/netutil/netutil_test.go) 与 [regression_test.go](../../../../Server/go/internal/relay/regression_test.go)（`PF-14`..`PF-17`，过 `go test -race`）；Node 侧落地 [properties.test.mjs](../../../../discord/bot/test/properties.test.mjs) 与 [provision.properties.test.mjs](../../../../discord/test/provision.properties.test.mjs)（`PF-18`..`PF-20`）。
2. **形式化验证套件（[formal/REPORT.md](../../../../formal/REPORT.md) 与 [formal/run.sh](../../../../formal/run.sh)）**：
   - 使用 TLA+ TLC（5 个模块覆盖 20 项并发/状态机不变量，均附 `_current.cfg` 现网反例复现与 `_fixed.cfg` 修复版 0 错误穷尽证明）与 Python Z3 SMT（2 个脚本覆盖 15 项数值/帧界/策略不变量，共 41 项 SAT/UNSAT 检查；其中 `RK-03`/`RK-05`/`RK-11` 共 3 项由两套工具交叉验证，并集精确覆盖全部 32 项隐式不变量）。
   - 全部已确认源码反例已修复并写入 [FormalCounterexampleTests.swift](../../../../ios/Tests/RemoteKitTests/FormalCounterexampleTests.swift)、[regression_test.go](../../../../Server/go/internal/api/regression_test.go) 与 `discord/` 测试。

## Alternatives considered

- **引入第三方 SwiftCheck / rapid / fast-check 依赖**：落选。本仓（尤其 `Remote/` 与零依赖 Node 26 `discord/`）坚持零外部测试框架依赖；自写 ~100 行 `SplitMix64` + ddmin shrinker 足以保持完全确定性与毫秒级执行。
- **为 91 条纯 UI 像素/文案提交强写 1-to-1 伪属性测试**：落选。像素间距与文案措辞不存在通用状态不变量，透明列账排除更诚实且避免维护脆弱测试。
- **把 TLC jar 与 Z3 虚拟环境提交进仓库**：落选。工具链体积大且平台相关，仓库只保留纯文本 `.tla` / `.cfg` / `.py` 规约与 [formal/run.sh](../../../../formal/run.sh)，运行期按需使用本地 JDK + Z3。

## Consequences

- `cd Remote && xcrun swift test`：892 tests / 164 suites 全部通过（3.26 s，含 40 条 `PF-01`..`PF-13` 与 18 条 `FormalCounterexampleTests`）；`PF-13` 在落地当场即捕获了 `AdaptiveLayout.boardLaneCount(.infinity)` SIGTRAP 真缺陷并同步修复。
- `cd Server/go && go test -race -count=1 ./...`：全包 0 竞态通过；`node --test discord/test/ discord/bot/test/`：129/129 通过。
- `bash formal/run.sh`：32/32 隐式不变量机检全绿（20 条现网 TLC 反例复现 + 5 个修复版 TLC 穷尽证明 + 41 条 Z3 检查）。
