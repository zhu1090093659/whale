# Agent Note: bug-reports 的 Fixed 表示「已进仓」，不表示「已发版」

Status: implemented

## Problem

2026-11-04 起的每一轮归集都在同一个点上打转：bug-reports 的标签表只有 Pending / AI replied / Needs human / Fixed / Cannot reproduce 五个，没有「已落地、未发版」这一档。帖子 1567398958400012348 的第 4、5 项在 11-05 前后已经进仓，却不在任何可安装构建里——打 `Fixed` 会被读成一次发布承诺，于是那条帖只能一直挂在 AI replied + Needs human，已落地的那部分在标签上完全看不出来。四轮归集把「要不要给频道加一个 Planned 之类的阶段标签」当作待决项报上来，每轮都没有结论。

## Decision

2026-11-09 由人裁定：**不加标签，`Fixed` 指 HEAD 的代码已经覆盖这条报告里的某项，不指可安装构建已带发版。** 发版时间只写在帖内回复里，不写在标签上。

报告里一部分已落地、一部分仍未结的帖，打 `AI replied + Needs human + Fixed` 三个标签：`Fixed` 说的是已落地的那部分，同时挂着的 `Needs human` 继续表示还有未结项。

当天按此把 1567398958400012348 从 `AI replied + Needs human` 改成 `AI replied + Needs human + Fixed`（第 4、5 项已进仓；第 1、2、3 项仍未结）。

## Alternatives considered

- **给 bug-reports 增一个 Planned / In development 标签**：这是前四轮的默认建议，被否。频道结构改动要同步 `discord/structure.json` 与 `DEFAULT_STRUCTURE`，而它要解决的那点信息——「已落地但没发版」——`Fixed` 与 `Needs human` 同时挂着就能表达，代价是每轮多一次结构变更的复核面。
- **维持 AI replied + Needs human 不动**：这正是让同一个问题被报四轮的原因，已落地的部分在频道里始终不可见。
- **给这条帖整条打 `Fixed` 并摘掉 `Needs human`**：会抹掉第 1、2、3 项仍未结这个事实，等于替用户下一个没有人做过的判决。

## Consequences

- `Fixed` 从此不再蕴含发布时间；想知道在哪一版，得读帖内回复。
- 一条帖可以同时挂三个标签（`AI replied` + `Needs human` + `Fixed`），这在频道标签表里原本没有先例，读标签的人要按「状态 + 阶段 + 未结」三段来读。
- 频道结构不动，`discord/structure.json` 与 `DEFAULT_STRUCTURE` 本轮零改动。
- 这条口径住在 [discord/README.md](../../../../discord/README.md) 的归集段落里，下一轮归集照此打标签，不再把它当待决项报上来。
