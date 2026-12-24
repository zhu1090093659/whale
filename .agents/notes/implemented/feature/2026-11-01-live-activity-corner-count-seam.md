# Agent Note: 实况卡角的计数行也开了取词接缝，Widget 用查表拼中文

Status: implemented

## Problem

锁屏实况卡在两张以上会话时，卡角画一行计数：`3 running · 1 waiting`。这一行由
[SessionActivityLockCard.swift](../../../../ios/Sources/RemoteKit/SessionActivityLockCard.swift)
里的 `SessionActivityLockFacts` 代入数字后交给 `Corner.count(line:)`，绘制点 `SessionActivityLockBody`
（同在套件里）直接 `Text(line)`——于是中文环境里这一行永远英文，而它旁边的行名、空态句、按钮词，以及上一轮
开的四个 phase 词都已经走表（见
[2026-11-01-live-activity-phase-word-seam.md](2026-11-01-live-activity-phase-word-seam.md)
与其引用的
[2026-11-02-chinese-localization-by-runtime-key.md](2026-11-02-chinese-localization-by-runtime-key.md)）。
那条记录末尾的「已知未处理」写的正是这一行。

这一行和那四个 phase 词有一处不同：它插值了两个数字，所以没有整句 key 可查——`2 running · 1 waiting` 与
`3 running · 2 waiting` 是两张表都装不下的。Widget 侧不能把套件交来的成品句拿去查表，只能自己用两个数
拼；[WhaleCopy.swift](../../../../ios/Widgets/WhaleCopy.swift) 的
`cornerCount(running:waiting:)` 上一轮已经是这个拼法（当时服务于 VoiceOver），缺的只是「把两个数交给绘制
进程」的那道缝。

## Decision

1. **跨过接缝的是两个数，不是句子。** 新增
   [SessionActivityCountLine.swift](../../../../ios/Sources/RemoteKit/SessionActivityCountLine.swift)：
   `SessionActivityCounts`（`running` / `waiting`）、
   `SessionActivityCountLookup = @Sendable (SessionActivityCounts) -> String`、
   `SessionActivityCountLines.english`（套件今天的英文，也是默认值）。形状与 `SessionPhaseWord` /
   `SessionPhaseLookup` / `SessionPhaseWords.english` 一一对应。
2. **阈值与两个数都留在套件。** `SessionActivityLockFacts.init` 新增
   `countLine: @escaping SessionActivityCountLookup = SessionActivityCountLines.english`，但 lookup 只在
   两件事定下来之后才被问：`running >= 2`（这张卡到底有没有计数行，没有就把角让给系统计时器），以及
   waiting 数（行的 waiting 相位 + 卡片自身相位作地板）。这两条规则从旧的 `countLine(running:waiting:)`
   里拆出 `counts(running:waiting:) -> SessionActivityCounts?`，绘制进程拿不到「不该有的数字」，也交不出
   空行。
3. **旧拼法原样保留。** `countLine(running:waiting:)` 仍在（`running < 2` 返回空串），改为委托
   `SessionActivityCountLines.english`——默认路径逐字等于改动前，既有调用点与既有测试一条都没改。
4. **Widget 注入自己的表。**
   [SessionActivityWidget.swift](../../../../ios/Widgets/SessionActivityWidget.swift) 的卡片现在传
   `countLine: WhaleCopy.cornerLine`；`cornerLine` 只是把 `SessionActivityCounts` 转给已有的
   `cornerCount(running:waiting:)`。键（`%lld running`、`1 waiting on you`、`%lld waiting on you`、
   `Nothing running`）上一轮已在 `Remote/Widgets/zh-Hans/Localizable.strings` 里，本轮零新增键。
5. **念的和画的是同一句。** `SessionActivitySpeech` 不再自己重算 waiting 数、再另拼一遍这一行（那是套件的
   地板规则在 Widget 里的第二份副本），改为用同一个 lookup 建 facts，`.count` 分支直接念
   `Corner.count` 携带的那一行。
6. **接缝在事实层，不在视图层。** 岛上两个 bay 只画那个数字（`Text("\(runningCount)")`），不画计数行，
   所以只给锁卡这一条绘制路注入；`SessionActivityLockBody` 不需要新参数，`Corner` 仍是唯一的读法。

## Alternatives considered

- **给视图加 `countLine:` 参数**（与 `words:` 并列）：注入点看着更对称，但视图手里只有一个成品
  `String`（`Corner.count(line:)`）——既没有两个数也没有阈值，视图要么重算阈值（就成了两份），要么
  把成品英文再拆开（不可行）。否。
- **直接注入一个 `String?`**：最省事，但「这张卡显不显示计数行」就搬到了调用方，Widget 必须自己实现
  `running >= 2` 与 waiting 地板；跨过边界的那份规则迟早长出第二份。否。
- **给套件加资源、或在套件里调 `NSLocalizedString`**：上一轮已否（理由见 `SessionPhaseWord.swift` 的
  注释），对着一行计数没有变化——套件仍不本地化，绘制点桥接。否。
- **让 VoiceOver 继续自己拼一遍**（只改画面）：改动面最小，但 Widget 里留着一份 waiting 地板规则的副本，
  画出来的和念出来的会在某天悄悄分叉。否。
- **连岛上两个 bay 一起注入**：它们的 `.count` 分支只画数字，不画这一行；注入了也只是构造一条随即被丢掉的
  字符串。否。

## Consequences

- **默认路径逐字不变**：`SessionActivityLockFactsTests` 里那些
  `.count(line: "2 running · 1 waiting", emphasised: true)` 的断言零改动通过。新增
  `Remote/Tests/RemoteKitTests/SessionActivityCountLineTests.swift` 钉住三件事：默认答案等于
  `SessionActivityCountLines.english` 且英文逐字、注入的 lookup 拿到的正是套件决定的两个数（含 waiting
  地板）、lone 与 stale 卡根本不会去问 lookup。
- **中文环境**：卡角画 `2 运行中，1 项待你处理`，VoiceOver 念同一行。
- `swift test` 1786 条（229 套件）全过，`xcodebuild` 模拟器构建 exit 0。
- **未证明**：中文计数行在真机/Duo 上的排版观感——`2 运行中，1 项待你处理` 比英文宽，卡角是
  `lineLimit(1)` + 截尾，本轮没有截图；构建只证明它编译并接线，编译不出「宽度刚好」。
