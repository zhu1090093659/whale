# Agent Note: 交付状态与证据引用是散文，没有门禁看管

Status: proposed

## Problem

[`.agents/notes/README.md`](../../README.md) 第 3 行立的规矩是「一个事实只有一个家」，第 7 行把守门的活交给 `bash scripts/check-structure.sh`。那个脚本实际只校验三件事：必需文件在不在、记录的路径与前三行格式、以及 markdown 相对链接的括号目标是否指向真实路径。也就是说，**散文里两类最要紧的断言整个在它的语法之外**：一份计划「交付了没有」，一条结论「证据还在不在」。

### 一、交付状态有两个家，标题那句是旧的（2026-10-26 已落地）

（这四处现在与正文一致，落法见 [四份计划的状态词归位，被证伪的提问清单删除](../../implemented/process/2026-10-26-plan-status-words-and-question-checklist.md)。下面保留的是落之前的样子。）

- [plan-ios-rooms.md](../../../../docs/plan-ios-rooms.md) 第 1 行还写着「（草案 v2，未实现）」，第 3 行紧接着写「**已交付（M0a + M0b）**」。同一份文件相邻两行互相否认；交付事实由 [2026-10-18-slack-ux-not-rooms-protocol](../../implemented/architecture/2026-10-18-slack-ux-not-rooms-protocol.md) 与 [2026-10-18-ios-subagent-threads](../../implemented/feature/2026-10-18-ios-subagent-threads.md) 拥有。
- [plan-ios-platform.md](../../../../docs/plan-ios-platform.md) 第 1 行是「（草案 v1，未实现）」，第 132 行起的「实施状态（2026-10-21）」给 P0–P3 记的是「已交付」；事实归 [2026-10-21-ios-platform-integration](../../implemented/feature/2026-10-21-ios-platform-integration.md)。
- [plan-foldable-adaptation.md](../../../../docs/plan-foldable-adaptation.md) 第 3 行是「评审稿，待确认后进入实现」，第 110 行起的表里 M1–M5 全部标「已交付」；事实归 [2026-10-22-foldable-width-adaptation](../../implemented/feature/2026-10-22-foldable-width-adaptation.md)。
- [plan-ios-remote.md](../../../../docs/plan-ios-remote.md) 第 3 行的状态仍是「草案，等待方向确认」，而第 71 行起 §5 的 M0/M1 已经写「已完成」——这份 2026-10-16 的草案要交付的那个 iOS 遥控器今天就在 `Remote/` 里跑，协议已经写到 [protocol-v1.md](../../../../docs/protocol-v1.md) §34。

反过来，[plan-ios-agents.md](../../../../docs/plan-ios-agents.md) 第 1 行的「未实现」与它自己的状态行一致，是对的。所以问题不是「计划文档不许写状态」，而是**同一个状态被写了两处，两处各走各的**。

代价不是美观。按文件名走进 `docs/` 的人先读到的是标题里那句「未实现」：他要么信它、把已交付的能力当待做再开一轮，要么得把正文与整棵 `.agents/notes/` 都读一遍才能推翻它。门禁对这两种情况都不出声。

### 二、证据引用是裸路径，逃过链接检查，已经死过一次

`check-structure.sh` 读的那批手写文档（`README.md`、`AGENTS.md`、`Remote/README.md`、`docs/*.md` 与记录本身）里，`docs/evidence` 字样有 86 行命中，写法几乎都是反引号里的裸路径或 glob；`check-structure.sh` 只抓 markdown 链接的括号目标，所以这 86 行一处都没被校验过。其中三处指向的东西已经不在仓里：

- [ui-liquid-glass-audit.md](../../../../docs/ui-liquid-glass-audit.md) 开头那一行与 §8 的提交清单把证据集写成 `evidence/ui-2026-10-16-*.png`。`ls docs/evidence/ui-2026-10-16-*.png` 返回 `No such file or directory`。那批文件确实存在过（`git log --all -- docs/evidence/ui-2026-10-16-*` 命中 `7b837bf`、`9fdad71`），在 `82d09fe`（`chore(evidence): 删掉 71 张没有任何文档点名的截图`）里被删。清理判据写在 [证据目录只留被点名的那一份](../../implemented/process/2026-10-21-evidence-directory-keeps-only-cited-files.md)，是「文件名被任何 `*.md` 点名就留」——**字面文件名匹配，glob 点名不算**，于是这一批按「没人点名」被删掉了。
- [plan-transport-latency.md](../../../../docs/plan-transport-latency.md) 第 75 行引用 `evidence/raw/20261023T005507Z-measure-device.log`，而 `docs/evidence/raw/` 里只剩 `.gitkeep`。
- [ui-audit-2026-10-19.md](../../../../docs/ui-audit-2026-10-19.md) 第 184 行引用 `evidence/ui-2026-10-19/device/`，这个目录不在盘上。

第一条与第三条都是同一种形状：**结论仍以通过的语气留在原地，而它的证明已经不在了**。

### 三、同一类失效吃掉了一整份文档的读者（2026-10-26 已落地）

`docs/question-list-release-checklist.md` 曾以「the deployed relay does not announce `questions.list.v1`, so the client sends no frame at all」立论（第 6–8 行），而真机读数里宿主的 `hello` 就公告了这条能力（`docs/evidence/2026-10-26-usage-trend/app-log-full.txt` 的 `LINK hello ok … minor=19`）。文件已删除，七条已证断言与它们各自的用例名搬进 [四份计划的状态词归位，被证伪的提问清单删除](../../implemented/process/2026-10-26-plan-status-words-and-question-checklist.md)；协议面仍由 [protocol-v1.md](../../../../docs/protocol-v1.md) §24 拥有。

