# Agent Note: fork 拒绝句从拼好的字符串变成结构

Status: implemented

## Problem

`SessionStore.forkCapabilityReason` 返回的是**拼好的英文整句**，三种拒绝里有两种是这台手机自己写的：
宿主没宣告 `session.fork.v1` 的那句（含 `§21`、`unknown-method`），和链路不活的那句（含 `link.word`）。
`SessionDetailView` 把这串 `String` 直接交给 `Text(_: String)`、`accessibilityHint` 与
`TopicThreadBlockedLine`，三处都是变量渲染，SwiftUI 不会去查表——中文界面下这几句就只能原样英文。
宿主回传的拒绝文本必须逐字保留（[protocol-v1](../../../../docs/protocol-v1.md) §21.4），
所以「统一翻译」这条捷径不成立：得先分清哪句是谁写的。

## Decision

`SessionForkRefusal` 成为 §21 拒绝的唯一载体：五个本机句各一个 case（`.hostDoesNotServeFork`、
`.linkNotLive(word:)`、`.noOpenSession`，以及两条「宿主答复不合规」的诊断句
`.hostAnsweredWithoutChildID(body:)` / `.hostAnsweredUnrecordableChildID(id:)`），剩下一个 `.hostText(String)`
原样承载宿主文本。`SessionForkOutcome.notForked` 的载荷由 `String` 换成这个结构；`.report` 仍返回 `.sentence`，
日志、诊断与既有断言读到的英文一个字没变。

**一句源文出两种拼法。** 每个 case 只存一个带 `%@` 的字面量（`hostSilentTemplate` 三个），`.sentence` 用它格式化给日志，
`.template` 原样交给 App 去查表。键因此就是源码里那个字面量，而不是它的第二份副本——表和源码不可能漂移。
App 的四个绘制点用同一个接缝，把键与每个实参各查一次表：实参要么是 `LinkState.word` 这种本表有行的展示词，
要么是 `session.fork.v1` 这种协议名（查不到就原样返回）。`.hostText` 没有模板，那一路永远不查表。

## Alternatives considered

**保留 `.notForked(String)` 不变，另开一条并行通道取结构。** 落选的原因不是编译：换掉载荷不破坏 App 的
exhaustive switch（枚举仍两个 case），变的是绑定的类型。真正的原因是同一件事上两条通道可以各自更新——
一次改动只动其中一条，页面与日志就会对同一事件说两句不同的话。

**App 侧按结构各自重写英文句，让 SwiftUI 生成 `%@` 键。** 落选的原因是重复：同一句英文在 RemoteKit 与 App 各存一份，
两份一旦分叉，表会键住其中一份而页面打印另一份，且没有任何测试会红。

**让 RemoteKit 自己本地化。** 落选的原因是包不该带 App 的语言资源，而且日志必须读英文——`sentence` 是日志的句子。

**把整个 `LinkState` 放进 `.linkNotLive`。** 落选的原因是这句话说的是它被写下的那一刻：状态会变，句子却已经发出去了；
携带 `word` 让结构自足，日志与页面共用同一个词。

## Consequences

- 新增一个本机拒绝句＝加一个 case、加一条表键。`.hostText` 永远不进表。
- `forkCapabilityReason` 与 `forkUnavailableReason` 保留为 `forkRefusal?.sentence`，旧调用者与旧断言不变。
- 两条诊断句（`session.fork answered without a sessionId: …`、`… an id this ledger cannot record: …`）先是留在
  `.hostText` 里保持英文，随后按同一条规则收进来：各自一个 case，框架查表、宿主回传的 body 与 id 逐字进 `%@`。
  这验证了「新增一个本机拒绝句＝加一个 case、加一条表键」这条后果确实是可执行的，而不是纸面上的。
- 宿主内容永远是 `String(format:)` 的**实参**，不会被当格式串重读：测试里刻意用带 `%@` 与 `%d` 的 body 验证过，
  两个百分号原样留在日志句里。
- `Remote/Tests/RemoteKitTests/TopicThreadTests.swift` 把三句逐字钉住，并断言每个 `template` 都是主表里的一行
  （经 `#filePath` 读 App 的表，与 `WidgetCopyTests` 读源码是同一个做法）。
