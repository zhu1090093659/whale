# Agent Note: 中性色改为品牌色相色阶

Status: implemented

## Problem

界面的中性色一直是散值：[DesignSystem.swift](../../../../ios/App/DesignSystem.swift) 里画布与卡片是纯白 `#FFFFFF`，`surface2` 是一层淡蓝 `#EFF6FD`，`separator` 又深一点，正文是一枚蓝灰 `#2B4258`，次级与末级文字靠 `onSurface` 现算 0.80 / 0.74 的透明度。这些值与品牌 `#4176E6` 只是"差不多蓝"，没有一个共同口径，也没有一张能查的表。产品侧要求把纯白与纯灰全部换掉：以品牌基准色生成一条从近白到近黑的色阶，界面里每个背景、表面、边框、文本都从这条色阶取色。

## Decision

品牌 hex 取 `#4176E6`（沿用 [brand-blue-4176e6](2026-10-19-brand-blue-4176e6.md) 定下的锚点，开工前与 owner 确认）。中性色改成十二档色阶：色相取 `#4176E6` 的 Lab 色相 -72.2°，`L*` 决定在亮度轴上的位置，`C` 收色度——近白端 1.2、正文带 16.0、近黑端 13.0。表里每一行就是 `DSColor` 里的一个 `static let`：

| 档 | 角色 | light | dark | L* (l/d) | C (l/d) |
|----|------|-------|------|----------|---------|
| 1 | `surface1` | `FEFEFF` | `1F2230` | 99.6 / 13.5 | 1.2 / 10.5 |
| 2 | `canvas` | `F9F9FE` | `181A26` | 98.0 / 9.5 | 2.6 / 9.0 |
| 3 | `surface2` | `F1F2FA` | `282B3C` | 95.5 / 18.0 | 4.4 / 12.0 |
| 4 | `separator` | `DFE0EF` | `3E4156` | 89.5 / 28.0 | 7.8 / 13.5 |
| 5 | `glassStroke` | `D2D3E4` | `494C63` | 85.0 / 33.0 | 9.0 / 14.0 |
| 6 | `disabled` | `86889E` | `75778C` | 57.2 / 50.5 | 12.4 / 12.5 |
| 7 | `neutral` | `818399` | `7C7F93` | 55.4 / 53.5 | 12.6 / 12.0 |
| 8 | `neutralText` | `686A81` | `9B9DAF` | 45.5 / 65.0 | 13.6 / 10.5 |
| 9 | `tertiaryLabel` | `60637A` | `A3A5B8` | 42.5 / 68.0 | 14.0 / 10.5 |
| 10 | `supporting` | `50536B` | `B1B2C4` | 36.0 / 73.0 | 15.0 / 9.5 |
| 11 | `secondaryLabel` | `3F435C` | `C4C5D4` | 29.0 / 80.0 | 16.0 / 8.0 |
| 12 | `onSurface` | `26293C` | `EBECF6` | 17.0 / 93.5 | 13.0 / 5.5 |

三条具体决定：

- **画布离开纯白**。`canvas` 取第 2 档 `#F9F9FE`，卡片取第 1 档 `#FEFEFF`（永远比画布浅一格，深色下则深一格），整屏因此带一层极淡品牌色。这是开工前交给 owner 的二选一（"近白档怎么落地"），选的是"完整 12 档色阶，画布改近白"。
- **次级/末级文字从透明度改成色阶档位**。以前是 `onSurface.opacity(0.80 / 0.74)`，只在一个底上成立；现在是第 11 / 第 9 档实色，可以直接量。
- **正文走到近黑**。`onSurface` 从旧的蓝灰（10.38:1）换成第 12 档 `#26293C`（13.66:1 on `canvas`），这是"近黑"在色阶上的落点。

实测对比度（sRGB 相对亮度，压在各角色真实合成面上；浅色 / 深色）：

| 角色 | on `canvas` | on `surface2` |
|---|---|---|
| `onSurface` | 13.66 / 14.71 | 12.85 / 11.90 |
| `secondaryLabel` | 9.23 / 10.11 | 8.68 / 8.18 |
| `supporting` | 7.17 / 8.26 | 6.74 / 6.69 |
| `tertiaryLabel` | 5.62 / 7.11 | 5.28 / 5.75 |
| `neutralText` | 5.04 / 6.45 | 4.74 / 5.22 |
| `neutral`（图形） | 3.55 / 4.38 | 3.34 / 3.54 |
| `disabled` | 3.32 / 3.93 | 3.12 / 3.18 |

