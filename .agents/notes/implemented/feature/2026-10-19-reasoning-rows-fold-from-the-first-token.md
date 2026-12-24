# Agent Note: 思考行从第一个 token 起就折叠

Status: implemented

> **已被取代**（折叠时机改回"落定"，"思考中"换成定高可滑窗口）：见 [2026-10-19-live-thought-window](../feature/2026-10-19-live-thought-window.md)。正文保留当时的选择与理由，不改写。

## Problem

上一版把思考行写成 `expandedByHand ?? item.streaming`：思考进行中自动展开、结算后自动折叠，还配了一个 `onChange(of: item.streaming)` 在落定时清掉手工展开——理由是"看它想什么"是直播回合的重点。用户这轮明确要反过来：**思考也默认折叠，而不是思考中展开、完毕再折叠**。这和上一轮[工具行全折叠](../feature/2026-10-19-tool-rows-name-the-family-and-fold.md)是同一个取向：记录区默认只给一句话，细节要问才给。

## Decision

- **规则搬到行模型**：`TranscriptItem.isExpanded(byOperator:)`——只有 `reasoning` 行默认折叠，其余 kind 恒开；`streaming` 不再参与判定。
- **结算时不再抹掉操作者的选择**：删掉那个 `onChange`。默认已经折叠，一次点击就是"我要读这段"，思考落定后它留在原处；否则会在手指刚点开的位置自己合上，和工具行 `expandedByHand` 的语义也对不上。
- **"还在想"仍然看得见**：折叠行头部的 spinner 照旧画（`header` 里的 `item.streaming`），只是不再靠展开 body 来表达。

## Alternatives considered

- **保留"流式中展开、结算折叠"**：用户明确否决；它和上一轮工具行默认折叠的取向相反，屏幕在长回合里会自己开合两次。
- **只把默认改成折叠、保留结算时自动收起**：等于把操作者刚做出的选择抹掉，展开的思考会在结算瞬间跳一下。
- **规则留在 View 私有计算里**：`streaming` 这种输入只有渲染才看得到，"流式中也折叠"就只剩截图能证明，单测无从下手。

## Consequences

- `cd Remote && xcrun swift test` → **527 条全过**（新增 3 条：流式中与结算后都折叠、操作者的点击优先于默认、其余 kind 恒开）。
- 模拟器构建通过（`Wordbook Demo`，`build/DDToolRow`），App 目标无新增警告。
- **没有"思考进行中也折叠"的截图**：录制线程里的 reasoning 块是空文本，画不出这一行；这条的证据是单测里 `streaming: true` 的用例，以及规则本身不再读 `streaming`。深色外观与辅助字体极限尺寸没有单独看。
