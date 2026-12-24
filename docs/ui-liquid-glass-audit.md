# DSHRemote · UI/UX 与 Liquid Glass 验收报告

日期：2026-10-16 ｜ 契约：[ui-liquid-glass.md](ui-liquid-glass.md) ｜ 证据：`evidence/ui-2026-10-16-*.png`
被审对象：`Remote/App/` 的六个视图 + 应用外壳（部署目标已提到 iOS 26.0）

结论：**KFL 六法 applicable 项全部通过**；6 条 fail/warn 级发现全部修复并在最终构建上复验（F5 显式豁免、
F3 为可选已修）；未证明项在 §7 逐条列出，不计入通过。

## 1. 通道可用性（先说清楚哪些结论有机器证据）

| KFL 通道 | 本工程可用性 | 依据 |
|---|---|---|
| `scan`（代码级线索） | **不可用** | `node scripts/kfl.mjs scan Remote/App` → `0 active / 0 waived \| PASS`、`scanned 0 source file(s)`；扫描器只读 `.js/.jsx/.mjs/.cjs/.ts/.tsx/.mts/.cts`。**这个 PASS 是零覆盖，不是通过**——一份故意违规的 Swift 探针（emoji + hex 色 + 13pt padding + 圆角 8）同样得到 PASS。C1/C3/I1/I2/R1/R4 的机器通道因此为空，我用 §5 的命令代替。 |
| `audit`（渲染证明） | 可用（部分） | `xcrun simctl io <udid> screenshot` 取真机渲染；**Device Hub 的窗口把 iOS App 的完整无障碍树投影到 macOS AX**，可 `press` 元素并读取角色/名称/值/启用态，作为 A2/A4/H4/I3 的独立证据。不可得：动画中间帧、Reduce Motion 开（`simctl ui` 无该项）、合成键盘输入（`type_text` 报 `delivered 0 of 14 character(s)`）。 |
| `judgment` | 我的判断 + 代码行与量测 | 见 §3。 |

## 2. 验收矩阵

| 单元 | 状态 | 证据 |
|---|---|---|
| 名册 · 冷启动 → 828 会话 · 浅色 | ✅ 最终构建 | `ui-…-roster-cold-start-final.png`；日志 `LINK state=live` (+0.451s) → `m=session.list` (+0.554s) → `ACTION session.list -> 828` (+0.844s) |
| 名册 · 同上 · 深色 | ✅ | `ui-…-roster-populated-dark.png` |
| 名册 · 未连接（重试中） | ✅ | `ui-…-roster-not-connected.png` |
| 名册 · accessibility XXXL | ✅ 最终构建 | `ui-…-roster-axxxl.png`（状态条渲染 `● live`，单行高度） |
| 名册 · 修复前的"名册未拉取"谎言 | ✅ 缺陷留证 | `ui-…-roster-not-fetched-bug.png`（`0 sessions` + "The host answered…"，而 host 有 834 个会话；日志无 `session.list`） |
| 名册 · 搜索有文本 / 无命中 / running 筛选中 | ⚠️ 仅种子构建证据 | 本机无 Simulator.app、无手势与键盘注入通道。**未证明** |
| 详情 · 推入 + 状态条 + 空 transcript + 禁用 Send | ✅ | `ui-…-detail-pushed.png` |
| 详情 · 返回按钮与标题未被遮挡 | ✅ | `ui-…-detail-back-button-fixed.png` |
| 详情 · 两块 chrome 面板同外轨（F2 复验） | ✅ 最终构建 | `ui-…-detail-composer-track.png`；量测：状态条与 composer 外缘均 15.67pt，字段 24.0pt |
| 详情 · accessibility XXXL（输入框不被挤死） | ✅ | `ui-…-detail-axxxl.png`；量测输入框宽 273.3pt |
| 详情 · 流式输出 / 工具调用 / 审批卡 / re-syncing | ❌ 未证明 | 需要 host 侧事件（审批事件、断线重连窗口），本机无法制造 |
| 配对 sheet · 未配对 / 已配对 / 零签名器分支 | ✅ | `ui-…-pair-sheet-light.png` + 写者取证 `08/09/10-*.png` |
| 日志 sheet | ✅ 最终树 | `ui-…-log-sheet-light.png`；AX 树出现 `file/path/lines=32/traffic/last lines`，证明 `dshChrome()` 迁移后 sheet 仍呈现 |
| 连接（origin）sheet | ❌ 未证明 | 需要点击；Device Hub 侧栏停在无选中设备状态，我没有继续 |
| Scanner sheet | ❌ 未证明 | 模拟器 `ScannerView.isSupported == false`，入口按钮本身不出现 |
| 375pt（iPhone SE 3 代） | ⚠️ 仅修复前构建 | 修复只增加尺寸约束（`fixedSize`/`ViewThatFits`），默认字号几何一致；未在最终构建重跑 |
| Reduce Motion 开 | ❌ 未证明 | `simctl ui` 不支持 |
| VoiceOver 全流程 / 真机手势 / 滚动帧率 | ❌ 未证明 | 无真机、无手势注入 |

