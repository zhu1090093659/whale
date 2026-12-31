# Agent Note: 思考中开一个定高可滑窗口，落定即折叠

Status: implemented

## Problem

上一轮按"思考也默认折叠"把 reasoning 行的默认改成了折叠（[2026-10-19-reasoning-rows-fold-from-the-first-token](../feature/2026-10-19-reasoning-rows-fold-from-the-first-token.md)）。用户随后给了官方客户端的截图：思考进行中应该有一段**看得见**的东西，但**高度固定、能在里面滑**，落定后整行折叠。也就是折叠时机回到"落定"，而"思考中"的形状从"整段展开"换成"定高窗口"。

## Decision

- **折叠规则**（`RemoteKit/Transcript.swift`）：`isExpanded(byOperator:)` → `choice ?? streaming`；新增 `isLiveThought`（只有进行中的 reasoning 行）。落定后行回到一行，点开是全文，不再是窗口。
- **定高窗口**（`SessionDetailView.liveThoughtWindow`）：`DS.Metric.liveThoughtHeight` = 160 pt，内嵌 `ScrollView` 跟最新一行。跟随闸门复用 `ScrollFollow`（到底重新武装、只有操作者上滑才关掉），delta 到达时直接 `scrollTo` 而不做动画——每秒四次追加再叠动画只会让窗口永远落后。
- **落定即折叠**：恢复 `onChange(of: item.streaming)`，落定时清掉手工展开；手工展开在思考中有效，思考一落定就收。
  - 后续[运行过程窗口](../bug-fix/2026-12-31-live-activity-window.md)将定高改为限高，且只自动折叠没有手动选择的内容。
- **DEBUG 驱动 + UI 用例**：`-WhaleReasoning <n>` / `-WhaleReasoningSettled <n>` 经 `SessionStore` 的 DEBUG 种子方法写出"还在增长"的思考（内部仍走 `appendStreaming` 与 `settleStreamingRows` 这两条真实规则），新增 `Remote/UITests/ReasoningRowUITests.swift`。

## Alternatives considered

- **保留"思考中也全折叠"**：被用户这一轮的要求取代，记录见上链。
- **思考中整段展开、不裁高度**：长思考会把刚产出的答案挤出屏幕，而"固定高度"正是这次要的东西。
- **自动滚到底但不给暂停**：手指在读中间时会被每秒四次的追加推着走，读不成。
- **只在 View 里写规则、不上 DEBUG 驱动**：`streaming` 这一形状在命令行长不出来（`send` 只追加整行用户消息），"落定即折叠 + 定高跟随"就只剩截图能说，UI 用例无从下手。

## Consequences

- `cd Remote && xcrun swift test` → **528 条全过**（Row fold 4 条：流式中开、落定折叠、操作者选择优先、只有流式思考被裁）。
- `ReasoningRowUITests` 两条在 `Wordbook Demo` 通过：窗口高 **160.0 pt**、正文高度大于窗口（被裁）、正文底部落在窗口底部（跟到尾部）；落定后正文消失且窗口不存在。
- 渲染核对（模拟器，`-WhaleReasoning 200`）：头行 `reasoning` + spinner + chevron，窗口里显示最新的 chunk，顶边是半行被裁的旧文本。
- **真机复核**（`iPhone`，iPhone 17 / iOS 27.0）：同样两条用例在设备上通过（9.844 s / 5.834 s），两张 1206×2622 的图由用例自己的 `XCTAttachment` 拍摄、`xcrun xcresulttool export attachments` 导出——这台设备没有独立的截图服务（`idevicescreenshot` 报 screenshotr 不可用），真机渲染只能走用例附件这条路。结果包留在 `Remote/build/reasoning-device.xcresult`（已忽略，可随时重新导出）。
- **未做**：没有加顶部渐隐遮罩，硬切边与官方截图一致；深色外观与辅助字体极限尺寸没有单独看。
