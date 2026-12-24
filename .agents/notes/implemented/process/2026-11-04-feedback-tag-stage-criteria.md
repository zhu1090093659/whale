# Agent Note: Discord 反馈阶段标签（Implemented / Planned / Evaluating）判据与版本证据

Status: implemented

## Problem

[Discord 反馈归集摘要（2026-11-02）](../../../../discord/feedback/whale-dsh/2026-11-02.md) 记录的 `feature-requests` 三帖（details setting `1566636782345396344`、照片上传 `1566657502924509255`、数据传输 `1566638295642021938`）此前都挂着 `Evaluating`。其中前两项已经在仓库代码落地，但尚未随新构建发到用户手里；如果仅凭「代码已合入」就打上 `Implemented`，用户看到标签去已装版本里找功能会扑空；如果继续留在 `Evaluating`，又掩盖了「仓内已落地、只差发版」与「仍在等用户补充数据」之间的进展差异。需要一条可复述、可由版本证据核验的阶段标签判据，据此逐帖收口终值。

## Decision

对 Discord `FEEDBACK` 分类 `feature-requests` 频道的阶段标签（见 [2026-11-02-discord-feedback-squad.md](2026-11-02-discord-feedback-squad.md) 与 [2026-11-04-feedback-triage-before-acting.md](2026-11-04-feedback-triage-before-acting.md)）执行以下判据：

- Implemented 只用于「用户手里已装的那一版确实带着这个改动」，且必须有版本证据。
- 仓内已落地但没有已发布版本证据的改 Planned。
- 仍在等用户数据的保持 Evaluating。

保留 AI replied 标签，不动其它标签。

版本证据核实结果：

- 唯一发出去的构建是 TestFlight 1.0.1 (build 3)：archive 在 `Remote/build/Whale-1.0.1.xcarchive/Info.plist`（`CFBundleShortVersionString=1.0.1`、`CFBundleVersion=3`、`CreationDate 2026-11-02 05:56:55 +0000 = 13:56:55 CST`、`Distributions destination=upload`）。
- 上传时间见既有记录 [2026-11-02-testflight-upload-and-asc-api-traps.md](2026-11-02-testflight-upload-and-asc-api-traps.md) 第 45 行（build 3 `uploadedDate 06:02:29 UTC = 14:02:29 CST`）。
- 本轮两项落地全部晚于该 archive：details setting → `915926b` / `9d90a01` / `aaa036d` / `80eca9c`（16:28-18:44 CST）；照片上传 → `08ac17f` / `1d6202a` / `4104206`（17:24-17:33 CST）。`git tag` 0 个；`HEAD` 仍是 `MARKETING_VERSION 1.0.1` / `CURRENT_PROJECT_VERSION 3`；无 build 4 记录。

逐帖执行与 PATCH 后回读原文：

- details setting `1566636782345396344` → `AI replied` + `Planned`，`applied_tags = ["1565937206416375817","1565937206835679454"]`
- 照片上传 `1566657502924509255` → `AI replied` + `Planned`，`applied_tags = ["1565937206416375817","1565937206835679454"]`
- 数据传输 `1566638295642021938` → 保持 `AI replied` + `Evaluating`（未发 PATCH），`applied_tags = ["1565937206416375817","1565937206835679453"]`
- 只发标签 PATCH，未发任何消息；键盘帖 `1566653584718696559` 未触碰。

## Alternatives considered

- **按语义直接挂 `Implemented`**：只要仓库 `HEAD` 已合入对应实现就把帖子改成 `Implemented`。落选原因：Discord 标签面向终端用户而非仓库维护者；唯一已分发构建 TestFlight 1.0.1 (build 3) 归档于 13:56:55 CST、上传于 14:02:29 CST，早于 details setting（16:28-18:44 CST）与照片上传（17:24-17:33 CST）的全部提交，用户当前能装到的版本并不包含这两项改动，挂 `Implemented` 会给出失实的已上线承诺。
- **等发布后再统一改标签（现阶段继续挂 `Evaluating`）**：在新版本构建上传前不对任何帖子改标，全部维持 `Evaluating`。落选原因：`Evaluating` 表示仍在评估或等待信息补充（如数据传输帖 `1566638295642021938`），把已在仓内落地、只待打包发布的条目混在 `Evaluating` 里，会让用户与维护者都无法区分「还在等材料判定」和「已排入下个构建交付」，浪费了论坛既有 `Planned` 标签的状态表达力。

## Consequences

- `feature-requests` 频道中 `Evaluating`、`Planned`、`Implemented` 三个阶段标签的边界与本地 archive / ASC 上传时间戳直接挂钩：合入仓库但晚于最新已上传 archive 的改动一律停在 `Planned`，直到带着该改动的构建产出新版本证据后再升为 `Implemented`。
- 未证明（留白）：
  - 三帖用户各自实际装的版本未知；
  - 2026-11-02 14:02 CST 之后是否另有上传未查 ASC；
  - 两个 PATCH 帖的 PATCH 前 `applied_tags` 未被独立读到，`threads/active` 返回 404。
