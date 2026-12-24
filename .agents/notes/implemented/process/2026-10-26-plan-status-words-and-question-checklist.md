# Agent Note: 四份计划的状态词归位，被证伪的提问清单删除

Status: implemented

## Problem

`docs/` 里有两类断言写在散文里，[scripts/check-structure.sh](../../../../scripts/check-structure.sh) 看不见：一份计划「交付了没有」，一份文档的立论「前提还成不成立」。它们各自漂了一轮，而按文件名走进 `docs/` 的人先读到的是标题那一句。

**四份计划的标题/首段与正文互相否认。** [plan-ios-rooms.md](../../../../docs/plan-ios-rooms.md) 第 1 行写「（草案 v2，未实现）」，第 3 行写「**已交付（M0a + M0b）**」；[plan-ios-platform.md](../../../../docs/plan-ios-platform.md) 第 1 行写「（草案 v1，未实现）」，§6 的实施状态给 P0–P3 记「已交付」；[plan-foldable-adaptation.md](../../../../docs/plan-foldable-adaptation.md) 第 3 行写「评审稿，待确认后进入实现」，§5 的 M1–M5 全标「已交付」；[plan-ios-remote.md](../../../../docs/plan-ios-remote.md) 第 3 行写「草案，等待方向确认」，而这份 2026-10-16 的草案要交付的 iOS 遥控器今天就在 [Remote/](../../../../ios/) 里跑，§5 记着 M0、M1 完成。

信了标题那句话的人会把已交付的能力当待做再开一轮，或者得把正文与整棵 `.agents/notes/` 读一遍才能推翻它。门禁对这两种情况都不出声。

**那份提问清单（`docs/question-list-release-checklist.md`，2026-10-21 提交 `9b8f3f6`）的立论已经被证伪。** 它第 6–8 行把 §24 的客户端行为解释成「宿主还没有这条通道」：the deployed relay does not announce `questions.list.v1`, so the client sends no frame at all。真机读数已经反过来——`docs/evidence/2026-10-26-usage-trend/app-log-full.txt` 第 30 行的 `LINK hello ok … minor=19` 里，宿主的 `capabilities` 就含 `questions.list.v1`；更早一份旧宿主读数 `docs/evidence/2026-10-23-usage-card/07-real-bridge-readings.md` 第 35–41 行的 `hello` 应答同样含它（应答里的 `minor` 是 18）。

一份按老前提写成的分步规程留在目录里，唯一的用处是让下一个人以为自己还欠一轮验证；而它的协议面已经由 [protocol-v1.md §24](../../../../docs/protocol-v1.md) 与 [2026-10-21-question-list-reconcile](../architecture/2026-10-21-question-list-reconcile.md) 拥有。

## Decision

### 一、四份计划的状态词改成现在时，只动这一个词位

| 文件 | 改前 | 改后 |
|---|---|---|
| plan-ios-rooms.md | 第 1 行「（草案 v2，未实现）」 | 第 1 行「（v2，已交付）」 |
| plan-ios-platform.md | 第 1 行「（草案 v1，未实现）」 | 第 1 行「（v1，已交付：P0–P3，P4 见 §6 的实施状态）」 |
| plan-foldable-adaptation.md | 第 3 行「评审稿，待确认后进入实现」 | 第 3 行「状态：**已交付**（M1–M5 见 §5 的状态列）」+ 一条指向归属记录的链接 |
| plan-ios-remote.md | 第 1 行「（v1 草案）」、第 3 行「草案，等待方向确认」 | 第 1 行「（v1，已交付）」、第 3 行改成「已交付」并写明 §5 的 M2–M5 没有逐项回填 |

归属记录各归各位：rooms 的两条（[Slack UX 而非房间协议](../architecture/2026-10-18-slack-ux-not-rooms-protocol.md)、[手机上的子代理线程](../feature/2026-10-18-ios-subagent-threads.md)）原本就写在它的第 3 行；platform 的 [2026-10-21-ios-platform-integration](../feature/2026-10-21-ios-platform-integration.md) 原本写在它的第 5 行；foldable 的 [2026-10-22-foldable-width-adaptation](../feature/2026-10-22-foldable-width-adaptation.md) 原本只在文末第 131 行，这次在状态行上补了一条。plan-ios-remote **没有加链接**，理由见 Consequences。