## 3. 逐规则判定

| id | 判定 | 证据与说明 |
|---|---|---|
| A1 | 通过 | 面板、列表卡片、行内容、输入条共享同一条内容轨道；量测：面板与卡片外缘均 16pt。 |
| A2 | **fail → 已修复并复验** | F2：composer 玻璃外缘原为 8pt、状态条为 16pt。修后两处均 **15.67pt**（0.33pt 为 1pt 内描边抗锯齿落点），字段落在 24pt（外 16 + 内 8，写明的嵌套内缩）。 |
| A3 | 通过 | 组内间距一律 `DS.Space.xs/s`，组间一律 `DS.Space.xl`；无裸 gap 字面量。 |
| A4 | 通过 | 过滤 chip 两态帧逐像素相同（量测 271.0–369.7pt，delta 0.0）；徽章进出由文本行高决定、行高不变；`re-syncing` 不再预留 88pt。 |
| A5 | **warn → 已修复并复验** | F4：AX XXXL 下状态条原渲染成 `live…Xu2C`。修后渲染 `● live`（干净、无省略号），面板回到单行高度；身份信息改由 Origin sheet 的 `device` 行承担（AX 下不限行数）。根因不是 `lineLimit` 而是旁边 `Spacer` 抢余量，已用 `layoutPriority(1)` 一并修正，默认字号下逐项不变。 |
| R1 | 通过 | 无"页面私有克隆既有共享组件"：徽章 `DSBadge`、空态 `DSEmptyState`、按钮 `DSActionButton`、sheet 骨架 `DSSheetScaffold`。 |
| R2 | **warn，显式豁免** | `sectionLabel`/`field`/`divider` 在 `RootView`、`PairingView`、`LogView` 各一份。豁免理由：`DesignSystem` 中**无该组件可克隆**，被复制的是令牌拼出的几何；提升为 `DSField` 需在一轮内跨三个归属者改动，收益纯维护性。记为"建议且推迟"，非静默跳过。 |
| R3 | 通过 | 四个动作按钮全部来自 `DSActionButton`/`DSIconButton`，loading/disabled 由组件统一；AX 投影确认禁用态。 |
| R4 | **warn → 已修复** | `RootView.swift:258` 曾硬编码 `frame(width: 96)`，同仓另两处用 `DS.Space.xxl * 3`。已统一为令牌表达式（数值恒等：24×3 = 96，渲染不变）。 |
| M1 | 通过 | banner / 审批卡 / transcript 行 / Stop 按钮的进出都是同一对 transition，退出动画结束前不卸载。 |
| M2 | 通过 | 每条都是同一 origin/轴/距离的反向：banner `.move(.top)+opacity`、审批卡 `scale(0.98, anchor:.top)+opacity`、行进 `offset(y:8)+opacity`、Stop `scale(0.9)+opacity`。 |
| M3 | 通过 | 名册的条改挂在 chrome 流里，出现时把内容一起下压而不是覆盖；行数变化不改行高。 |
| M4 | 通过 | 输入条始终是根 VStack 末项（底锚），两张条只压缩 ScrollView；sheet 进出由系统配对。 |
| M5 | **代码级通过，渲染未证明** | `reduceMotion` 分支齐全（去位移与缩放、保留透明度与布局连续性、滚动重钉不带 `withAnimation`），但本机无法注入 Reduce Motion。 |
| H1 | 通过 | 四级可分：L1 会话 id / L2 相对时间 / L3 计数与字段名 / L4 徽章与帮助。 |
| H2 | 通过（judgment） | 最高饱和度只出现在有界区域（主按钮、accent 作者标签）；三块 chrome 面板不参与内容竞争。 |
| H3 | 通过 | 行内 id 与时间 4pt，行间约 80pt + 分隔线；组内 8pt、组间 24pt。 |
| H4 | **fail → 已修复并复验** | F1：冷启动时 `.task` 在链路仍 `connecting` 时调 `refreshSessions()`，因 `!isLive` 返回且**再无重试**；界面显示 `0 sessions` + "The host answered, and its session roster is empty"，而 host 有 834 个会话，日志里没有任何 `session.list` 帧。修后（链路转 live 触发 + `rosterAsked` 未知态中性文案）：日志 `live` (+0.451s) → `session.list` (+0.554s) → 828 行 (+0.844s)；`live-unpaired` 被拒时显示中性的 "Listing sessions"。 |
| C1 | 通过 | 页面内已无内联色相（§5 命令），全部走语义令牌。 |
| C2 | 通过 | 大面积一律低饱和（`#f7f8fa` / `#171719`）；高饱和只在有界徽章与主按钮。 |
| C3 | 通过 | 文字令牌两种外观均 ≥4.5:1（§4）；画布微渐变仅在 accent 同色系内。 |
| C4 | 通过（judgment） | supporting（`#5b6478`）只用于 13pt 作者标签，未压过 accent。 |
| I1 | 通过 | 无 emoji、无文字符号当图标（ripgrep 命中仅注释里的 `→`）。 |
| I2 | 通过 | 16 个字形全部是 SF Symbols，同一语义同一符号（清单见 §5）。 |
| I3 | 通过 | 图标按钮全部有 `accessibilityLabel` 与 44×44；AX 投影独立确认 `AXButton = "Log"`、`"Unpair this phone"`、`AXTextField = "Search sessions"`、`AXButton label="Show only running sessions" value="off"`、行标签合并为 `<id>, not running, updated 2 hours ago`。 |

