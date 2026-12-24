# Agent Note: AGENTS.md 不再抄一份 Duo 车道命令

Status: proposed

## Problem

[AGENTS.md](../../../../AGENTS.md) :31-41 抄了整段 Duo 车道的构建与配对命令：`xcrun simctl create`、`simctl boot`、`xcodebuild -project Whale`、`simctl install`、`curl ... /remote-bridge/pair/token`、`simctl launch`。同一套命令在 [Remote/README.md](../../../../ios/README.md) 的 Build 段（:77-87 起）已经有一份，而 AGENTS.md :17 自己就写着「构建命令归 Remote/README.md 的 Build 段」。两份命令必然分叉，已经分叉的迹象有三处：

1. **:32 是一条今天不该跑的步骤**：`simctl create Duo` 会新建一台模拟器并产出一个新 UDID，紧接着 :33 却用固定的 `7FF35C34-5E51-40DF-8A6D-A5B52CE8C477`。照着抄的下一个人会先建一台多余的机器，而本仓的常设规则是「不自行新建模拟器」。那条 create 曾是 2026-10-22 建机时的真实步骤，但它不是每次构建的步骤。
2. **:15 的允许清单是过期快照**：它写「除了这三台（`iPhone 17`、`Duo`、Xcode 自带的 `iPhone Duo`）之外不自行新建」，而实盘 `xcrun simctl list devices available` 里只有 `Duo (7FF35C34…)` 一台 iOS 设备（另有若干 watchOS 设备）；`iPhone 17` 是真机不是模拟器，`iPhone Duo` 不在可用列表里。
3. **:12 与 :27 自相矛盾**：:12 说「窄屏回归、安装、UI 用例、截图默认落这台（真机）」，:27 说「真机是 402pt 屏，做不出 375pt 一类窄屏证据」。

## Proposal

把 AGENTS.md 收回到它唯一该拥有的东西——两条 lane 各证明什么、设备事实、以及踩过的坑——命令归 Remote/README：

1. 删掉 :31-41 的命令代码块，换成一句「Duo 车道的完整链路见 Remote/README 的 Build 段」，并在那段补一行 `simctl boot` / `install` / `launch` 的指路（今天 README 的 Duo 段落只写了构建设置，没写安装与启动）。
2. 删掉 `simctl create` 一行；机已存在，`boot` 即可。历史（这台机器是哪天、经谁授权建的）留在决策记录里，不留在操作段。
3. 把台数清单改成与实盘一致的表述：不枚举「三台」，改写成「`simctl list` 里已有的设备，外加这一台必须存在的 Duo」，并保留「要新设备先停下问」这条规则本身。
4. 修 :12 与 :27 的矛盾：窄屏证据这条 lane 明确写成「做不出来，写进未证明或来问」，不要在真机那一条里写「窄屏回归」。

留在 AGENTS.md 的是实测事实：402pt、Duo 内屏与外屏两个显示端口及其常出现的像素尺寸、内屏有时截出全黑改用 Device Hub 的 Screenshot 按钮、`devicectl capture screenshot` 出 1206×2622、XCTest runner 已在设备上、模拟器目标不能加 `CODE_SIGNING_ALLOWED=NO` 否则读不到 Keychain、`TEST_RUNNER_*` 送不进 runner。

## Alternatives considered

- **两份都留，加一句「以 README 为准」**：下一轮构建命令一变，两份还是分叉；AGENTS.md 是每个 agent 每次都会读的文件，留一份副本等于每天读一次过期事实。
- **只删 `simctl create` 一行，其余照旧**：这条是危险的一条，但命令副本本身也是维护成本，且 :15 的清单已经与实盘不符。
- **把命令都搬进 AGENTS.md、README 只留指针**：Build 段是构建的家，里面还有签名、App Group 标识符、`make bench-ui` 等同一主题的内容，把命令搬走会把那个家拆成两半。
- **连 Device Hub 截图这类坑一起搬进 README**：那些是判据与实测事实，属于 AGENTS.md，搬走会让 README 变成第二个 AGENTS.md。

## Acceptance criteria

- `grep -n 'xcodebuild -project Whale\|simctl create' AGENTS.md` 为 0。
- AGENTS.md 仍能独立回答四件事：折叠形态用什么验、截图怎么出（含内屏全黑）、375pt 怎么办、runner 是否已在设备上。
- `make structure` 绿；Remote/README 的 Build 段能独立跑通一条 Duo 车道（本轮不跑构建，由门禁验证）。

## Risks

- 读者要多跳一次链接。这是刻意换来的：命令只有一个家。
- 「内屏有时截出全黑」这类坑如果搬错位置会丢——所以它们明确留在 AGENTS.md，不随命令一起走。
- AGENTS.md 是本仓的门禁级规则文件，改成指针后若 Remote/README 的 Build 段本身过期，就没有第二处可以对照。这项风险由「只有一个家」承担，靠 Remote/README 自己的验收兜。
