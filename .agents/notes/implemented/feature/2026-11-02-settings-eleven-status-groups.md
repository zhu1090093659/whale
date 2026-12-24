# Agent Note: 设置页改成十一条状态行，次要内容与解释句全量收折

Status: implemented

## Problem

设置页此前虽然重构成原生 `insetGrouped` 列表（见 [2026-10-27-settings-grouped-list-redesign.md](2026-10-27-settings-grouped-list-redesign.md) 与 [2026-10-30-server-group-folds-like-storage.md](2026-10-30-server-group-folds-like-storage.md)），但全屏存在严重的形态割裂与节奏冗余：

1. **九个组呈现五种不同形态**：
   - 5 组有折叠（存储 / 投递 / 订阅 / 会话页 / 服务器），4 组完全没有折叠（账号 / 团队 / 连接 / 关于）；
   - 部分组有 `DSListHeader` 节头，而部分组连组名都没有；
   - 通知组内部嵌套了二级折叠「Delivery」，一组之内出现两层折叠控件。
2. **解释性文案存在四种不同待遇**：
   - 常驻节脚（如删除账号说明）；
   - 只在展开态出现（如订阅法律条款）；
   - 只在缓存生效时出现（如存储缓存提示）；
   - 只在改过地址时动态出现（如服务器保存登出警告）。
3. **留白过大与行高虚高**：
   - 组间距 `listSectionSpacing` 设为 24pt（`DS.Space.xl`），真机实测两组卡片之间的空气达到 59.7pt（上一张卡下缘 → 组名 35.7pt，组名 → 下一张卡 12.0pt）；
   - 平台默认 11pt 上下内边距使列表行高达到 60–73pt，静止首屏信息密度极低。
4. **语言未完全对齐**：
   - 中文系统环境下，部分状态行副标题仍残留英文拼串（如静音会话数与免打扰时间段）。

## Decision

本决策全面取代 [2026-10-27-settings-grouped-list-redesign.md](2026-10-27-settings-grouped-list-redesign.md) 与 [2026-10-30-server-group-folds-like-storage.md](2026-10-30-server-group-folds-like-storage.md) 的组布局规范。经用户七条裁定，设置页整体重构为十一条统一的状态行：

1. **十一条状态行骨架与禁止嵌套折叠**：
   - 全屏收敛为固定的十一组：账号（`AccountSection`）→ 第三方账号绑定（`LinkedAccountsSection`）→ 订阅（`SubscriptionSection`）→ 服务器（`ServiceAddressSection`）→ 存储（`storage`）→ 通知（`notifications`）→ 会话页（`waitingCards`）→ 团队（`team`）→ 连接（`connection`）→ 关于（`about`）→ 登录状态（`AccountExitSection`）；
   - 每一组对外暴露且仅暴露一条状态行（行首图形 + 组名 + 当前状态副标题 + 折叠箭头），组的全部细节、开关与子面板入口折入其中；
   - **组内严禁嵌套折叠**：通知组取消原有的二级折叠「Delivery」，其投递档选择器、免打扰设置与静音列表全部平铺于通知组的第一层展开内容中；
   - 全屏彻底删除 `DSListHeader`：组名由折叠头行自身承担，组名在全屏只印一次，不再重复出现节头标签。
2. **默认全收起，故障文字明示**：
   - 十一组默认一律处于收起状态，静止首屏呈现为清晰的十一条状态读数；
   - 故障或异常状态只在头行副标题中以文字明说，不依赖颜色块或突兀的横幅；打开组后具体的失败横幅才落在用户手边。
3. **账号组头像卡与按需折叠契约**：
   - 账号组第一行为头像资料卡（头像、名字、邮箱地址、档位徽章与中继标记），它是本屏唯一根据状态决定是否可折的组；
   - 仅在配对存在异常（`needsPairing` 或 `failed`）时，头行才化身为折叠按钮（`settings-account-fold`），并在地址下方显示警告色短句「Pairing is on another phone」或「Pairing didn't load」，展开后呈现警示字形、原因文本及修复动作按钮（`Pair here` / `Try again`）；配对正常时作为纯资料卡展示，不画无意义的折叠箭头。
4. **新增第三方账号绑定组**：
   - 新增独立的 `Linked accounts`（第三方账号绑定）组，紧接在账号组之后；
   - Apple 与 GitHub 绑定入口从原账号卡中迁入该组，使「这是谁」与「还能怎么进来」在信息架构上彻底解耦；头行副标题展示已绑定的服务列表，未绑定时提示「还没有绑定第三方账号」。
5. **登录状态组收拢与防重名**：
   - 页底退出组更名为 `Sign-in status`（登录状态），收拢为折叠行；
   - 组名刻意不叫「退出登录」，避免与折叠内第一行按钮「Sign out」同名重叠；头行副标题显示当前登录邮箱或「未登录」状态；展开后呈现 Sign out、Delete account（含二次确认弹窗）以及删号后果说明句。
6. **密度调优：间距 12、行内边距 6 与 44pt 列表地板**：
   - 组间距 `listSectionSpacing` 从 24pt（`DS.Space.xl`）收紧为 12pt（`DS.Space.m`）；
   - 新增 `DS.Metric.settingsRowInset = 6`（代码见 [Remote/App/DesignSystem.swift:64-70](../../../../ios/App/DesignSystem.swift)），并将列表环境配置 `defaultMinListRowHeight` 钉为 `DS.Metric.tapTarget`（44pt）作为列表高度地板；
   - 仅针对设置页新增 `dsSettingsRows()`（[Remote/App/DesignSystem.swift:2611-2619](../../../../ios/App/DesignSystem.swift)），保留内容左右内缩 16pt，上下内缩压到 6pt；名册与 sheet 共用的公共出口 `dsListRows()` 一行未动。
