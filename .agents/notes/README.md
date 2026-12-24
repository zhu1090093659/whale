# Agent Notes 决策记录规则

`.agents/notes/` 是本仓库唯一的**单次变更决策记录**区。它只回答两件事：这次变更**为什么这么做**、**放弃了什么**。行为描述与操作口径归 [README.md](../../README.md)、[Remote/README.md](../../ios/README.md) 与 [docs/](../../docs/)，本目录不复述它们——一个事实只有一个家。

**语言约定**：本仓的决策载体（`docs/`）是中文，因此记录正文用中文；`# Agent Note: `、`Status:` 与目录名、类别名保持英文原样。`Remote/README.md` 用英文，那是那一块自己的约定，本目录不镜像、不翻译。

**门禁**：`make structure`（[scripts/check-structure.sh](../../scripts/check-structure.sh)）机械校验本目录的路径与头部格式，并检查文档里的相对链接是否真实存在。除它之外没有别的校验器；引用不存在的脚本或命令一律视为规则失效。

## 与 docs/ 的边界

2026-10-16 敲定，理由与被否掉的备选见 [implemented/process/2026-10-16-agent-notes-adopted.md](implemented/process/2026-10-16-agent-notes-adopted.md)。

| 归谁 | 拥有什么 | 本仓实例 |
|---|---|---|
| `docs/` | 规格、冻结契约、勘察结论、人侧协议、验收与原始证据 | `protocol-v1.md`（已冻结）、`ui-liquid-glass.md`（冻结契约）、`contract-dsh-api.md`、`measurement-protocol.md`、`m2-acceptance.md`、`ios-m2-evidence.md`、`evidence/` |
| `.agents/notes/` | 单次变更的取舍：为什么这么选、放弃了什么备选、接受了什么后果 | 本目录下的记录 |

- `docs/` 里的文件**原地不动**：它们是冻结历史与已验收证据，不迁入本目录，也不为「补一句为什么」被改写。
- 规格里已经写明的事实不在记录里复述；需要时用相对链接指过去。
- 一次变更若要改掉 `docs/` 里的某个决定，**新开一条记录**说明取代关系，并在两边互链。历史决定不得静默改写。

## 目录布局

```
.agents/notes/
├── README.md            # 本文件：完整规则
├── implemented/         # 已交付的决策；事实随代码同步，决策本身不再改
│   └── process/         # 类别目录：第一条同类记录出现时才创建
├── proposed/            # 未实现的提案，实现前在此评审（有提案时才创建）
└── rejected/            # 被否决的提案，一句话理由写在 Status 行（有否决时才创建）
```

生命周期与类别子目录都**按需要创建**，不预建空壳——空目录 git 也不跟踪；也不维护集中式索引，活跃目录树本身就是清单。

## 路径编码

- 记录路径：`{lifecycle}/{class}/yyyy-mm-dd-topic-title.md`。
- 日期是**首次提案日期**：新记录取提出当日；引用历史决策时以被引用文档自述的日期为准，必要时用 git 历史确认。
- 交叉引用一律用相对 markdown 链接（例如 `[protocol-v1](../../docs/protocol-v1.md)`，深度按记录自身的层级算），不用裸路径或编号——裸路径逃过链接检查，移动后会断。

## 生命周期

| 目录 | 含义 | `Status:` 行 |
|---|---|---|
| `proposed/` | 未实现的提案；实现前在此评审 | `Status: proposed` |
| `implemented/` | 已交付的决策；记录决定了什么、否掉了什么 | `Status: implemented` |
| `rejected/` | 被否决的提案，提案正文冻结 | `Status: rejected — <一句话理由>` |
| `archived/` | 只收从 `implemented/` 移入的低未来价值记录，封存后不再改 | 保持 `Status: implemented` |

## 类别（封闭集合）

| Class | 覆盖 |
|---|---|
| `feature` | 新的用户可见能力 |
| `bug-fix` | 修掉一个缺陷，或补上一个缺口 |
| `simplification` | 移除代码、行为或面积，而不加能力 |
| `architecture` | 交付源码的结构决策：数据链、协议、模块边界、传输 |
| `process` | 围绕代码的工具、策略与流程：门禁、脚本、发布、文档治理 |
| `testing` | 测试基础设施与策略 |

刻意不设 `refactor`：它和 `simplification` 的判据（可观察行为是否改变）重叠。类别集合封闭，新增类别必须先改本表。

## 何时写

产生或改变下列任一项的变更，必须在**同一次变更**里新增或更新至少一条记录：

- 值得维护者重访的行为契约、架构、风险边界、协议或格式；
- 流程与工具：门禁、脚本、发布、文档治理；
- 测试策略。

细则：

- 已有记录拥有该决策时，**更新那条记录**即满足要求，不建重复记录；记录里的事实随实现同步更新，决策本身不变。
- 纯机械局部修改豁免：改文案、调样式、机械重命名。
- 新记录动笔前先做**取代检查**：在 `proposed/`、`implemented/` 活跃树里搜同一决策或机制的旧记录；新决策推翻旧决策时，在新记录里链接旧记录并说明取代关系。
- 不编造备选与历史依据。重建不出来时明确写「无法重建」，不要用想象填空。

## 文件格式

每条记录的前三行固定为：

```markdown
# Agent Note: <title>

Status: <status>
```

`Status:` 与所在生命周期目录一致，不带日期、不带括号补充——日期在文件名里，其余事实在 git 里。被否决的记录，理由就是读者来找的那句话。

正文以 `## Problem` 开篇：脱离解法也能读懂的动机。随后按生命周期：

- `proposed/`：`## Proposal`，然后 `## Alternatives considered`、`## Acceptance criteria`、`## Risks`；中间可插入本次特有的技术小节。
- `implemented/`：`## Decision`（现在时，描述已交付的事实），然后 `## Alternatives considered`、`## Consequences`。**不写** `## Proposal`、`## Plan`、`## Acceptance criteria` 这类提案期标题。
- `rejected/`：保留提案期小节并冻结，只需要前三行、`## Problem` 与 `## Alternatives considered`。

### `## Alternatives considered` 是必填

每个真实备选各写一段，说清它为什么落选。没有备选的决策会反复被重新争论。备选只记录、不发明：重建不出备选的历史记录，在该位置留下

```markdown
<!-- agent-note-format: alternatives-not-recorded (pre-format Agent Note) -->
```

### 生命周期之间的移动

在目录之间移动记录时，同一次变更里改写 `Status:` 行，并重新满足目标目录的正文骨架：`proposed/` → `implemented/` 把 `## Proposal` 改写成现在时的 `## Decision`，把验收标准与风险折进 `## Consequences`；`proposed/` → `rejected/` 只补 `Status:` 的理由并冻结文件。
