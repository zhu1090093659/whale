# Agent Note: Live Activity 的四个 phase 词开了取词接缝，并收掉 label 的三处双职责

Status: implemented

## Problem

锁屏卡与岛上那四个 phase 词（`Running` / `Waiting for your answer` / `Stopped` / `Turn finished`）是
[SessionActivityFaceViews.swift](../../../../ios/Sources/RemoteKit/SessionActivityFaceViews.swift)
里的两张脸自己用 `Text(String)` 画的。App 侧桥接这条路在这里断掉：widget 扩展是独立 bundle，读不到 App
的表，绘制点又不在 App 里而在套件里——于是中文环境下这两张脸的状态词永远英文，而它们旁边的行名、空态句、
按钮词已经走表（见
[2026-11-02-chinese-localization-by-runtime-key.md](2026-11-02-chinese-localization-by-runtime-key.md)）。

同一轮清掉的遗留：`SessionStore.forkCapabilityReason` 把 `LinkState.label`（带重试次数与原因）拼进
一句给人看的拒绝句；`label` 的文档注释还写着"给界面和日志用"；`word` 一条测试都没有；
`WidgetRosterFacesTests` 的源码文本断言在复制层从套件搬到 `Widgets/WhaleCopy.swift` 之后失效，
`make check` 因此变红。

## Decision

1. **接缝是注入的，不是查表。** 新增
   [SessionPhaseWord.swift](../../../../ios/Sources/RemoteKit/SessionPhaseWord.swift)：四个词一个
   `enum`（`word` 即 runtime key），`SessionPhaseLookup = @Sendable (SessionPhaseWord) -> String` 是两张
   脸新加的 `words:` 参数，默认 `SessionPhaseWords.english`（`{ $0.word }`）——默认路径逐字等于改动前，
   既有调用点一个都没改。
2. **只有那四个词过查表。** `SessionPhaseWord(drawn:)` 精确匹配、不 trim：reducer 已经 trim 过，剩下的
   差异都是宿主自己写的句子（`Stopped: timeout`、`Session closed`），content 不译。
3. **`words:` 放在 `@ViewBuilder badge` 之前。** 裸尾随闭包按最后一个函数型参数匹配，放后面会把
   `SessionActivityLockBody(facts:) { mark }` 的闭包绑到 lookup 上。
4. **widget 注入自己的表。** `WhaleCopy.phaseWord` 在扩展自己的 bundle 里查那四个键（键已在
   `Remote/Widgets/zh-Hans/Localizable.strings`），与 VoiceOver 念的 `WhaleCopy.spokenStatus` 是同一个
   key：画出来的和念出来的不可能来自两张表。
5. **`forkCapabilityReason` 用 `word`。** 界面读 `word`，日志读 `label`。句子本身仍是英文——它要进表
   就得有 App 侧的键，而本轮边界不含 `Remote/App/`；如实写进交付。
6. **`label` 的注释改成日志用**，与 `word` 的分工在两侧各写一处。
7. **测试跟着新形状走。** `WidgetRosterFacesTests` 的 5 条源码断言（外加一条被前面 `#require` 挡住、
   从未被报出来的陈旧 needle）改成断 `WhaleCopy.status/compact/empty/spoken`；`LinkState.word` 补 7 条；
   接缝补 3 条（默认答案、精确匹配、四相位一对一）。

## Alternatives considered

- **给套件加资源**（SwiftPM resources + `Bundle.module`）：看着最干净，但 `Package.swift` 本轮不动，
  而且 2026-11-02 那条规则本来就是"套件不本地化、绘制点桥接"。否。
- **在套件里调 `NSLocalizedString`（查宿主 `Bundle.main` 的表）**：能让 fork 拒绝句里的词变中文，但
  套件现在 0 处本地化调用，加一处等于把包绑到宿主 bundle 上，且测试进程里静默落成英文——收益一个词、
  代价一条边界。否。
- **把 lookup 包成 struct（`callAsFunction`）**：给类型一个名字，但 widget 调用点要多写一层
  `.init(...)`，而"哪一行算四个词"的规则本来就在绘制侧的 `phaseWordInk` 里。否。
- **只加类型、不派生 `phraseTable` / `phrase(for:)`**：少碰 reducer，但同一事实留在两个家。否。
- **把 `words:` 放在 badge 之后**：调用点读起来顺，但会悄悄改掉既有尾随闭包的绑定。否。

## Consequences

- `swift test` 1782 条全过；`SessionActivityTests` 里那四条 literal 断言（`phrase(for:)` 逐相位等于
  四个英文词）就是"默认路径逐字不变"的证据。
- 中文环境下四个词走表。**未证明**：真机/Duo 上中文实况卡的排版观感本轮没有截图（词变长会占宽，两张脸
  都 `lineLimit(1)` 截尾）。
- fork 拒绝句在中文下是"英文句 + 英文词"：`word` 是 `retrying` 这类英文单值词，App 的绘制点还没有
  为这一句接表。
- **已知未处理**：卡角计数行（"2 running · 1 waiting"）仍英文——它是插值串，没有整句 key，归下一轮。
  下一轮已在
  [2026-11-01-live-activity-corner-count-seam.md](2026-11-01-live-activity-corner-count-seam.md)
  收口。