## 4. 颜色角色实测对比度（sRGB 相对亮度；正文 4.5:1、图形 3:1）

| 令牌 | 用途 | 浅色 | 深色 |
|---|---|---|---|
| `onSurface` | 文字 | 14.24 | 16.13 |
| `secondaryLabel` (0.75) | 文字 | 5.49 | 8.35 |
| `tertiaryLabel` (0.65) | 文字 | 4.70 | 7.36 |
| `accent` `#435FEF` / `#7C91FF` | 文字·图形 | 4.79 | 6.27 |
| `onAccent` on `accentFill` | 文字 | 5.09 | 5.09 |
| `warning` `#9A6410` / `#E0A83A` | 文字·图形 | 4.70 | 8.38 |
| `ok` 图形 / `okText` 文字 | — | 3.17 / 4.98 | 8.97 |
| `neutral` 图形 / `neutralText` 文字 | — | 3.06 / 4.69 | 4.63 |

> 相对 palette 源（`dsh-skins/custom-theme.ts`）有一处刻意偏离：浅色 accent 由 `#4d6bfe` 调到 `#435FEF`。
> 原因：`#4d6bfe` 在画布上只有 4.07:1、白字压它 4.33:1，两处都不到 AA；`#435FEF` 是同色系最小调暗步长
> （画布 4.79、白字 5.09），肉眼几乎不可分辨。

## 5. 代码通道的可复核命令

```
node scripts/kfl.mjs scan Remote/App        → 0 active / 0 waived | PASS（= 零覆盖）
grep -n "Color\.\(red\|blue\|green\|orange\|purple\|teal\|gray\|yellow\)" Remote/App/*.swift | grep -v DesignSystem
                                            → 空（C1）
grep -n "0x[0-9A-Fa-f]\{6\}" Remote/App/*.swift | grep -v DesignSystem
                                            → 空（C1/R4）
rg '[\x{1F300}-\x{1FAFF}\x{2600}-\x{27BF}\x{2190}-\x{21FF}]' Remote/App -g '*.swift'
                                            → 仅 2 处注释里的 →（I1 通过）
grep -ohE '(systemName|systemImage): "[^"]*"' Remote/App/*.swift | sort -u    → 16 个 SF Symbols（I2）
grep -n "96" Remote/App/*.swift | grep -v DesignSystem                        → 修复后为空（R4）
cd Remote && xcrun swift test               → Test run with 39 tests in 9 suites passed
make check                                  → 结构校验通过 + 39 tests passed
```

