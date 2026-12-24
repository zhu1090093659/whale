# Agent Note: 真机已备 XCTest，写进仓库指令

Status: implemented

## Problem

[AGENTS.md](../../../../AGENTS.md) 只有十六行：两个 Swift 包各是什么、决策记录规则、"make help 是唯一入口"。它对"测试能在哪跑"一个字都没有，于是每次会话都要重新查一遍：真机能不能跑 UI 用例、命令与参数在哪、`TEST_RUNNER_*` 到底送不送得进去。这些知识散在 TurnsHistoryUITests.swift (`Remote/UITests/TurnsHistoryUITests.swift`, retired) 的头注释、[ui-audit-2026-10-19.md](../../../../docs/ui-audit-2026-10-19.md) 第 7 节与 [protocol-v1.md](../../../../docs/protocol-v1.md) 的真机证据里，翻得到，但要先知道去翻。

真机侧的事实已经变了：iPhone 17（`00008150-001C225C3EBB401C`）上装着 `dev.dsh.WhaleUITests.xctrunner`（`WhaleUITests-Runner`），XCTest runner 就位。2026-10-19 用 `xcrun devicectl device info apps --device 00008150-001C225C3EBB401C` 列出，同屏还有 `WebDriverAgentRunner-Runner` 与 App 本体 `dev.dsh.Whale`。真机跑通 UI 用例的旧证据是 protocol-v1 里那条真机 9 turns 的回合翻页。

## Decision

[AGENTS.md](../../../../AGENTS.md) 增加一节"真机已备 XCTest"，只记三件事：runner 装在哪台机器上（含 UDID）、`xcodebuild test -destination 'platform=iOS,id=…'` 可直接跑、`TEST_RUNNER_*` 送不进 runner 这条已知坑。命令、参数与附件导出的正文仍归 TurnsHistoryUITests.swift (`Remote/UITests/TurnsHistoryUITests.swift`, retired) 头注释与 [Remote/README.md](../../../../ios/README.md)，AGENTS.md 只给指针。

同时写明：真机 UI 运行是**可选证据**，不升级为验收门槛。

## Alternatives considered

- **把完整 `xcodebuild test` 命令抄进 AGENTS.md**：落选。同一命令会在 AGENTS.md、UITest 头注释、Remote/README.md 三处各有一份，改参数时必然漏掉一处；本仓既有口径是一个事实只有一个家。
- **把"改 UI 必须真机跑 UI 测试"写成验收要求**：落选。成本是一轮真机装机加整套 UI 用例；而 [ui-audit-2026-10-19.md](../../../../docs/ui-audit-2026-10-19.md) 第 7 节记着 `TaskBoardUITests` 的失败来自数据漂移、`ComposerUITests` 整套落在同一个 `wait()`，这类红不是 UI 缺陷，设成门槛只会训练出"红着交付"。
- **什么都不写，让每次会话自己发现**：落选。发现成本落在每一次会话上，且容易退化成再问用户一遍。

## Consequences

- AGENTS.md 多一节；`make structure` 的链接检查覆盖到它的两条相对链接。
- 真机 UI 测试仍是**可选证据**：想升级为门槛得另开一条记录并给出成本论证。模拟器已不是调试目标，见[只用真机那条记录](../process/2026-10-19-device-only-debugging.md)。
- `TEST_RUNNER_*` 的绕法（把值注入 `xctestrun` 的 `EnvironmentVariables` 再 `test-without-building`）有了统一去处，但本身仍未脚本化，需要时按 ui-audit 第 7 节手做。
