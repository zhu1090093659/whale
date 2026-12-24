# Agent Note: 粘贴、发送、丢弃这三件事用真触摸取证

Status: implemented

## Problem

这一轮新增的三条能力里，有两条的交付证据是"调同一个函数"而不是"按同一个控件"：粘贴通路靠 `-WhalePasteAct panel|field` 调 `pasteFromClipboard()`，发送与丢弃靠 `-WhaleSendAct` / `-WhaleDiscardAct` 调 `send()` 与 `discardQueuedRow()`。这证明的是函数能用，不是控件按得动——面板 Paste 行有没有被 `.disabled` 吃错、44pt 命中区够不够、长按菜单到底出不出「粘贴」，钩子一个都答不了。

而截图这条路在这台机器上是断的：XCTest 的 `XCUIScreen` 附件与 `simctl io screenshot` 在两个显示端口上都是纯黑（2006×2852 单一颜色），本机也没有 Simulator.app 窗口。所以"看截图说它对了"在这里不成立。

## Decision

ComposerUITests.swift (`Remote/UITests/ComposerUITests.swift`, retired) 新增 `ComposerGestureUITests` 七条用例，把 seed 与 touch 分开写死：

- 钩子只播种：`-WhalePaste <text|image|mixed>` 配 `-WhalePasteAct seed`——`seed` 不是钩子原有的两个动作值，所以它只把字节放进剪贴板，不执行粘贴；随后的粘贴是 XCUITest 的 `press(forDuration:)` 加系统菜单项点击。
- 被测动作一律 `tap()` / `press(forDuration:)`：面板 Paste 行、发送键、失败行的丢弃控件都是按下去的。整个文件里没有 `-WhaleSendAct`，也没有 `-WhaleDiscardAct`。
- 断言落在可访问性标识与 App/宿主日志上（chips 数、`field.value`、`rowCount`、`ACTION queued offline`、`offline queue discarded`），截图只作补充。
- 重连那条不自己拨号：App 先对着一个无人监听的端口入队，watcher 在 App 日志里看到 `queued offline` 才起宿主，之后是 App 自己的退避重连。宿主侧断言 `session.prompt` 只来一次且 requestId 与 App 日志相同——这条同时也是队列幂等设计的验收。
- runbook 写在类头注释里，逐条可照抄；fixture 与两个 watcher 落在 `Remote/build/`（与 `fixture_bridge.py` 同约定，被 `.gitignore` 的 `build/` 忽略）——它们是配方，不是 App 的一部分。

## Alternatives considered

- **继续用 DEBUG 钩子执行动作。** 更省事，但它证明的是函数可用，不是控件可用；本轮要的正是控件这一层。
- **拿 XCTest 截图当证据。** 这台机器上截出来是纯黑，判据读不出来；截了就等于没截。
- **新增一个 UI 测试源文件。** 工程的 `project.pbxproj` 逐文件列举，新增文件要动工程；用例写进既有文件即可。
- **让用例自己起宿主。** XCUITest 跑在模拟器里，起不了 Mac 进程;watcher 在 Mac 侧看日志起宿主，App 仍然是自己重连的。
- **等 `Queued.` 行出现再断言丢弃（用例 7 原写法）。** 宿主起得快时重连可能落在下一次 UI 查询之前把行转正——那是队列工作正常。改为断言 `Not sent.` 行：live 拒绝会撤回行、只留草稿，所以这行只可能来自被队列持有的条目。

## Consequences

- **Duo 这一侧的像素证据是没有的**，只有可访问性断言与日志；真机（devicectl 截图 1206×2622）有实像素截图。
- **用例 4-7 需要一次 seed 启动**（装、起宿主、`simctl launch` 播种名册、等 `aligned (open)`、终止、确认端口空），照类头 runbook 执行；watcher 脚本不进 git，与 fixture 同命。
- **真机跑 UI 用例会与 `make measure-device` 抢屏**：本轮真机有一次失败就是这个原因（元素树是 1099 行真名册），手机空闲后单跑通过。真机 UI 用例仍是可选证据，不是每轮门槛。
- 每条用例单跑一次即绿，没有做反复跑的稳定性统计。