## 6. 发现清单（全部处置完毕）

| # | 级别 | 位置 | 观测 → 期望 | 状态 |
|---|---|---|---|---|
| F1 | 阻断 H4 | `SessionListView.swift` | 冷启动名册不加载却宣称"host 名册为空"（日志无 `session.list` 帧）→ 链路转 live 即拉名册，未知态用中性文案 | ✅ 已修，最终构建日志+截图复验 |
| F2 | fail A2 | `SessionDetailView.swift` | composer 玻璃外缘 8pt vs 状态条 16pt → 同一条外轨 | ✅ 已修，量测均 15.67pt |
| F3 | warn | `SessionDetailView.swift` | 会话 id 在行内中段截断（保尾部）、在导航标题里尾截断（丢尾部）→ 同一策略 | ✅ 已修（principal 工具栏项 + `.truncationMode(.middle)`） |
| F4 | warn A5/H4 | `RootView.swift` | AX XXXL 下标签被压成 `live…Xu2C` → 身份可读 | ✅ 已修：AX 下只显示状态词 `live`，身份移交 Origin sheet；根因 `Spacer` 抢宽用 `layoutPriority(1)` 修正 |
| F5 | warn A2 | 名册节头 | 节头文字 32.7pt vs 状态条标签 34pt（1.3pt，系统 `insetGrouped` 内缩） | ⚪ **显式豁免**：不补偿内边距去掩盖（A1 的修法明令禁止 nudge） |
| F6 | warn | `PairingView.swift` | `backing` 渲染成 `software P-256…ure Enclave here)` → 散文换行、只让标识中段截断 | ✅ 已修：`.prose` / `.identifier` 显式分类；改后整句完整 |
| F7 | warn R4 | `RootView.swift:258` | 硬编码 `96` → 令牌表达式 | ✅ 已修（数值恒等，渲染不变） |

## 7. 明确未证明（不计入通过）

Reduce Motion 开的渲染；搜索有文本 / 筛选命中与无命中的真手势渲染；连接（origin）sheet 与它的 AX 换行；
Scanner 两个分支；审批卡、re-syncing 条、流式输出、工具调用行的渲染；Stop 按钮出现过的那一帧；
375pt 最终构建；VoiceOver 全流程；真机手势与触感；滚动帧率；所有动效的中间帧（M1/M2 由 transition 定义 +
首尾两态推得）。

**另外两条被判定接受、不算缺陷的取舍**（写在这里以免被当成遗漏）：
- 日志 sheet 的 `traffic` 汇总是中段截断的机器字符串（`traffic sent=25…f recv=89355B/5f`）。同一份数据在
  下方 "last lines" 里以完整行出现，信息未丢失。
- AX5 下名册行的相对时间会尾截断（`37 minutes a…`）；"37 minutes" 是语义主体，"ago" 由上下文承担。

## 8. 交付与提交

- 提交：`Remote/App/*.swift`（六个视图 + 外壳 + 设计系统）、`Remote/project.yml`、
  `Remote/DSHRemote.xcodeproj/project.pbxproj`（仅由 `xcodegen generate` 产生）、`Remote/Package.swift`、
  `docs/ui-liquid-glass.md`、`docs/ui-liquid-glass-audit.md`、`docs/evidence/ui-2026-10-16-*.png`、
  `.agents/notes/implemented/feature/2026-10-16-liquid-glass-design-system.md`。
- 未推送；未创建任何 profile；未改动 `Remote/Sources/RemoteKit/**`（协议核心一行未动）。

> 2026-10-26 追记（只追加一行，不改上文）：本页开头与 §8 引用的证据集 `evidence/ui-2026-10-16-*.png` 已在提交 `82d09fe` 随「只留被点名的证据」那次清理删除，仓内不再有这份证据，本文的通过结论因此缺证明。证据引用的处理与取代关系见 [Agent Note: 交付状态与证据引用是散文，没有门禁看管](../.agents/notes/proposed/simplification/2026-10-26-prose-status-and-evidence-claims-have-no-gate.md)。契约 [ui-liquid-glass.md](ui-liquid-glass.md) 正文未改。
