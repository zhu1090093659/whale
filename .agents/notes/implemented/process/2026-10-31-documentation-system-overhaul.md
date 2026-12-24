# Agent Note: 文档体系全面重构与技术细节剥离

Status: implemented

## Problem

在前期演进过程中，项目根目录 [README.md](../../../../README.md) 混入了大量底层技术实现细节与特定代码构件术语（如 Swift/SwiftUI、AES-GCM-256、iCloud Keychain、ActivityKit、NavigationSplitView、256 KiB、#6FA5E0、402pt、640pt 等），削弱了顶层文档作为产品特性全景橱窗的清晰度与可读性；同时存在部分过度断言与事实偏差（如将项目 iOS 26.0 最低部署目标误写为「iOS 18 控制中心」、不准确地将 Sign in with Apple 绑定至 Secure Enclave，以及缺乏客观依据的 "120Hz"、"Sub-Millisecond"、"certified beyond WCAG AA"、"毫秒级自愈" 等宣传修饰词）。

此外，原 [README.md](../../../../README.md) 将核心产品能力中的「团队协同工作台 (Team Hub)」嵌套在多代理编排章节内部，未将其作为与会话、微前端、原生系统集成平级的顶级协同中枢予以完整呈现；文档导航也未作为独立章节明确收束。因此，需要执行全景文档体系重构，彻底贯彻「不写技术细节，只写功能特性」原则，理顺产品能力矩阵架构。

## Decision

1. **根目录 README.md 彻底面向产品功能特性精修**：
   - **全面剥离技术实现术语**：移除所有代码与底层技术专有名词，替换为用户/产品感知层面的特性描述（例如将 Swift/SwiftUI 替换为原生 iOS 体验，AES-GCM-256 与 Keychain 替换为零知识端到端加密云配对，ActivityKit 替换为灵动岛与实况活动，NavigationSplitView 替换为大屏多栏分割视窗，256 KiB 替换为轻量受控微卡片，#6FA5E0 替换为品牌蓝专属视觉，402pt 替换为单手操作黄金热区，640pt 替换为舒适阅读行宽）。
   - **纠正事实错误与夸大修饰**：将控制中心控件修正为中性的「控制中心 / Control Center」；准确将 Apple 登录描述为原生平台身份认证；将 "Sub-Millisecond"、"120Hz"、"certified beyond WCAG AA"、"毫秒级自愈" 等调整为严谨可信的「实时逐 Token 流式输出」、「流畅打字机视感」、「高对比度无障碍视效」与「后台静默自愈」。
   - **重构 7 大核心能力板块 + 第 8 节导航**：将原先嵌套的 Team Hub 独立提取为「3. 团队协同工作台 (Team Hub Workspace & Channel Collaboration)」，细化团队多维协同频道、精准句柄与智能体 @ 提及、统一可操作待办收件箱与工单联动 4 大能力卡片；将文档导航升级为第 8 节独立收束，保持中英双语卡片结构质感。
2. **docs/FEATURES.md 局部事实校正**：
   - 检查 [docs/FEATURES.md](../../../../docs/FEATURES.md)，对 L265、L303、L458 出现的 3 处 "iOS 18" 控制中心修饰进行精细校正，统一采用「ControlWidget 控制中心组件」或「控制中心 ControlWidget」客观表述，与项目最低部署目标保持一致。
3. **全链路门禁检验**：
   - 执行 `make check` 与 `make structure`，验证全量单元测试、对齐守卫、Agent Notes 规范及 850 余条 Markdown 相对链接，确保全绿通过，全文 0 emoji。

## Alternatives considered

- **在 README.md 中保留技术架构与底层实现参数**：落选。根目录 README 是面向用户、产品评估者与协作者的顶层窗口，混杂具体编程语言、私有框架类名与像素字号数值会模糊产品能力全貌；底层实现已有 [docs/ARCHITECTURE.md](../../../../docs/ARCHITECTURE.md) 与 [Remote/README.md](../../../../ios/README.md) 专职承载，应当各司其职，遵循单一职责。
- **将 Team Hub 继续保留在多代理章节作为子项**：落选。Team Hub 涵盖跨设备团队频道、@提及定向触达、工单流转与个人待办收件箱，属于团队协作层面的工作台基座，与单会话内的多代理（子线程、小队、任务看板）存在清晰的抽象层级差异。独立为第 3 板块能更清晰呈现「单会话 -> 多代理 -> 团队协同网络」的产品阶梯。
- **全仓脚本盲目全局替换 "iOS 18"**：落选。仓库历史演进与特定兼容实现注释中包含对系统 API 演进的客观记录，盲目全局替换会破坏历史事实；本次变更严格限定在 [docs/FEATURES.md](../../../../docs/FEATURES.md) 的 3 处组件描述与 [README.md](../../../../README.md)，保持最小修改面。

## Consequences

- 根目录 [README.md](../../../../README.md) 成为高质量、纯净面向产品功能特性的门面文档，中英双语结构严整，术语规范严谨。
- [docs/FEATURES.md](../../../../docs/FEATURES.md) 消除了历史遗留版本措辞瑕疵，与系统整体部署目标自洽。
- 本次变更严格限制在指定修改的 3 个文件范围内，未暂存或触碰工作区中无关的代码与工程文件。
