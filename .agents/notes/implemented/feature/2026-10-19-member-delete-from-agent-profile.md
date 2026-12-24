# Agent Note: 成员档案页的删除，级联子卡且不碰预设

Status: implemented

## Problem

成员档案页（`Remote/App/MemberDetailView.swift`）能改执行参数、卡面与部门，却没有删除入口：
一个成员卡只能回到任务看板、打开同一张卡的详情 sheet 才删得掉。而「删掉这个 Agent」恰好最容易
在档案页被想到——这一页就是这张卡的说明书。

三件事同时成立，才谈得上做对：

1. 一张成员卡是一张看板卡。删除就是 `board.v1` 的 `delete`，不是 `agents`/`preset` 的写路径：
   删卡不能顺手删掉这套编制的预设。
2. 宿主拒绝删还挂着子卡的卡。所以「删这个 Agent」必须先把子卡删掉，而这个先后顺序、以及中途
   被拒时「已删几张」，都要能核对，不能一句「失败了」带过。
3. 子卡数量必须在确认之前说出来，且来自当前快照——猜一个数字等于让操作者同意一件没被描述的
   事。

## Decision

**删除计划是纯函数**：`BoardRules.memberDeletion(in:memberID:)` 返回 `BoardRules.MemberDeletion`，
它的 `actions` 就是「先按 id 升序逐张删子卡、最后删成员卡」的完整写入序列，每一项都是
`BoardAction.delete`。视图不自己拼顺序，只按这份列表逐条 `board.apply`——于是「客户端只会发
delete」这件事由类型与测试守住，而不是靠读视图代码相信它。

**子卡取整份快照里 `parentId` 指向该成员的卡**，含已归档的（`archivedChildCount` 会在确认文案里
点名「其中 N 张已归档」）：宿主的门槛问的是账本里还有没有子卡，归档只是把行从列上拿走。级联
只做一层：更深的卡由宿主按自己的深度规则拒绝，客户端把宿主原话照抄出来，不猜。

**确认与拒绝的措辞也放在 `BoardRules`**（`deletionActionTitle` / `deletionMessage` /
`deletionRefusal`），与既有的 `permissionReason` 同一个先例：它们是被测试断言的业务措辞，不是
视图里的字符串。拒绝行按 `failedAt` 给出「已删 M 张、第 M+1 张被拒」或「子卡全删完、成员卡本身
被拒」，并把 `board.errorMessage`（宿主原文）整句附在后面。

**确认框在档案页上只有一个**（`.confirmationDialog`，`pendingDeletion` 用 item 语义），按下的那一
刻把计划快照下来：之后再加进来的子卡不会因为「重新读一遍快照」而被无声删掉。

**成功即离开档案页**（`path.removeLast()`），与任务 sheet 删除后的 `dismiss()` 同一行为；同时
`AgentLocalSessions.forget(memberID:)` 清掉本机为这个成员建的会话映射——那张卡在宿主上没了，
留着它只会让某条会话的 info 按钮打开一个「这个成员不在看板上」的页面。

**宿主不可用就是禁用态**：`board.availability.isUnavailable`（宿主从未公告 `board.v1`）时按钮
禁用，下面一行直说是这条原因，而不是让一次点击落空。

**DEBUG 钩子**：`-WhaleAgentsDelete confirm|commit` 走与手指完全相同的一条路（同一个计划、同一个
循环、同一个确认框），供截图运行使用；它要等本页自己的表单与写入落定再弹框，因为 sheet 还在
屏幕上时弹框会被平台丢掉。

## Alternatives considered

**直接调 `agents`/`preset` 的删除接口**：用户要的是「这张成员卡下线」，不是「这套编制消失」。调
预设写路径会把一次卡操作变成一次组织架构变更，而且协议 v1 里没有这条方法——为这件事加一条
能力不值得。

**先让宿主支持「删父卡时级联」**：更省客户端代码，但要改宿主插件与协议，超出这次变更的范围；
且宿主现在的拒绝语义是「有子卡就不删」，客户端照做正好复用它自己的门槛，不需要第二套判断。

**把子卡顺序和拒绝话术写在视图里**：App 目标的视图代码在 `cd Remote && swift test` 里测不到，
顺序与措辞就只能靠人读。放进 `BoardRules` 后，删除顺序、只发 delete、确认文案含数量、拒绝进度
都能被断言。

**递归删除整棵子树**：看上去更彻底，但子卡深度由宿主决定，递归等于替宿主预判一次它可能拒绝的
写入；一层 + 照抄拒绝，比猜更符合「宿主是唯一权威」。

## Consequences

- 子卡多于一层时（宿主允许深度 > 1），删除会停在那一层被拒的卡上，页面如实报进度与宿主原话；
  要不要把级联做到任意深度，是下一次的事。
- 已归档的子卡也会被删。它们看不到（不出现在列上，也不在档案页的 Assigned work 里），所以确认
  文案会数出来；不数的代价是操作者删掉了一张自己不知道存在的卡。
- `AgentLocalSessions.forget` 只是从本机映射里去掉一个键，不碰会话、转写或宿主的任何记录：被删
  的是卡，不是它跑过的会话。
- `deletionActionTitle` / `deletionMessage` / `deletionRefusal` 成了 `BoardRules` 的公共 API，改文案
  会牵动 `MemberDeletionTests`；这是有意的，它们是被说出口的契约。
