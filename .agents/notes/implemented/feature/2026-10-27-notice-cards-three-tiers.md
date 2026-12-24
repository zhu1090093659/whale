# Agent Note: 提示卡片改成中性卡面三档，文案统一口吻

Status: implemented

## Problem

全 app 的提示卡片（`DSBanner`，21 处调用，14 个文件）只有两档：失败是粉红整块底加红边，告知是浅蓝底。粉红底 `dangerField` 在靛蓝调中性色体系里跳色；
"Sign in before subscribing." 这类"差一步"的提醒也被画成失败。文案一半来自 RemoteKit 的 store 与 `DSFailure` 文案表，口吻混杂：机器词（`agents.v1`、
`session.setModel`）、"the Connection sheet" 这种界面上并不存在的叫法、半句小写的协议原文当说明行。宝宝要求按 app 整体配色重新搭配颜色并重写文案。

## Decision

- **三档**：`DSBanner.Kind` 为 `failure`（一个操作失败了）/ `action`（没坏，差一步）/ `notice`（只是告知）。
- **中性卡面**：`surface1` 底加 `separator` 细边，与列表卡片同一套表面；严重程度只靠左侧 Iconoir 状态图标与它的颜色：`warningCircle` 危险色、`warningTriangle` 警示色、`infoCircle` 强调色。
  图标形状都不是叉，取代 [2026-10-27-banner-strips-drop-their-leading-mark](../bug-fix/2026-10-27-banner-strips-drop-their-leading-mark.md) 里"横幅不带左侧标记"的结论——那次去掉的理由是红色圆叉像关闭键，这次宝宝确认了非叉形的状态图标。
- **关闭键进卡片**：保留 [2026-10-27-failure-banners-carry-a-dismiss-control](../bug-fix/2026-10-27-failure-banners-carry-a-dismiss-control.md) 的"可手动关闭"，但 `HStack { DSBanner; DSIconButton(.xmark) }`
  的外挂形状由 `DSBanner.Dismiss` 取代：× 画在卡片内右上角，与左侧图标镜像对称，读屏标签逐字保留；新增 `chrome-error-dismiss` 等关闭键 id。
- **动作只接现成入口**：`DSBanner.Action` 一个文字按钮。地址不可用改为 action 档，按钮 "Open Connection & diagnostics" 打开已有的 Connection 面板；宿主不再接受这台手机时为 "Pair this phone"。没有现成入口的（例如分享过期）只用 action 档不带按钮。
- **口吻**：英文，缩写（didn't / can't）；标题一句话说发生了什么、不带句号；说明一句话说下一步。`DSFailure` 在第一个"句号加空格加大写字母"处拆标题与说明（不再看 80 字符），标题去句号；
  协议原文以小写开头时不当说明行，回落到文案表的说明，原文留在 Details。
- **诊断不丢**：用户可见句子不再带地址、HTTP 状态、能力 id；它们由 RemoteKit 的 `OriginFailover.diagnostic(role:failure:live:)`、`LinkFailure.summary`、
  `SessionStore.createUnavailableDiagnostic` / `sessionAdminUnavailableDiagnostic` 给出，作为 `DSFailure(text:raw:)` 的 raw 进 Details 折叠（折叠压到最轻的 tertiary 档）。`BridgeRequestFailure.diagnostic` 让日志行保持原样。
- **App 层的分档载体**：`AppNotice { kind; failure }`（AppModel.swift）让每句话在写下时就选定档位；`SessionStore.olderHistoryFailed` 区分"更早历史加载失败"与"宿主不提供"。
- **配对报错的标签**：`report(error, action:)` 从 `"pair"` 改为 `pair.finish`，让 `DSFailure` 能映射成 "Pairing didn't finish"；日志行随之从 `ERROR pair:` 变为 `ERROR pair.finish:`。
- **档位进无障碍 value**："Failure" / "Action needed" / "Notice"。左侧图标对读屏隐藏，此前读屏用户拿不到严重程度；同时给测试一个不被调用处 id 覆盖的档位把手。

## Alternatives considered

- **保留彩色整块底、按色阶重调**：宝宝选了中性卡面；整块颜色抢正文。
- **系统外层容器同时挂调用处 id 与种类 id**：在 Duo 上实测，SwiftUI 把只有一个子元素的容器折叠进卡片节点，外层 id 覆盖种类 id；加零高占位子元素结果相同；
  再加一个可聚焦子元素会给读屏多一个空停靠点。因此档位改放 value，调用处 id 照旧。
- **把 id 放到标题文字上**：现有测试按调用处 id 取的是整张卡，改到标题会让这些查询拿到文字节点；放弃。
- **去掉关闭键、问题解决后自行消失**：第一轮这样定过，后来查到宝宝当天明确要过关闭键，重新确认后保留。
- **把 80 字符长度门槛留着**：它只为避开文件名里的点（`huge.png`），"句号加空格加大写字母"已能避开，长度门槛反而让短的"标题. 下一步."拆不开。

## Consequences

- `DSColor.dangerField` 与 `DSColor.tintBorder(for:)` 已无读者，删除。
- `SessionHeaderUITests` 的"会话页无常驻横幅"检查改为按 id 或 value 认 notice / action（失败报告不算解释性文案，仍不在此检查内）；`SessionPerformanceUITests.appEvidence` 同样按 value 列卡片。
- 证据：`make check` 通过（1216 个测试、结构、对齐）；Duo 上 AccountSectionShots、SubscriptionShot、RosterGrouping（两条新用例，深浅色）、SessionHeader（除下条外）通过；三档深浅色截图人工看过。
- `SessionHeaderUITests.testTheBarCapsTheTitleAndCarriesBothControls` 在 Duo 外屏失败（标题 302pt，上限 288.92pt），在改动前的 HEAD 44b47ed 上用独立工作树复跑同样失败，与本次改动无关。
- 未证明：连接提示的局域网 notice 与 "Pair this phone" 两种状态没有夹具能造出来，未渲染；真机截图未取；`SessionPerformanceUITests` 需要真宿主，只编译。
- 执行用了三个子 agent，沿用主代理路由（会话里没有 `list_subagent_models`，宝宝选择让它们跑完）。
