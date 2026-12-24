# Agent Note: 已交付又退役的提案要互相指路

Status: proposed

## Problem

[proposed/feature/2026-10-18-ios-agents-directory.md](../feature/2026-10-18-ios-agents-directory.md) 的第 3 行仍是 `Status: proposed`，但正文记的是 M1a 到 M10 的全部落地（第 22 行起逐段「已落地」「随后落地」「落地」）。第 24 行还写着「它仍是 `proposed`，因为界面（M1b）还没到」，而紧接着第 28 行就是 M1b 在设备上真实渲染的记录。

更硬的一条：那份提案正面引用 `RemoteKit/AgentDirectory.swift`（226 行）作为实现的证据，而该文件已经不存在——[squads 记录](../../implemented/feature/2026-10-21-ios-squads-agents-tab.md) :21 与 :37 记着把它连同四个界面文件、两份测试一起删掉了。同一份提案今天会让人以为「还没做、还能做」，而它描述的设计已经交付并且已经退役。

两件事同时缺位：

1. 取代关系只写了半边。squads 记录 :22 只链到 [Agents 页删掉宿主状态卡](../../implemented/simplification/2026-10-18-agents-host-card-removed.md)，没有链回这份提案；提案也没有一句指向 squads 记录。
2. 冻结文档还停在旧状态：[plan-ios-agents.md](../../../../docs/plan-ios-agents.md) :3 写着「状态：未实现」。docs 是冻结历史，按规则不得原地改写，所以这一半只能由 notes 侧承担。

顺带暴露一条规则冲突：`.agents/notes/README.md` 第 73 行说「记录里的事实随实现同步更新」，而 implemented 目录的冻结口径说「决策本身不再改」。两条都成立但需要一个边界，否则下一个人不知道改到哪一步算越界。

## Proposal

只做加链与改状态，不移动文件、不删正文：

1. 文件路径不动。它是 `docs/plan-ios-agents.md` :3 与 `docs/plan-ios-rooms.md` :93 两条冻结链接的目标，一移动 `make structure` 立刻红且无法在 docs 侧修复。
2. 提案第 3 行保留 `Status: proposed`（目录与 Status 必须一致），在正文顶部加一句：「该设计已交付并于 2026-10-21 被 squads.v1 退役，取代关系见 squads 记录」。`proposed/` 的定义是「未实现的提案」，而这份文件现在的事实是「已实现且已被取代」——把它写成一句显式说明，是这套生命周期能表达这件事的唯一方式。
3. squads 记录加一条入链指向这份提案，写明「被退役的是这条设计」，满足 ``.agents/notes/README.md` 第 75 行的取代检查。
4. 把 `.agents/notes/README.md` 第 73 行的措辞收窄成一条可执行的边界：``implemented/`` 里可以更新的是事实陈述（新增互链、标注「该读法已随文件删除」），不可以改的是当时的取舍与放弃的备选；`proposed/` 允许补状态说明。

## Alternatives considered

- **把提案移到 `implemented/` 或 `archived/`**：路径一改，两条冻结文档里的相对链接就断，而 docs 不许改写，`make structure` 会永久红。这不是保守，是这套目录布局唯一可行的选择。
- **把提案整份删掉**：它是「卡即成员」设计唯一的完整论证，而 squads 记录只说了为什么退役、没说被退役的设计长什么样。
- **改 `docs/plan-ios-agents.md` 的状态行**：docs 是冻结历史，规则明确禁止原地改写；修正只能落在 notes 侧。
- **不动，只在这里记一笔**：下一轮勘察会再报同一件事，而这正是规则第 75 行要的取代检查没做时的后果。

## Acceptance criteria

- `grep -rn 'ios-agents-directory' --include='*.md' .` 的入链里出现 squads 记录。
- 提案正文不再把 `AgentDirectory.swift` 当作现存文件正面引用；顶部有一句取代说明。
- `.agents/notes/README.md` 第 73 行的措辞能同时解释「squads 记录加了一条事实互链」与「旧记录的取舍不许改」。
- `make structure` 绿，相对链接条数增加且全部指向真实路径。

## Risks

- 给 implemented 记录加链，是把「冻结」从绝对改成「决策冻结、事实可补」。边界写进 README 是这次提案的一半内容；边界模糊时，下一轮就会有人拿它去改写旧记录的取舍。
- 提案里保留 `Status: proposed` 会让只看 Status 的人继续误读，只能靠正文第一句兜。若将来需要机器可判定的状态，这套生命周期要加第五种取值——那是一次更大的规则变更，不在本轮。