7. **解释句只在展开态出现，运行期句子绘制点查表**：
   - 全屏不再有节脚：解释句改由折叠内的 `DSListFooter` 绘制。所有解释性说明句（除保存服务器登出风险与删号后果等不可逆风险提示外）一律移入折叠展开态内部，静止首屏零解释句；
   - `DSListFold` 扩充 `runtimeSubtitle` 与 `subtitleText` 两个初始化重载（[Remote/App/DesignSystem.swift:2479-2513](../../../../ios/App/DesignSystem.swift)），解决混合实参下字面量键丢失的问题。运行期动态拼出的状态词在绘制点显式调用 `NSLocalizedString` 过表查验，严格维持本地化运行时键契约（见 [2026-11-02-chinese-localization-by-runtime-key.md](2026-11-02-chinese-localization-by-runtime-key.md)）；
   - 主表 [Remote/App/zh-Hans.lproj/Localizable.strings](../../../../ios/App/zh-Hans.lproj/Localizable.strings) 词条由 1092 条增至 1098 条（新增 `Linked accounts`、`Sign-in status`、`No linked accounts yet`、`Quiet %@`、`Quiet until %@`、`%lld muted sessions`），全文件严格保持字节序排列。

代码实现主要参见：
- [Remote/App/SettingsView.swift](../../../../ios/App/SettingsView.swift)
- [Remote/App/Account/AccountSection.swift](../../../../ios/App/Account/AccountSection.swift)
- [Remote/App/Account/SubscriptionSection.swift](../../../../ios/App/Account/SubscriptionSection.swift)
- [Remote/App/Account/ServiceAddressSection.swift](../../../../ios/App/Account/ServiceAddressSection.swift)
- [Remote/App/DesignSystem.swift](../../../../ios/App/DesignSystem.swift)

## Alternatives considered

- **按内容性质分两种形态（可编辑状态折、面板入口不折）**：
  将包含具体设置项的组折叠，而纯导航入口（连接、团队、关于）保持展开。落选：这会导致列表中仍然共存两种完全不同的视觉韵律，未能解决用户指出的结构割裂问题。
- **只给不折的四组补齐状态行，保留既有各组内结构**：
  保持各组内部旧有层级，仅机械补全头行。落选：既没有清理通知组的二级折叠嵌套，也没有解决解释句在各组待遇不一的混乱状态，形态仍然无法统一。
- **保留节头 `DSListHeader` 并与折叠头行共存**：
  在折叠行上方继续绘制组名节头。落选：组名在同一垂直线不到 20pt 间距内连续印两遍，视觉上属于极其冗余的标签复述。
- **把在跑/等待数并进计数行文本**：
  试图将状态直接合并进头行单一文本串。落选：402pt 屏宽下 13pt 字号无法容纳长串文本，会导致截字与读数丢失，旧记录已否。
- **为恢复视觉密度把行内边距加回去（增加 padding）**：
  不改列表底板，通过内部 padding 调节单行高度。落选：行高会轻易被撑回 60pt 以上，直接违背了收紧密度的初衷。

## Consequences

- **交互成本与层级明确**：次级面板入口（如团队、连接、关于）各增加一次点击展开成本；换来的是静止状态下十一条状态行一目了然的高度秩序。
- **折叠一致性**：除账号资料组在无配对故障时为纯信息卡外，其余十组恒定为可折叠状态行。
- **密度与点击热区兼得**：上下内边距压缩为 6pt 后，单行高度由列表地板 `defaultMinListRowHeight = 44pt` 兜底，物理触摸热区与紧凑排版完美兼容。
- **渲染验证证据（iPhone Duo 466pt 宽度，11 组静止态）**：
  - 组与组之间间距逐段实测量得严格为 12.0pt；
  - 两行高度的头卡高度精确为 50.0pt；
  - 账号组头行可见警告色的「Pairing didn't load」短句；
  - 静止首页实现零多余解释句。
- **UI 测试套件联动更新**：
  - 由于组内元素需展开后才进入无障碍树，6 条既有 UI 测试已引入 `openFold(_:)` 辅助函数（位于 Remote/UITests/AccountSectionShotsUITests.swift (retired)、Remote/UITests/SignOutUITests.swift (retired)、Remote/UITests/DeleteAccountConfirmUITests.swift (retired)、Remote/UITests/LiveCardPushUITests.swift (retired)、Remote/UITests/MultiHostUITests.swift (retired)、Remote/UITests/RosterGroupingUITests.swift (retired)）；
  - `AccountSectionShotsUITests`、`SignOutUITests`、`DeleteAccountConfirmUITests`、`MultiHostUITests`（settings-unpair）、`RosterGroupingUITests`（settings-connection）五条在 Duo 模拟器上跑通；
  - 其中 `DeleteAccountConfirmUITests` 首轮红过一次：折叠让它必须滚到列表底才点得到 Delete account，而 iOS 26 的导航条内容随滚动收起，`root-title-settings` 那一刻不在无障碍树里——断言改成本屏锚点（`settings-signin-status` + `settings-account-signout`），复跑通过。
- **外部屏幕联动影响**：
  - `PairingView`（[Remote/App/PairingView.swift](../../../../ios/App/PairingView.swift)）直接复用了 `SubscriptionSection`，导致该配对视图中的订阅组呈现形态发生联动改变。
- **未证明项**：
  - `settings-version` 无障碍标识从原先独立的文本视图迁移为「关于」组折叠按钮 label 的一段（目前无自动化用例依赖该标识）；
  - `PairingView` 中的订阅段联动改变未单独进行界面渲染验证；
  - `LiveCardPushUITests`（settings-log 那条）未运行；
  - 深色外观（Dark Mode）下的视觉对比度未在本轮单独截屏取证。