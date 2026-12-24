# Agent Note: 失败横幅带上自己的关闭控件

Status: implemented

## Problem

名册页顶部那条 `Your message did not send` 横幅（用户 2026-10-27 截图）左侧有一枚圆形红叉，点它没有反应。读代码确认它不是按钮：那是 `DSStatusRole.danger.symbol`（`xmarkCircle`，[DesignSystem.swift](../../../../ios/App/DesignSystem.swift):497）画在 `DSGlyph` 上、`accessibilityHidden(true)` 的状态标记（同文件 :1155-1159），整条 `DSBanner` 在这套界面里没有任何关闭手势。也就是说被当成关闭键的那枚图形，从来就不是控件——这不是命中区太小，是承诺了一个不存在的能力。

同一个界面里已经有两处对照：[BoardFailureBanner](../../../../ios/App/TaskBoardView.swift):978-998 与 [noticeStrip](../../../../ios/App/SessionListView.swift):618-627，都是 `HStack { DSBanner; DSIconButton(.xmark) }`，横幅不会自己消失、出路是旁边那枚 44pt 的按钮。缺这一步的只有两处：`ChromeBanners`（[RootView.swift](../../../../ios/App/RootView.swift):523，Sessions / Tasks / 会话页顶部四处共用）与输入框上方那条 `composerError`（[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift):1478）。后一处原本是刻意不可关的：[2026-10-23 的简化记录](../simplification/2026-10-23-session-store-writes-nobody-calls.md):25 记着用户当时的裁定——"输入框失败横幅只被下一次成功动作覆盖，它不能被手动关闭"。本轮用户改判，理由是同一枚红叉在页面顶部读起来就是关闭键，而这条横幅在失败之后会一直留到下一次成功动作。

清空入口在 store 侧缺席：`SessionStore.errorMessage`、`SessionStore.composerError`、`AppModel.originError` 全是 `private(set)`，视图没有合法的写入口。

## Decision

四处横幅套同一形状，与既有的两处逐字一致：`HStack(alignment: .top, spacing: DS.Space.xs)`，右挂 `DSIconButton(icon: .xmark)`，`.dsBannerTransition` 从 `DSBanner` 移到这对 `HStack` 上，让句子和它的控件一起进出（`BoardFailureBanner` 就是这么挂的）。

- 新增三个单行清空入口：[SessionStore.clearError()](../../../../ios/Sources/RemoteKit/SessionStore.swift):2161、[SessionStore.clearComposerError()](../../../../ios/Sources/RemoteKit/SessionStore.swift):3257、[AppModel.clearOriginError()](../../../../ios/App/AppModel.swift):555。写法对照既有的 `BoardStore.clearError()`（[BoardStore.swift](../../../../ios/Sources/RemoteKit/BoardStore.swift):212）。
- 关闭不写日志：这一次失败已经由 `report(_:action:)` 落过 `ERROR` 行，关闭收起的是句子，不是证据。
- 关闭不动内容：`clearComposerError()` 不碰草稿与附件，`clearOriginError()` 不碰输入框里改了一半的地址——横幅说的是"这次没发出去"，不是"你写的东西没了"。
- 名册里 `credential == .absent` 单独印 `originError` 的那处（[SessionListView.swift](../../../../ios/App/SessionListView.swift):143-155）一并给关闭，否则同一条地址报错在两种凭据状态下有两种行为。
- `DSBanner` 的视觉、结构与 `accessibilityIdentifier` 一行未改；`BoardFailureBanner` 与 `noticeStrip` 不重构。两处旧形状与本轮三处此刻逐字同形，收敛成共享组件是另一次改动的事。

## Alternatives considered

- **让左侧那枚状态图标兼任关闭键。** 这正是用户手指落下的位置。否决：状态图标同时是状态色与首基线的光学锚（`dsOpticalMark(.l2)`），要当控件就得外扩命中区并改无障碍语义，而且会让这一处横幅与既有两处形状不一致。
- **给 `DSBanner` 加 `onDismiss:` 参数。** 组件签名一变，20 处调用点都要重新判断"这里该不该可关"，而本轮要回答的只有两处；先由调用点组合，需要收敛时再进组件。
- **不关闭，把左叉换成警示三角，让横幅不再像控件。** 代价是用户仍然收不掉一条陈旧报错，而失败横幅在"下一次成功动作"之前可能是几分钟。用户已明确否掉这条。
- **顺手把四处横幅收敛成一个共享条组件。** 方向对，但会把一次缺陷修复变成跨四个文件的接口迁移；留给下一次 `find-simplifications` 类改动。

## Consequences

- 关闭是显示动作，不是状态动作：下一次同类失败照旧写回字段、横幅照旧出现。`BannerDismissTests` 用两次同源失败钉住这一点。
- `errorMessage` 与 `originError` 各有各的按钮：两件事不该被一次点击一起清掉。`session.prompt` 失败会同时写 `composerError` 与 `errorMessage`，所以关掉输入框那条时，页面顶部那条仍留着（第三条测试钉住"两字段互不误清"）。
- 2026-10-23 那条记录里的"不可手关"裁定自此作废，本文取代它；那份记录本身不改写，事实以本文为准。
- 未证明：真机上的点击手感与 VoiceOver 朗读顺序（新增按钮都是 `DSIconButton`，命中区 44pt 由组件给），以及"横幅在长列表滚动中关闭时过渡不跳动"——这两项要真机过一眼，本轮只做到编译、`make check` 与 Duo 模拟器编译三件。
