# Agent Note: 调试与验收只用真机

Status: implemented

## Problem

模拟器一直是默认调试目标：[Remote/README.md](../../../../ios/README.md) 的 Build 段先给模拟器命令，UI 用例的头注释先给 `platform=iOS Simulator` 的 runbook，`docs/` 里的验收证据也大半出自 `Wordbook Demo`。它慢，而且结论本来就要打折——[一条已否决的修复](../../rejected/bug-fix/2026-10-17-hold-the-chosen-turn-while-streaming.md)记着模拟器全绿、真机整片白屏。

真机链路过去被认为不完整，卡在两条：截图没有服务（`idevicescreenshot` 报 screenshotr 不可用，真机渲染只能靠 `XCTAttachment`，见[思考窗口那条记录](../feature/2026-10-19-live-thought-window.md)），以及日志不好取。2026-10-19 实测这两条都不再成立：`xcrun devicectl device capture screenshot --device 00008150-001C225C3EBB401C --destination x.png` 出 1206×2622 的 PNG；`xcrun devicectl device process launch --console` 直接把日志打到 stdout；XCTest runner 已在设备上，UI 用例可在真机跑（[那条记录](../testing/2026-10-19-real-device-xctest-readiness.md)）。用户据此要求：只用真机，模拟器太慢。

## Decision

真机（iPhone 17，`00008150-001C225C3EBB401C`）是唯一调试与验收目标。[AGENTS.md](../../../../AGENTS.md) 新增「调试与验收只在真机」一节：不得启动 `Wordbook Demo`、不得新建模拟器，并给出真机三步（装包、带 console 启动、截图）与 UI 用例入口。

同一次变更里把以模拟器为主的现役命令改掉：Remote/README.md 的 Build 段只留 Device 并补装包一行，启动示例改 `devicectl device process launch --console`，取日志不再用 `simctl get_app_container`；TurnsHistoryUITests.swift (`Remote/UITests/TurnsHistoryUITests.swift`, retired) 的头注释删掉模拟器 runbook（它是 AGENTS.md 指定的命令出处）。

没动的两处：`Remote/UITests/SubagentReturnUITests.swift` 与 `Remote/UITests/AuditRegressionUITests.swift` 由另一并发会话正在写、尚未提交，本轮不碰它们的任何一行；那两份头注释里的模拟器 runbook 随各自提交收敛。

## Alternatives considered

- **真机优先，模拟器留给窄屏类证据**：落选。设备是 402pt 屏，做不出 375pt 布局证据（[2026-10-19 UI 审计](../../../../docs/ui-audit-2026-10-19.md)第 41 行记着本机唯一设备就是 402pt），留这条缝等于每轮都能滑回模拟器；用户明确选了彻底禁掉，窄屏问题改为留白或问人。
- **只改 AGENTS.md，别的文档不动**：落选。README 的 Build 段与两个 UI 用例头注释是现役命令，留着就是在教一条被禁的路径；同一个事实两个口径必然漂移。
- **把 `docs/` 里的模拟器命令一并改掉**：落选。`docs/` 是冻结历史与已验收证据，规则要求原地不动；那些命令记的是当时怎么跑，不是现在该怎么跑。

## Consequences

- 375pt 一类窄屏布局不再有证据通道：写进「未证明」，或来问用户。
- 装包、启动、日志、截图、UI 用例都在设备上闭环；`make measure-device` 与 `scripts/install-on-device.sh` 本来就是真机通道，不受影响。
- 已知债：`SubagentReturnUITests.swift` 与 `AuditRegressionUITests.swift` 的头注释里仍是模拟器 runbook（并发会话持有），`Remote/UITests/` 与 `Remote/App/` 里其余以模拟器口径写的**说明性注释**是设计理由不是命令——都随各自文件下次改动收敛；`docs/` 里的模拟器字样保持原样。
- 模拟器已物理删除（2026-10-19，用户明确要求）：设备 `F33B4199-…` 占 6.6 GB，运行时 `C11FA3D3-E02B-4DDD-A5AF-947FD7DA8ADE`（iOS 27.0 - 24A434）是 7.5 GB 的磁盘镜像；删除后 `xcrun simctl list devices` 与 `list runtimes` 均为空，`~/Library/Developer/CoreSimulator` 从 6.6 GB 降到 4 KB，`/Library/Developer/CoreSimulator` 从 16 GB 降到 5 MB。重建模拟器或重下运行时按规则需用户明确授权。
- `xcrun simctl` 在本仓不再是可用工具；`Wordbook Demo`（`F33B4199-BBA4-429C-961F-037FA0BD038D`）只作历史标识符出现。