**里程碑表、数字、日期、验收记录一律没有动。** 它们是历史，状态词不是。

### 二、清单删除，七条已证断言搬进这里

那份提问清单（`docs/question-list-release-checklist.md`）随这次变更删除。它「What is already proven (do not re-prove)」那一节的七条断言原样搬到这里，用例名保留，谁要复核就按名字去跑：

| 断言 | 证据 |
|---|---|
| 请求体就是 `{}`；带任何一个键回 `invalid-args` | RemoteKit `theRequestCarriesNoKey`；宿主 `tests/questions.spec.ts` |
| 三类拒绝（`invalid-args` / `unknown-method` / `question-list-unavailable`）一张卡都不退休 | RemoteKit `aRefusalRetiresNothing` |
| 不完整或不可解析的清单一张卡都不退休 | RemoteKit 针对 `complete:false` 与不可读行的用例 |
| 宿主没公告能力时客户端一帧都不发 | RemoteKit 用例；宿主 `unknown-method` 用例（零读取） |
| 每条连接只对账一次 | RemoteKit 用例 |
| 空清单会退休那张卡并删掉落盘的行 | 设备 fixture 跑，`retire-before.png` / `retire-after.png`，`pending_card` 0 行 |
| `question.list` 是只读的 | 宿主用例：两次调用后 claims、`stateOf`、请求帧、invocations 与订阅全不变 |

搬过来的只有断言与它们的名字。清单其余部分（Steps 1–5 的分步规程、回滚说明，以及「`testAPendingCardOutlivesTheProcessThatHeldIt` 要对着 Mac 侧 fixture 宿主跑」这条提示）随文件消失；最后一条的原地址仍在 [ui-audit-2026-10-19.md](../../../../docs/ui-audit-2026-10-19.md) §10，清单自己指的就是那里。

## Alternatives considered

- **保留文件，在顶部加一段「前提已被证伪」。** 落选：一份名叫 checklist 的文件仍然会被当成欠着的活，而被证伪的那句恰好是它存在的理由——Steps 1–2 整段都在为「让宿主公告能力」做准备。
- **把七条断言搬进 protocol-v1.md §24 的验收小节。** 落选：`docs/` 归冻结契约与已验收证据，§24 已经冻结；一次变更「验过什么」归 `.agents/notes/`（[README](../../README.md) 第 13–20 行的分工）。§24 正文一个字都没有动。
- **直接删，靠 git 历史留那七条。** 落选：git 历史不是读物，下一个要确认「哪些已经证过」的人得先知道文件名才找得到。
- **四份计划只追加一行「状态见正文」。** 落选：同一份文件里两个状态位置正是这次要除掉的病；追加行也没有门禁跟着。

## Consequences

- 四份计划现在标题一句状态、正文一处交代，两边不再互相否认；里程碑表、数字、日期、验收证据一个字没动。
- [plan-ios-remote.md](../../../../docs/plan-ios-remote.md) 只改了状态词、没有加归属链接：它的「遥控器已交付」没有一条记录拥有——那条事实散在 [protocol-v1.md §0](../../../../docs/protocol-v1.md) 的「已冻结」与一百多条按变更拆开的记录里，硬指其中一条会变成新的误指。等有人把它收成一条记录，这里补链接。
- 清单删掉之后，「先证明什么、再按什么顺序证明」的分步规程只剩 git 历史。它没覆盖到的那一段——对着真的持有提问的宿主做一次完整往返——今天仍然没有证据；删除不改变这一点，也不假装它已被证明。
- `docs/evidence/` 在 `.gitignore` 里，上面引的两份读数属于**已经入库**的那一批：记录要指真机读数就只能指它们，新拉一份日志不会自动入库。
- 剩下的一半仍在 [proposed 的那条记录](../../proposed/simplification/2026-10-26-prose-status-and-evidence-claims-have-no-gate.md)：两处死引用（`docs/plan-transport-latency.md:75`、`docs/ui-audit-2026-10-19.md:184`）与 `check-structure.sh` 的第 4 段校验，这轮不动。