两条 hairline 仍是装饰线：`separator` 压 `canvas` 1.25:1（深色 1.73:1），`glassStroke` 1.41:1（深色 2.06:1），与上一版同一档，不参与 3:1。品牌色一族随新画布重测：`accent` 4.04:1（深色 8.97）、`accentText` 4.82:1 on `canvas` / 4.54:1 on `surface2` / 4.60:1 on `accentField`（深色 11.84 / 9.58 / 10.91），AA 保住。

## Alternatives considered

- **画布与卡片保持纯白，只换 `surface2`/`separator`/正文（"保守档"）**。被否：要求是背景、表面、边框、文本全部走色阶，留着纯白等于色阶顶端没有落点。owner 在两个选项里选了完整色阶。
- **色阶在大面积上用高饱和品牌色**。被否：[ui-liquid-glass.md](../../../../docs/ui-liquid-glass.md) §4.5 的规则是大面积低饱和、高饱和只出现在有界徽章与主按钮；这一版靠色度 1.2–16 表达品牌，不靠亮度冲击。
- **保留 `secondaryLabel`/`tertiaryLabel` 的 opacity 写法，只换 `onSurface`**。被否：透明度只在某一个底上成立（同一个 0.80 在画布、卡片、玻璃上量出三个值），而色阶已经给出对应档位，没有理由再算一次。
- **让 `onSurface` 停在旧的 `#2B4258`（10.38:1）**。被否："近黑"是这次要求的暗端，旧的蓝灰只是色阶第 10–11 档附近的一个散值，留着它色阶就断在中间。
- **把色阶做成运行时从 hex 生成的函数**。被否：本轮是一张静态色板，12 个值都要能在注释里逐条对标对比度；生成器会把 Lab 数学和它的测试带进 App，收益不抵成本。要重新生成时改的是这张表。

## Consequences

- 整屏变深：正文从中等对比走到近黑，两个外观的文字都更实。这是知情取舍——owner 要的是"近黑"而不是"蓝灰"。
- 浅色下徽章淡染文字（`badgeFill`）的对比度随新画布略降，例如 ok 4.52:1、warning 3.94:1；数值已在代码注释更新。需要 AA 的徽章仍走 `isFilled`。
- **发现的遗留缺陷，本轮不改**：`onAccentMuted` 的注释声称压在 `accentFill` 上 5.84:1，实测为 2.61:1（`#1E3F56` on `#4176E6`，深色 `#1C3B54` 2.75:1），而调用点 [DesignSystem.swift](../../../../ios/App/DesignSystem.swift) 第 746 行正是实心徽章的文字。这个值本轮没有动，换色也没有让它变好；修它要在"改填充色"和"改标签色"之间选一个，属另一次变更。
- 深色外观只做了计算量测，没有真机渲染证据：本机只有一台真机，没有 CLI 切外观的手段（`devicectl` 没有 appearance 子命令）。深色那一列数字是算出来的，不是看出来的。
- `App/`（根包的测量 App）用系统 `.secondary` / `.gray`，不属于遥控器界面口径，未动。

## Verification

- 构建：`cd Remote && xcodebuild -project Whale.xcodeproj -scheme Whale -sdk iphoneos -destination 'generic/platform=iOS' -configuration Debug -derivedDataPath build/DerivedDataRamp DEVELOPMENT_TEAM=P7595YVTRB build` → `** BUILD SUCCEEDED **`。
- 真机（iPhone 17，UDID `00008150-001C225C3EBB401C`）安装、启动、截图，见 `docs/evidence/2026-10-19/2026-10-19-brand-neutral-ramp-light.png`（`docs/evidence/` 不入库，截图只在本机，故这里不写链接）；截图像素实测：顶部画布 `#F9F9FE`、卡片 `#FEFEFF`、行分隔 `#E9E9F0`——色阶确实上屏，不是只改了源码。
- `make structure` 通过；`cd Remote && xcrun swift test` → `Test run with 568 tests in 81 suites passed`（本轮只改颜色常量，用例集合未动）。
