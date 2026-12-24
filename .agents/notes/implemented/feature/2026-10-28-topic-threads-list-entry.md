# Agent Note: 从会话栏找回历史话题线程

Status: implemented

## Problem

新开一条话题线程（§21 的 `session.fork`）之后返回父会话，想再回到那条线程继续聊时没有入口：唯一的入口是转写里那张内联头卡，而它画在 fork 点（`atSeq` 为空时画在转写末尾），一旦滚走或被后来的行顶下去，就再也找不回来。用户 2026-10-27 报告并要求把历史线程放进会话栏那个已有菜单（当时里面只有子代理 runs 与后台 jobs）。

## Decision

**在 `Session readouts` 菜单里加第三行 `Topic threads`，点开一张本机账本清单，行样式与子代理那张表同形。**

- 清单只列**当前会话** fork 出来的线程（`store.topicThreads(for:)`），与子代理 runs 同口径；跨会话的线程回各自父会话看。用户 2026-10-27 拍板。
- 转写里的内联头卡**保留**：它回答"这条线程是从哪一句切出去的"，清单回答"我刚刚那条线程在哪"，两件事不互相替代。用户同日拍板。
- 行上只说本机能证明的事：标题走 `titles → fork 摘要 → id 尾 8 位` 三段回落（与头卡同一规则），元信息与头卡逐字同形（`Topic thread` / `On this phone` / 相对时间），状态词只有一个二值：`sessionRun.isRunning` 为真才显示 `running`。账本里没有"结局"，就不造"已结束"这个词。
- 第三行恒出现，不像 jobs 那行按 host 能力判存缺：账本是本机的，没有能力可判；空清单用空态说话。
- 标识符与既有表分开：`topic-thread-row-<id>` / `topic-threads-empty`，不复用 `thread-row-` / `threads-empty`——后两者是子代理表的，且被 UI 用例按前缀计数。
- 行的打开沿用既有 `openThreadSessionID` 推送通道：先关表再推页，因为一个 store 只持一页，会话页不该活在表里。

## Alternatives considered

- **只靠内联头卡，不加入口**。被否：这正是用户报告的缺陷——头卡在转写里，滚走即失联。
- **列这台手机上所有线程（行上标父会话名）**。被否（本次）：清单变长、要多读父会话名字，而"我刚刚那条"始终在最近的父会话里。
- **把内联头卡降级为纯说明，入口只留清单**。被否：切点处的上下文会失去直接跳转，两者回答的问题不同。
- **复用 `ThreadsSheet` 与 `ThreadRow`**。被否：那张表读的是宿主送来的子代理运行（`SubagentThread` 带状态、事件数、耗时），话题线程是本机账本，没有这三个值；硬塞等于伪造"结局"。
- **在会话栏再加一枚图标**。被否：栏上控件簇上限是两枚（UI 审计 F2），新入口只能进菜单。

## Consequences

- 会话栏多一行、多一张表，控件数不变；`DebugSheetHook` 多一个 `topic-threads` 取值，DEBUG 启动可直开这张表。
- 行宽照子代理表在表内全宽，不套转写里的 `contentColumn` 封顶：对齐的是表自己那一列。
- 真机/模拟器侧的判定标识符：`session-readouts` → 行 `Topic threads` → 表 `Topic threads` → 行 `topic-thread-row-<id>` → 目标会话页。
