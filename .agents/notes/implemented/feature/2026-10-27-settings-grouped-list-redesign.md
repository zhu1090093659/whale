# Agent Note: 设置页改成一张分组列表，次要内容收进折叠行

Status: implemented

## Problem

设置页原来每一段各画一套：账号卡里套着带边框的 Sign out / Delete 按钮，订阅段两块大号 Subscribe 按钮加两条整宽按钮，
存储段的说明句是实现口吻（「The request asks only for what changed...」），开关下的「Clearing is the action above」
说反了位置，版本号单独占一张卡，推送行在「Registered」旁边常驻一个「Retry」。同一个档位徽章在账号段和订阅段标题各出现
一次。用户的判断是「太丑」，并补充两条要求：次要内容适当折叠；图标与底部 tab bar 用同一套。

## Decision

- **一张 `insetGrouped` 列表**：账号（头像、名字、地址、档位徽章、配对问题行）→ 订阅 → 存储 → 通知 → 连接 → 关于（隐私、条款、版本）
  → 退出组（Sign out、Delete account 放在页底，破坏性的那条最后）。表面、分隔线和组间距都交给列表，取代原来 ScrollView
  里的 `dsContentSurface` 卡片。
- **一个行骨架**：`DesignSystem.swift` 新增 `DSListRow`（行首图标、标题、可选副标题、行尾内容）、`DSListFold`、
  `DSListAccessory`、`DSListHeader`、`DSListFooter` 与 `dsListRows()`。导航、外链、开关、破坏性动作只在行尾和色调上不同。
- **图标与 tab bar 同源**：行首是 Iconoir 线条字形（`DSGlyph`）裸放在 28pt 列里，不加色块底；破坏性行取危险色，其余取次级标签色。
- **折叠**：订阅段只留一行状态（试用剩余 / 续费日 / 无订阅 / 读不到），点开才是 Plus、Pro、恢复购买、管理订阅；存储段只留
  「Saved data · 总字节」，点开才是两个 scope、启动开关与清除。折叠行用设计系统已有的 `DSFoldChevron` 与
  `DS.Motion.stateChange`，展开的子行与外层共用同一条图标列。
- **档位只印一次**：名字在账号行的徽章上，订阅段第一行只说这个档位此刻意味着什么。原记录
  [2026-10-27-account-subscription-closeout](2026-10-27-account-subscription-closeout.md) 末尾记的「`Unknown` 机器词上屏」
  随之消失，改成「Couldn't load your plan」。
- **文案按用户视角重写**：去掉实现说明；推送状态改成 On / Off / Offline / Unsupported / Not registered，Retry 只在能改变结果时出现。
- **两个购买入口始终在位**：商品还没到或不可用时按钮照样画、画成不可用，行不会在手指下长出按钮；两个档位是同一角色，同为实心胶囊。
- **第二轮打磨**：`DSListRow` 不再自带 44pt 最小高度（与列表行自身的最小高度叠加后单行 74pt，现 52pt）；配对问题行落到列表的
  图标列（警示图标、两行内的短标题「Pairing didn't load」/「Pairing is on another phone」、右侧动作与折叠箭头），原因移到开关外
  以保住它自己的无障碍元素；档位徽章与 Private Relay 同排放到地址下面，地址不再被挤成中间省略；资料行分隔线通栏；行尾数值统一次级色；
  存储副标题去掉英文的 "synced"，不与相对时间混成一句（相对时间此后统一印英文，见[扩展纯逻辑那一条](../process/2026-10-21-extension-logic-lives-in-remotekit.md)）。深浅两种外观都在 Duo 上截图看过。
- 所有 accessibilityIdentifier 保留；新增 `settings-subscription-plans` 与 `settings-storage` 两个折叠行的把手。

## Alternatives considered

- **保留卡片风，只收紧间距**：用户在选项里明确选了原生分组列表。
- **系统 `DisclosureGroup`**：实测在 Duo 上它的箭头是另一种字形与粗细，子行整体右缩，同一张列表出现两种折叠与两条图标列；改用已有的 `DSFoldChevron`。
- **行首带浅色底块的图标（iOS 设置式）**：第一版这样做了，用户指出与 tab bar 的裸线条图标不统一，撤掉底块。
- **商品不可用时隐藏购买按钮**：会让 `AccountSectionShotsUITests` 守的「两个购买入口都在」失约（模拟器无商店时它只靠禁用按钮通过），保留禁用态。

## Consequences

- 列表是懒加载的：页底的 Sign out / Delete 不滚到就不在无障碍树里，`AccountSectionShotsUITests` 改成先滚动再断言，并先展开订阅折叠；
  `SubscriptionShotUITests` 同样先展开，并改成把订阅状态行拖到窗口顶部，不再依赖固定拖动距离（行高变化后固定距离会把 Plus 行拖出窗口）。
- 证据：`make check` 通过（1216 个测试、结构与对齐守卫）；Duo 上两条 UI 用例通过并导出展开前后与页底截图；真机构建并安装成功。
- 未证明：真机上没有截图——当时手机在用户手上前台另一个应用，没有抢前台；402pt 真机宽度下的折行只由 Duo 外屏间接覆盖。
