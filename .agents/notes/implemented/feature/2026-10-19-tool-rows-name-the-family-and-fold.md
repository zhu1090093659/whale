# Agent Note: 工具行改称工具族名称，并默认折叠

Status: implemented

## Problem

手机上的工具卡片头直接写 harness 的标识符：`bash`、`run_code`、`read_image`、`str_replace_editor`。桌面版的同一行写的是人话——"运行命令 · Show edited test tail"、"编辑 · Remote/UITests/SessionHeaderUITests.swift"，也就是**先用一个词说清这是什么工具，再一句说清它在做什么**。手机的卡头只有后半句，前半句是模型的工具箱内部命名。

折叠规则也是旧的：`expandedByHand ?? (card.status == .running)`，运行中展开、结束后收起。长回合里每张卡先自己张开、结算时又自己收起，屏幕一直在动；用户的判断是"每一个工具都默认折叠"。

## Decision

- **工具族取代标识符**（`RemoteKit/ToolKind.swift`）：tool name → 15 个族（command / code / read / readImage / edit / write / search / findFiles / webSearch / question / todos / skill / subagent / image）+ `other`，每族给一个可读标签和一个 SF Symbol。`ToolCard.kind` 与 `ToolCard.title` 由 `name` 现算，**不进 Codable**：已落盘的卡片照旧解码，标签永远只有一个真相。
- **没登记的工具保留自己的名字**（`title` 在 `kind == .other` 时回落到 `name`），不写成 "Tool"：一个认不出来的工具，真名比假标签有用。
- **默认全折叠**（`ToolCardView`）：`expandedByHand ?? false`，运行中也一样，运行状态由卡头那个 spinner 表达。`ToolCardView` 里那份重复的 name→symbol switch 一并删掉，符号改由 `card.kind.symbol` 给。
- **shell 族摘要优先取模型自己写的 `description`**，没有才回落到命令首行。桌面版那行 "Show edited test tail" 就是 `description`，而命令本身（`tail -40 …`）是展开后才看的机制。

## Alternatives considered

- **中文标签**（对齐桌面版截图里的"编辑 / 运行命令 / 读取图片"）：用户在本轮明确放弃，理由是这个 App 的界面文案目前全是英文，工具行单独中文化是新的视觉债。真要中文化就整包一起做。
- **保留"运行中展开、结束后折叠"**：用户明确选了全折叠；除了跟随桌面版，还因为自动展开再自动收起在长回合里是屏幕抖动而不是信息。
- **把族标签存进 `ToolCard`**：缓存里已有的卡片需要迁移，而标签只是 `name` 的纯函数，存下来等于制造第二个真相。
- **按工具逐个维护一份标签表（presenter 里各写各的）**：11 个 presenter 会各自长出一个 `label` 字段，测试也只能逐条断言字符串。族是枚举，测试可以断言"每个有 presenter 的工具都有族"这条不变量。

## Consequences

- `cd Remote && xcrun swift test`：524 条全过（含新增 4 条：族标签逐项、未知工具保留真名、每个 presenter 都有族、shell 摘要优先 `description`）。`ask_user_question` 的"打开被关掉的问题"入口仍按原始 name 判断，未受影响。
- 新增 `Remote/UITests/ToolRowUITests.swift`（`xcodegen generate` 已把它写进 `Whale.xcodeproj`，pbxproj +4 行）：用录制的探针线程（`-WhaleThread 1`）断言行文字是 "Code" + 模型那句描述、body 在点击前不存在、点击后出现，并断言没有一行以 `run_code` 命名。模拟器 `Wordbook Demo`（`F33B4199-BBA4-429C-961F-037FA0BD038D`）通过，14.469 s。
- 渲染核对（同一台模拟器、DEBUG 构建）：父会话那行是 `[terminal] Code  Snapshot session…minimal subagent  >`，子线程里那行是 `Code  Echo probe to…port to parent  >`，两行都是折叠态。
- **"运行中也折叠"只有代码层证据**：录制线程里没有停在 running 的调用，UI 用例覆盖的是结算后的行；两种状态走的是同一个 `expandedByHand ?? false`，但没有专门跑一次运行中的渲染。
- **未做**：桌面版卡头右侧的体积标注（"1KB"）与"连续工具调用的组标题"仍未搬，与上一轮记录的范围一致；深色外观与辅助字体极限尺寸没有单独截图。