## Proposal

一句话：**把这两类断言从散文里挪进门禁能看见的形式。**

1. **交付状态只留一个家。** `plan-*.md` 的标题去掉「（草案 vN，未实现）」这类交付状态词；正文那一格状态要么删掉（事实归各自的 `implemented` 记录），要么改成一句指过去的话。计划留下的是「还没做的那部分」与设计理由，不做第二本交付账。
   **部分落地（2026-10-26）**：四份计划的标题/首段状态词改成了与正文一致的现在时，其中三份指向拥有该事实的 `implemented` 记录（plan-ios-remote 没有记录拥有它，只改词不加链接）；落法见 [记录](../../implemented/process/2026-10-26-plan-status-words-and-question-checklist.md)。落的是「两处不再互相否认」，没落「只留一个家」——状态仍然由散文写着，标题仍然是读者第一眼看到的那一处，而这条正是第 3 条那份门禁要接住的。
2. **证据引用一律写成相对 markdown 链接。** 不入库的那一份显式写「不入库，只在本机」，并且不写 glob——glob 既不能被门禁校验，也没人能证明它当时指向的就是那批文件。
3. **`check-structure.sh` 加第 4 段校验**：`docs/*.md` 里出现的裸 `evidence/...` 路径必须存在，或该行同时含「不入库」字样。顺带把 `docs/legal/*.md` 加进 `check_links` 的 `doc_files`——它今天是唯一一批完全不进链接校验的手写文档（现有 4 条相对链接均有效，是覆盖缺口而不是已坏）。复用现有 `check_links` 的骨架，不引新依赖。
4. **按第 1 条的判据收掉那份清单。** **已落地（2026-10-26）**：前提被真机读数证伪且除本提案外零入链，文件已删除；「What is already proven」表里七条断言与它们各自的用例名搬进 [一条新的 `implemented` 记录](../../implemented/process/2026-10-26-plan-status-words-and-question-checklist.md)，没有搬进 §24——[protocol-v1.md](../../../../docs/protocol-v1.md) 已冻结，一个字没动。

## Alternatives considered

- **只在 `docs/` 顶部加一句「本目录文件的状态以正文为准」**。落选：说明本身也是散文，同样没有门禁；它只是把「读错」的责任从作者挪给读者，标题里那句「未实现」还在。
- **把六份计划整批搬进 `.agents/notes/`**。落选：笔记 README 第 18 行把 `docs/` 定义为冻结历史与已验收证据，原地不动；而这批计划的取舍理由已经在各自的 `implemented` 记录里，搬过去等于把同一批事实抄第二遍。
- **让 `check-structure.sh` 校验每份 `docs/*.md` 的状态词**（例如「草案」必须配一条 `proposed` 记录）。落选：状态的合法取值不是一个词表——「已交付」之外还有「部分交付」「已取消」「已冻结」；把判据写成词表，是让作者为一个词改文档，而不是让事实归位。
- **只修这一批坏掉的引用，不改写法**。落选：`evidence/ui-2026-10-16-*.png` 已不可恢复（删掉时其中 23 张从未入库），而只要 glob 写法还在，下一次清理会按同一条判据再吃掉一批。修一处等于给下一个人留同一个坑。
- **什么都不删，只给四份计划各追加一行正确的状态**。落选：那会让同一份文件同时留着标题里的旧状态与追加行里的新状态，正是第 1 条要除掉的那种双家；追加行也没有门禁跟着，明年还会再漂。

## Acceptance criteria

- `docs/` 下 `plan-*.md` 的状态词只剩一个词位，且那里指向拥有该事实的 `implemented` 记录或明写「无记录拥有」；这一条今天仍靠人眼守：第 1 条已落地的那半只做到「两处不再互相否认」。
- `grep -rn 'evidence/' docs/*.md` 的每一处命中，要么是相对 markdown 链接且目标存在，要么同一行含「不入库」。
- 加了第 4 段之后，`bash scripts/check-structure.sh` 仍为绿，且能对一处人为制造的死引用报 FAIL（用临时副本验证，验完删掉）。
- 剩下的两处死引用（`docs/plan-transport-latency.md` 第 75 行、`docs/ui-audit-2026-10-19.md` 第 184 行）要么修好，要么在同一行明写「不入库，只在本机」——这是本提案剩下那一半的唯一交付物。
- 手写文档的相对链接总数不减少：这条改动只允许把裸路径换成链接，不允许反过来。

## Risks

- **已解除的两条风险**（2026-10-26 落地时处置）：删清单会丢过程——七条断言先搬后删（[记录](../../implemented/process/2026-10-26-plan-status-words-and-question-checklist.md)）；状态归位后计划读起来像「无事可做」——只动状态词，[plan-ios-remote.md](../../../../docs/plan-ios-remote.md) 的 M3–M5 与各自的验收证据原地保留。
- **新加的第 4 段可能误伤**：`docs/evidence/` 被 `.gitignore` 忽略，`raw/` 日志只在本机，若判据写成「目标必须存在」，在另一台克隆上会红。缓解：判据里「或该行含『不入库』」是必须项，不是锦上添花。
- **`82d09fe` 删掉的 23 张未入库截图不可恢复**：本提案不承诺找回，只承诺不再重演。要找回那批 10-16 的证据，只能重跑一轮真机验收。
