# Agent Note: 图标体系从 SF Symbols 迁到 iconoir-swift 的 outline 字形

Status: implemented

## Problem

用户要求："集成 iconoir-swift，我们将图标更换为这个包里面，outline 风格中合适的图标。"

改动前的事实（`grep` 计数，不是估计）：`Remote/App` 有 60+ 处 `Image(systemName:)` 与 `Label(_:systemImage:)`，另有四个设计系统组件（`DSBadge`、`DSIconButton`、`DSEmptyState`、`DSActionButton`）把图标当 `String` 收下，合计 120 处 `systemImage:` 实参；语义图标还有两处是枚举属性（`DSStatusRole.symbol`、`AppTab.symbol`）。`Remote/Sources/RemoteKit/ToolKind.swift` 与 `Transcript.swift` 也各暴露一个 `symbol: String`，但那是协议核心的公开面。

## Decision

- **依赖只进 App target**：`Remote/project.yml` 的 `packages` 加 iconoir-swift（`from: 7.5.1`），只有 `targets.Whale` 依赖 `Iconoir` 产品；`Whale.xcodeproj` 由 xcodegen 重生成。**`RemoteKit` 不链它**，协议核心保持"零 UI 依赖"这条不可商量的约束（见 [Remote/README.md](../../../../ios/README.md)）。
- **一条绘制入口**：`Remote/App/DSGlyph.swift` 的 `DSGlyph(_ icon: Iconoir, size: CGFloat = 16)`，内部 `asImage.resizable().scaledToFit().frame(...)`；`asImage` 自带 `.renderingMode(.template)`，颜色一律由调用点的 `foregroundStyle` 决定，组件不选色。
- **类型取代字符串**：`DSStatusRole.symbol`、`AppTab.symbol` 改成 `Iconoir`；四个组件的 `systemImage: String?` 改成 `icon: Iconoir?`，**参数名一并改**，不留 String 逃生口——参数存 Iconoir 却仍叫 `systemImage` 会让每个后来者读错一次。
- **只用 regular（outline）**：禁止一切 `…Solid` 后缀。原有用 `.fill` 表达选中/强调的地方（`largecircle.fill.circle`、`checkmark.circle.fill`、`line.3.horizontal.decrease.circle.fill`、`hand.raised.fill` 等）改为 outline 字形 + tint/背景承载状态。
- **协议核心不动**：`ToolKind.symbol` 与 `TranscriptItem.Author.symbol` 保持 `String`，由消费它们的视图文件写私有映射（`ToolCardView` 的 `ToolKind.glyph`、`SessionDetailView` 的 `TranscriptItem.Author.glyph`）。
- **平台自绘项保留系统符号**：List/NavigationLink 的 disclosure、`.searchable` 搜索框内部图标、系统菜单自动打的勾，都由 UIKit/SwiftUI 自绘，替它们要绕开平台 API 且会被系统覆盖，因此不碰。

## Alternatives considered

- **只换显眼的几处**（Tab 栏、空态、卡片角标）。否决：Tab 与页面内字形风格会直接割裂，而"换图标"的收益正来自一致性。
- **选中/强调态用 Iconoir 的 solid 变体**。否决：那等于让一个 App 长期混排两种风格；并且用户明确要 outline。
- **保留 `String` 参数、用 `Iconoir.image(from:)` 按名字取图**（包里有这个 API）。否决：那些字符串是 SF 的名字，换成 kebab 名字后仍然是没有类型检查的字符串，等于把两套命名都留在代码里。
- **把 Iconoir 放进 RemoteKit 供两处 `symbol` 复用**。否决：见上，协议核心不许有 UI 依赖。
- **不引依赖，把用到的约 41 个 SVG 抠进 App 自己的 asset catalog**。技术上可行且能省掉整包体积（见 Consequences），但用户指名要"集成这个包"，所以按用户的形态落地；这条留作体积成为问题时的下一步。

## Consequences

- **包体积**：`Iconoir_Iconoir.bundle` 在 App 里占 4.9 MB（整包 1000+ 个 SVG imageset 全在）。Whale 原本以"2.2 MB，链路框架一个不链"为证据，这次是首次为 UI 付出这个量级的资源体积；若以后要瘦身，路径是上面的抠图方案。
- **不再随 Dynamic Type 缩放**：`DSGlyph` 用固定点尺寸，SF Symbols 原先跟随字体。当前按视觉重量分了 11/13/15/17/19/24 六档，**未做无障碍大字号下的实测**，这是本轮明写的未证明项。
- **近似替换 30 余处**，语义有损最明显的几处：`qrcode.viewfinder → .scanQrCode`（包内无取景框+码的组合名）、`rectangle.split.3x1 → .viewColumns3`、`hand.raised.fill → .handBrake`、`flag.checkered → .whiteFlag`、`stop.circle(.fill) → .pause`、`tag → .label`、`doc.on.clipboard → .copy`、`person.2.slash → .peopleTag`。
- **验收**：带签名 `xcodebuild` 通过；装到真机 iPhone 17（`00008150-001C225C3EBB401C`），以 `-WhaleTab tasks|agents|settings` 与 `-WhaleSession first` 启动逐屏核对 Sessions / Tasks / Agents / Settings / 会话详情五屏字形；`make check` 通过（568 个测试 + 结构校验）。
- 迁移后 `grep -rn "systemName|systemImage|Solid" Remote/App` 三者计数均为 0。