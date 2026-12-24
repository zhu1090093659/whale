# Agent Note: 事件计数的读屏串不跟着单复数

Status: proposed

## Problem

[SessionToolbarSheets.swift](../../../../ios/App/SessionToolbarSheets.swift) 的后台任务行有一条元信息行，里面的事件计数写了单复数判断（:103）：

```swift
Text("\(thread.eventCount) \(thread.eventCount == 1 ? "event" : "events")")
```

而同一行给读屏用的串是拼出来的、没有这个判断（:130-134）：

```swift
private var accessibilityLine: String {
  var parts = [thread.state.rawValue, "\(thread.eventCount) events"]
  if let elapsed = thread.elapsed() { parts.append("running for \(JobElapsed.spoken(elapsed))") }
  return parts.joined(separator: ", ")
}
```

这条串不是装饰：元信息行在 :112-113 挂了 `.accessibilityElement(children: .combine)` 与 `.accessibilityLabel(accessibilityLine)`，所以 VoiceOver 读的是 `accessibilityLine`，而不是里面那三个 `Text`。结果是一件事件时，屏幕写「1 event」、读屏念「1 event**s**」。

证据是两条并排的：`grep -n 'eventCount' Remote/App/SessionToolbarSheets.swift` 在 :103 与 :131 各命中一次，前者带三元、后者不带；`:112-113` 的 `.accessibilityLabel(accessibilityLine)` 说明后者才是被读的那一份。这不是「读屏串写得比可见串简略」，两条串在计数为 1 时说的是不同的英语。

归属者：这一行是 App 侧视图自己的元信息行，代码注释（:99）写明它是「元信息行唯一出口（F6）：三件事一个间距，分隔符由布局给（F18）」。单复数规则已经由 :103 拥有，本条不新增规则，只要求读屏串复用同一条。

## Proposal

把 :131 的固定 `"events"` 换成与 :103 相同的判断。最小改法是让两处取同一个值，例如在这一行加一个私有计算属性：

```swift
private var eventCountText: String {
  "\(thread.eventCount) \(thread.eventCount == 1 ? "event" : "events")"
}
```

:103 的 `Text` 与 :131 的 `parts` 都用它，于是「屏幕写什么、读屏念什么」由一处决定。改动的行为只有一件：计数为 1 时读屏从「1 events」变成「1 event」。别的一概不动。

## Alternatives considered

- **只改 :131 的字面串，不加计算属性**：两处各自写一遍三元，下次改文案仍会漂——这正是本条要修的形状（同一事实两处手写），不是它的实例。落选。
- **反过来让可见串恒用复数（屏幕也写「1 events」）**：那是把一条无障碍缺陷换成一条所有人都看得见的语法错误。落选。
- **不改，记「读屏串允许比可见串简略」**：简略可以接受，说错不行。`event`/`events` 不是省略，是另一个词。落选。
- **把整条 `accessibilityLine` 改成读三个 `Text` 的自动拼接（去掉显式 label）**：会失去「一句话而不是四个片段」这条既有决定（:110-111 的注释就是它），属于重新设计这一行的读屏表达，超出本条范围。落选。

## Acceptance criteria

- `grep -n 'eventCount' Remote/App/SessionToolbarSheets.swift` 命中的两处不再各自带一份单复数判断；单复数只出现一次。
- 计数为 1 时，VoiceOver 读出的元信息含「1 event」，不含「1 events」；计数为 N（N≠1）时仍读「N events」。
- 可见串一字不变（`1 event` / `N events` 两种情形各一张截图）。
- 一个 UI 测试断言合并后的元信息元素在 `eventCount == 1` 与 `eventCount == 2` 两个夹具上的 label 分别为 `1 event` 与 `2 events`。

## Risks

- 元信息行挂了 `.accessibilityElement(children: .combine)`，所以测试要查那个合并元素，而不是里面的 `Text`；查错的断言会「通过」而什么也没证明。
- 本条只改读屏，不改布局与可见文本；没有截图的读屏取证是不可复核的，因此验收里那条 UI 测试不是可选项。
- 这条缺陷是在 2026-10-26 的简化勘察里顺手发现的，不属于任何一条简化提案；单独开记录是为了让它有归属者，而不是搭某条删除提案的车。
