# Whale 社区运维工具 · Discord 频道开通与反馈归集

<p align="center">
  <img src="https://img.shields.io/badge/Node.js-26-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Node.js 26">
  &nbsp;
  <img src="https://img.shields.io/badge/dependencies-0-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="零依赖">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>Whale DSH 社区服务器的频道结构、模板帖与反馈流程</strong><br>
  <em>幂等开通 · 只读预演 · 英文模板帖 · 反馈机器人 · 每日归集</em>
</p>

这里是 Whale（DeepSeek Harness (DSH) 的手机遥控客户端）社区服务器的运维工具，由维护者在本机运行。它不属于 App，客户端的构建与运行都不依赖它。

- **一个事实源：** 频道、标签和模板帖都写在 [`structure.json`](structure.json)，脚本按它建立或校正线上结构，重复运行结果不变。
- **先看后写：** `--dry-run` 只读取并列出计划，`--apply` 才写入。
- **两部分分工：** 本文讲频道开通与反馈归集；自动回帖的机器人见 [`bot/README.md`](bot/README.md)。

## 功能

- **`structure.json`**：频道结构的单一事实源（分类、频道、类型、topic、论坛标签、existingId、待清理空分类、ackTag / escalationTag 两个机器人状态标签、运维频道名、发帖模板 postFormats 与频道的 format 引用）。分类与频道里凡是会显示给用户看的文字一律英文。
- **`provision.mjs`**：幂等开通脚本，按 structure.json 建/校正分类与频道及其权限覆盖，维护每个论坛频道的置顶模板帖，并清理空分类。
- **`test/`**：node:test 单测，全部注入 mock fetch，不联网、不需要令牌。
- **`bot/`**：反馈机器人，自动回帖、打标签并在需要时转人工。
- **`feedback/`**：每日反馈摘要的归档，规则见 [`feedback/README.md`](feedback/README.md)。

## 快速开始

先 dry-run，再 apply：

```sh
node discord/provision.mjs --dry-run
DISCORD_BOT_TOKEN=... node discord/provision.mjs --apply
```

跑单测（Node 26 下目录参数可用；Node 24、25 上 `discord/test/` 这一条要用 glob 或裸 `--test`，见「已知限制」）：

```sh
node --test 'discord/test/**/*.test.mjs'
node --test
```

--dry-run 只发 GET（读现有频道、服务器信息、机器人身份），打印新建 / 更新 / 不变 / 删除空分类 / 保留分类五类清单；没有令牌时不发任何请求，按 Discord 建服默认快照（「文字频道」「语音频道」两个分类与各自的「常规」频道）推演。

--apply 真实调用 Discord REST v10 写入；没有令牌时直接以退出码 1 结束并打印中文错误。

## 配置

| 变量 | 必需 | 说明 |
| --- | --- | --- |
| `DISCORD_BOT_TOKEN` | 仅 `--apply` | Discord 机器人令牌。只从环境变量读取，不写入文件，日志与报错也不打印 |

## 匹配与写入规则

- 幂等：先 GET /guilds/{guildId}/channels。
- 条目带 existingId 时按 id 定位：PATCH 改名 / topic / parent_id / position / 权限，绝不新建同名频道。id 找不到时打印告警并退化为按 (name, type) 匹配，再找不到才新建。
- 没有 existingId 时按 (name, type) 匹配：已存在则 PATCH 校正 topic / position / parent_id / permission_overwrites / available_tags，不存在才 POST 创建。
- 分类先行：先建/校正 type=4 的分类，再建其下频道，用刚拿到的分类 id 作 parent_id。
- 分类本身也幂等：按 existingId 或 (name, type=4) 匹配，已存在则 PATCH 改名与 position。
- 语音频道（type 2）不写 topic 字段：创建时不带，PATCH 时不碰它，服务器上已有 topic 保持原样。
- 论坛频道带 available_tags（英文名，前三个固定是机器人状态标签 Pending / AI replied / Needs human，顺序即客户端里的显示顺序）；PATCH 时对已存在的标签带上原 id，只给新标签 name。
- pruneEmptyCategories 列出的分类在本次创建/更新完成后检查：其下已无任何频道则 DELETE /channels/{id}；仍有子频道则保留并打印一行 [skip prune]；已经不存在则记一次 pruned，不再发请求。
- 权限覆盖（整数权限位）：
    - announcements / changelog：@everyone（角色 id 等于 guildId）allow VIEW_CHANNEL|READ_MESSAGE_HISTORY = 66560，deny SEND_MESSAGES = 2048。这两个频道名写死在 provision.mjs 的 `READ_ONLY_CHANNELS` 里：在 structure.json 里把任一个改名（或改成非文本频道），`validateStructure` 直接中文报错并拒绝执行，dry-run 与 `--apply` 都拦——否则这两条覆盖命中不上，整表校正会把拒绝位抹掉。
    - bot-ops：@everyone 用角色类型 0，allow 0 / deny VIEW_CHANNEL = 1024；owner（GET /guilds/{guildId} 的 owner_id）与机器人自身（GET /users/@me 的 id）是用户 id，必须用成员类型 1，allow VIEW_CHANNEL|SEND_MESSAGES|READ_MESSAGE_HISTORY = 68608。用户 id 写成类型 0 时 Discord 不报错，但会把整条覆盖静默丢弃。
    - 其余频道不设覆盖（显式空数组）。
- 429：读 retry_after 秒后重试同一请求（等待封顶 60 秒：Discord 偶尔给到小时级，超了照旧按重试用尽处理），同一请求最多重试 2 次，仍 429 则报错。每个请求都带 `AbortSignal.timeout(20000)`，连接卡住时最多挂 20 秒。其它非 2xx 立即失败，打印 HTTP 状态与响应 body 前 500 字，退出码 1。
- 结束打印两行汇总：created / updated / unchanged / pruned / skipped-prune，以及模板帖（template-posts）的 created / updated / unchanged。模板帖的维护规则见下面「发帖模板」一节。

## 发帖模板

为什么用「三处落点」而不是官方模板：Discord 的频道 template 字段对第三方不可用（PATCH 返回 403 code 20017），forum-guidelines 端点 404，PUT /channels/{id}/pins/{msg} 返回 403 code 50013，所以模板落在三处：频道 topic、一条 PATCH flags=2 置顶的模板帖、机器人代码拼装的三反引号代码块问候。置顶正确姿势是 PATCH /channels/{threadId} {"flags":2}（实测 200，flags 变 2）。

三个论坛频道的发帖模板放在三处，缺一不可：

1. 频道 topic：打开频道就能看到的一句话要求，出自 structure.json 里该频道的 topic，apply 时 PATCH 到频道对象上。
2. 置顶模板帖：频道内唯一一条置顶帖，正文由 structure.json 的 postFormats[fmt] 生成——一级标题（postFormats[fmt].title）、一句英文说明、**Fields** 列表（字段名 + (required) / (optional) + hint）、**Copy this block** 的模板块、**A filled-in example** 的示例；后两段都包在 markdown 代码块里。正文全英文。
3. 机器人追问：缺必填项时由反馈机器人接着追问（discord/bot/ 那边实现，说明见 discord/bot/README.md），本文只覆盖频道侧的两处。

字段说明用列表而不是 markdown 表格：Discord 客户端不渲染表格，写出来是一堆竖线。

代码块里的行一律以 ASCII 方括号 [ 开头，不用全角【】：Discord 代码块的等宽字体没有中日韩字形，遇到全角括号会退回比例字体渲染，于是【 开头的行看起来比 1. 开头的行多缩进了一截——那是字体回退，不是空格。改成 [ ] 并全英文之后，等宽对齐就是整齐的。

### 三个频道的必填字段

| 频道 | format | 必填 | 选填 |
| --- | --- | --- | --- |
| bug-reports | bug | Device / OS / Whale version / Steps to reproduce / Expected vs actual | Screenshot or recording / How often / Pairing mode |
| feature-requests | feature | Scenario / Desired shape / Current workaround | How important |
| help | help | Goal / Where you get stuck / Already tried | Device / OS |

### 怎么改模板

改 structure.json 的 postFormats 里对应项的 title / fields / template / example，再 apply 一次：

```sh
node discord/provision.mjs --dry-run
DISCORD_BOT_TOKEN=... node discord/provision.mjs --apply
```

apply 对每个带 format 的论坛频道幂等维护唯一一条模板帖：

- 按 postFormats[fmt].title 在两条列表里找同名帖子：GET /guilds/{guildId}/threads/active 取全服活跃帖子后按 parent_id 过滤到本频道（频道级 GET /channels/{forumId}/threads/active 实测是路由级 404，只作兜底），以及 GET /channels/{forumId}/threads/archived/public 的归档帖子（每页 100，读 has_more 并用最后一条的 archive_timestamp 当 before 继续翻，最多 3 页）。
- 找到：GET /channels/{threadId}/messages/{threadId} 读首帖（论坛帖的首帖 id 与 thread id 相同），正文与期望不一致就 PATCH 首帖；Discord 拒绝编辑时打印一行 warn 并跳过，不中断整轮开通。
- 找不到：POST /channels/{forumId}/threads（name + message.content）创建，再 PATCH /channels/{threadId} {"flags": 2} 置顶。
- 置顶只走 PATCH flags=2（thread flags 的 PINNED 位）：PUT /channels/{id}/pins/{messageId} 对第三方机器人返回 403 code 50013，实测不可用，不要改回去。
- 只有活跃与归档两条列表都读不到时才跳过（打印 warn）；只要有一条成功，就按拿到的那份结果决定创建还是校正。
- dry-run 不发任何请求，只列出三条「模板帖计划」。

注意 title 是匹配键：改标题等于换了一条帖子，旧标题那条不会被重命名，apply 会当成「找不到」而新建一条。要换标题就先在 Discord 里删掉旧模板帖再 apply。线上三条模板帖已删掉中文版后按英文标题重建（新 id 1565937226922328084 / 1565937234308243536 / 1565937241677766656），并通过 PATCH flags=2 置顶。

## 输出样例

没有令牌时 dry-run 的实测输出：

```text
模式：dry-run（只读，不发送任何写请求）
服务器 guild：1565894382421286972
未提供 DISCORD_BOT_TOKEN：按 Discord 建服默认快照推演，owner_id 与机器人 id 待 --apply 时解析。
structure.json 的 existingId 1565903263457611776 在服务器上不存在，「FEEDBACK」将新建。
structure.json 的 existingId 1565903271078527126 在服务器上不存在，「COMMUNITY」将新建。

Dry-run 计划（未发送任何写请求）
新建（8）
  [create] 分类「FEEDBACK」（type=category）
  [create] 频道「bug-reports」（type=forum，parent=FEEDBACK，tags=Pending/AI replied/Needs human/Fixed/Cannot reproduce，topic=Post with the template: device and OS, Whale version, steps to reproduce, expected vs actual. With those I can usually pinpoint it on the first pass; a one-liner or a bare screenshot always costs three rounds of questions.）
  [create] 频道「feature-requests」（type=forum，parent=FEEDBACK，tags=Pending/AI replied/Needs human/Evaluating/Planned/Implemented/Not planned，topic=Post with the template: the scenario, the shape of the feature you want, and how you work around it today. 'Please add X' alone gives me nothing to judge.）
  [create] 频道「help」（type=forum，parent=FEEDBACK，tags=Pending/AI replied/Needs human/Resolved，topic=Post with the template: what you are trying to do, exactly where you get stuck (paste the error text), and what you already tried. Those three usually get you an answer in one round.）
  [create] 分类「COMMUNITY」（type=category）
  [create] 频道「announcements」（type=text，parent=COMMUNITY，topic=Read-only announcements.）
  [create] 频道「changelog」（type=text，parent=COMMUNITY，topic=Release notes, read-only.）
  [create] 频道「bot-ops」（type=text，parent=COMMUNITY，topic=Bot runtime logs and failures. Visible to the bot and server admins only.）
更新（3）
  [update] 频道「general」 id=1565894383126188188：name：常规 -> general；topic：（空） -> Anything goes here. Bugs and feature requests belong in the FEEDBACK channels.；parent_id：1565894383126188185 -> <新建:COMMUNITY>；position：1 -> 7
  [update] 分类「VOICE」 id=1565894383126188187：name：语音频道 -> VOICE；position：2 -> 9
  [update] 频道「Voice Lounge」 id=1565894383126188189：name：常规 -> Voice Lounge；position：3 -> 10
模板帖计划（3）
  [template-plan] 频道「bug-reports」（format=bug）模板帖「How to post a bug report (read this first)」：不存在则新建并 PATCH flags=2 置顶，已存在则校正首帖正文（dry-run 不查线上帖子）
  [template-plan] 频道「feature-requests」（format=feature）模板帖「How to request a feature (read this first)」：不存在则新建并 PATCH flags=2 置顶，已存在则校正首帖正文（dry-run 不查线上帖子）
  [template-plan] 频道「help」（format=help）模板帖「How to ask for help (read this first)」：不存在则新建并 PATCH flags=2 置顶，已存在则校正首帖正文（dry-run 不查线上帖子）
删除空分类（1）
  [prune] 分类 id=1565894383126188185「文字频道」已空，删除

汇总：created=8 updated=3 unchanged=0 pruned=1 skipped-prune=0
模板帖（template-posts）：created=0 updated=0 unchanged=0
```

无令牌 dry-run 时 [update] 里的 parent_id 目标显示为 <新建:COMMUNITY>（尚未创建的父分类没有真实 id）。

线上已经存在这三个分类、语音频道与论坛频道时，同一份 structure.json 走的是 existingId 原地改名，不会新建分类：FEEDBACK / COMMUNITY / VOICE 三个分类按 existingId PATCH 改名，语音频道按 existingId 改名为 Voice Lounge，四个 COMMUNITY 频道的 topic、三个论坛频道的 topic 与 available_tags 一并校正。按当前线上频道清单推演，这一轮是 created=0 updated=11，其中四条是 COMMUNITY 频道的 topic 变更。

## 机器人权限与邀请链接

服务器与机器人实体：
- 服务器：Whale DSH，guild id 1565894382421286972，owner id 1005862327775662162。
- 机器人：用户名 Whale，application id 1565900726763520040。

机器人权限整数为 292326337616。该权限整数由以下 11 个权限位按位或累加构成：
- VIEW_CHANNEL（1024，第 10 位）：查看文字与论坛频道。
- SEND_MESSAGES（2048，第 11 位）：在文本频道发送消息。
- SEND_MESSAGES_IN_THREADS（1 << 38 = 274877906944）：在论坛帖子与线程中回帖。
- ADD_REACTIONS（64，第 6 位）：对消息添加反应表情。
- MANAGE_CHANNELS（16，第 4 位）：创建、修改或清理频道结构。
- MANAGE_MESSAGES（8192，第 13 位）：删除或管理不合规消息。
- EMBED_LINKS（16384，第 14 位）：在回复中嵌入富文本链接卡片。
- ATTACH_FILES（32768，第 15 位）：上传文件与图片附件。
- READ_MESSAGE_HISTORY（65536，第 16 位）：读取历史消息与帖子上下文。
- MANAGE_ROLES（1 << 28 = 268435456）：配置频道级别的权限覆盖（permission_overwrites）。
- MANAGE_THREADS（1 << 34 = 17179869184）：管理他人创建的论坛帖子及其应用标签（applied_tags）。

累加校验算式：
1024 + 2048 + 274877906944 + 64 + 16 + 8192 + 16384 + 32768 + 65536 + 268435456 + 17179869184 = 292326337616。

重新授权与邀请链接形态：
使用 guild_id 锁定目标服务器，并带上 disable_guild_select=true 防止授权时选错服务器：
https://discord.com/oauth2/authorize?client_id=1565900726763520040&permissions=292326337616&scope=bot%20applications.commands&guild_id=1565894382421286972&disable_guild_select=true

## 反馈小队与看板定时批量归集

围绕社区反馈与需求追踪，在 Discord 机器人与论坛频道之上落地了智能体小队与任务看板定时归集机制。反馈归集产出的落盘结构与规范参见 [feedback/README.md](feedback/README.md)。

### 小队架构与成员划分

- **小队**：名称「Discord 反馈小队」，id `31aeb443-a5ff-43e4-80b2-bd080c08337b`，工作区 workspaceId 为 `9cdb5fb0-5b37-4215-b927-6407c766a0b2`（即本仓库）。
- **成员划分原则**：一个 Discord 服务器 = 一名成员 = 一个应用。
- **当前成员**：唯一成员 Whale DSH，成员 id `fdea7942-5d87-4b5c-8494-de45e41797a3`，权限 `danger-full-access`，模型 `magpie/ollama-cloud/deepseek-v4.1-flash:1017`，reasoningEffort `max`。
- **角色承载方式**：成员没有绑定 agent preset（preset 留空），角色全部由 member brief 承载（运行时注入为该成员会话的 system prompt）。brief 内明确固化 guild id（`1565894382421286972`）、分类与论坛频道（FEEDBACK 分类 `1565903263457611776`，论坛频道 bug-reports `1565903265185398895`、feature-requests `1565903267010052236`、help `1565903268981243924`）、收集判定规则、归组口径、用英文回帖与打标签的纪律、摘要落盘位置、建卡规则与禁令。

### 看板定时点名卡与成员执行流

- **定时点名卡**：看板任务卡 id `67770e38-420d-4705-8208-d2d6cc3f9988`，标题「Discord 反馈定时点名（每天 19:00 拉起小队成员）」。旧卡 `00255883-678e-4824-b54e-51eb3245ddc8` 已归档停用（原因：标题与描述在首次执行后冻结，改时间只能重建）。
- **定时调度**：cron `0 19 * * *`，时区 `Asia/Shanghai`，nextRunAt 已按 19:00 排定，runCount 0，不设 maxRuns。权限继承看板会话默认（`danger-full-access`），无待确认权限绑定，模型与小队成员一致。
- **定位与职责边界**：卡是点名器，成员是执行体。这张卡自己不访问 Discord、不写文件、不建卡、不跑成员建出来的卡。
- **卡 prompt 与 brief 的分工**：
  - **卡 prompt 职责**：prompt 现在只有一个职责：按内置「服务器清单」表格，对每个成员调用 `squads_run_member`（传入 `squadId` + `memberId` + 模板化的 `firstMessage`，`firstMessage` 里带当天日期与本轮要求）；检查返回值是否为 `running`，失败最多重试一次并如实记录；最后汇报 run id 与 session id。
  - **firstMessage 模板**：向成员传递当天日期与本轮要求（例如带有当前日期 `YYYY-MM-DD` 与收集论坛反馈的执行指令）。
  - **成员 brief 职责**：真正干活的是成员，被拉起后独立完成整轮——收集三个 FEEDBACK 论坛频道（bug-reports `1565903265185398895` / feature-requests `1565903267010052236` / help `1565903268981243924`）的新反馈与未答帖、逐条英文回复并 PATCH `applied_tags` 校正标签、按七大功能组归并、编写 `discord/feedback/whale-dsh/YYYY-MM-DD.md` 并提交该文件、按功能组在看板建主卡与子卡（`parentId` 指向主卡，只落 todo 不执行）。
- **0 条不落盘**：成员 brief 里另有一条：本轮没有任何待处理反馈时不写摘要、不建卡、不提交，只汇报 0 条并说明扫描范围，避免每天产生空文件提交。
- **沉帖自动略过（2026-11-08 起）**：以帖内最后一条用户消息计时，满 72 小时没有用户新回复的帖子即视为沉帖——成员不回帖、不补发任何跟进（含「已实现 / 已修复」的告知）、不计入本轮待处理，标签不动，只在摘要的遗留项里记一笔；用户再次发言则计时归零、重新计入。机器人那一侧不受影响：它只在建帖与作者回帖时触发，这两件事本身就是计时归零。原因与被否掉的备选见 [.agents/notes/implemented/process/2026-11-08-stale-thread-skip.md](../.agents/notes/implemented/process/2026-11-08-stale-thread-skip.md)。
- **先判定再动手**：成员 brief 里还有一条——每条反馈先判定，只有两类进「做」：真实 bug（能指认 HEAD 代码路径、复现步骤或日志报错）与合理需求（场景具体、与产品定位一致、不是已有能力、代价与收益相称）。其余只回复说明原因，不建卡、不承诺：不合理的打 `Not planned`，材料不足但方向合理的保持 `Evaluating`，复现不出来的 bug 打 `Cannot reproduce`，一轮建 0 张卡是正常结果。这条规则只住在 brief 里：卡 prompt 是点名器，而且执行过的卡 prompt 是冻结的（本轮实测 `task_board_update` 对定时卡的 prompt 返回 `refused: task has already been executed`），要改卡面只能重建卡。
- **`Fixed` 表示「已进仓」（2026-11-09 起）**：`Fixed` 指 HEAD 的代码已经覆盖这条报告里的某项，不指可安装构建已带发版；发版时间只写在帖内回复里。报告里一部分已落地、一部分仍未结的帖打 `AI replied + Needs human + Fixed`，`Needs human` 继续表示还有未结项。不给 bug-reports 增设「已落地、未发版」的第六个标签——那点区分由这两个标签同时挂着承担。原因与被否掉的备选见 [.agents/notes/implemented/process/2026-11-09-bug-reports-fixed-means-landed.md](../.agents/notes/implemented/process/2026-11-09-bug-reports-fixed-means-landed.md)。
- **成员工作目录**：成员会话的工作目录（cwd）就是小队工作区（本仓），所以摘要与提交都落在本仓。
- **实测证据**：
  - 看板卡会话确实持有十个 `squads_*` 工具（`squads_list` / `squads_read` / `squads_create` / `squads_update` / `squads_delete` / `squads_run_member` / `squads_run_squad` / `squad_member_add` / `squad_member_update` / `squad_member_remove`）；一张临时探测卡跑出这份清单后已删除。
  - 一次真实点名跑出的成员会话 `session-979e4476-eb4f-46c9-b39f-5f742ca4e63c`，工作目录是本仓，18 步、约 4.1 万输入 token 与 1.7 万输出 token；当天服务器只有 3 条置顶模板帖、没有真实反馈，因此没有产生摘要文件与卡片。

### 主卡与子卡批量执行模型

看板采用「主卡挂功能组、子卡挂反馈项」的批量处理模型。相似或属于同一功能组的反馈聚拢在同一张主卡下，启动主卡即可并发执行整棵子任务树。为避免消耗不受控，所有卡片初始均落入 todo 列，批量执行的触发时机完全由人工审查后决定。

### 新增应用三步流程

当有新应用接入本归集机制时，依序执行以下三步：
1. 把机器人邀请进新应用的 Discord 服务器。
2. 在智能体小队中新增一名成员，member brief 参考 Whale DSH 模板调整对应的 guild id 与论坛频道 id。
3. 在定时任务卡的 prompt 中，于「服务器清单」表格追加一行。

### 语言与交互纪律

本层严格遵循既有约束：Discord 社区内面向用户展示的文字（频道名称、标签、模板、机器人回帖内容）一律使用英文；仓库文档、配置说明与归档摘要正文使用中文。

## 已知限制

以下三条都经过实测，修改权限相关代码前先读：

1. 用户 id 的频道权限覆盖必须用成员类型（type=1）：
   - 当时现象：用户 id 写成角色类型（type=0）时 Discord REST API 不报错，但整条覆盖被服务端静默丢弃；创建 bot-ops 后实测 permission_overwrites 只剩 @everyone 一条，导致管理员与机器人均无法访问该私密频道。
   - 正确做法：用户 id（如 owner_id 与机器人自身的 application_id/user_id）的权限覆盖必须显式传入成员类型 type=1，仅角色使用 type=0。
2. 对 @everyone 关闭「查看频道」的私密频道自锁（403 Missing Access）：
   - 当时现象：对 @everyone 关闭 VIEW_CHANNEL 的频道若未在创建时显式加入机器人自身的放行覆盖，机器人随后发出的 PATCH 与 DELETE 全部返回 403 Missing Access 发生自锁，机器人既看不见该频道也无法修改自己的覆盖，只能由服务器 owner 在客户端界面手工删除或放行。
   - 正确做法：创建该私密频道时一次性带上机器人的成员覆盖（实测创建路径返回 201 成功并完整保留三条覆盖）。
3. 修改别人创建的论坛帖的 applied_tags 需要 MANAGE_THREADS 权限（1 << 34）：
   - 当时现象：早期误将 MANAGE_THREADS 算成 1 << 30（该位实际为 MANAGE_GUILD_EXPRESSIONS），导致真实用户发帖后机器人修改 applied_tags 稳定返回 403 Forbidden，只有机器人自己创建的帖子才能成功打上标签。
   - 正确做法：赋予机器人 MANAGE_THREADS（1 << 34 = 17179869184）权限，修好权限后实测 tags.applied 成功。

其他限制：
- 显式校正 permission_overwrites 等于「以 structure.json 为准」：在托管频道里手工添加的覆盖会被清掉。
- 权限位按契约发整数；Discord 文档写的是字符串形式，实测接受数字，但若有严格校验需改成字符串。
- PATCH 的 available_tags 会按契约顺序重排；Discord 端已有标签若被人工改名，脚本会新建同名标签而不是改旧标签。标签英文化这一轮是整组换名：三个论坛频道的前三个标签统一为 Pending / AI replied / Needs human，后面才是各频道自己的产品阶段标签（Fixed / Cannot reproduce、Evaluating / Planned / Implemented / Not planned、Resolved）。标签按名字匹配，所以这一轮整组都算新标签，PATCH 里传的全是英文名；实测 available_tags 整表替换后中文标签没有残留，无需在客户端手工清理旧标签。
- structure.json 的 ackTag / escalationTag 与论坛标签是同一次改动的一部分：两者加上机器人内置的 pendingTag 默认值 Pending，必须同时指向频道上真实存在的标签名，否则机器人打标会静默变成 tags.skipped。改标签名时这三处要一起改。
- 频道级 GET /channels/{forumId}/threads/active 在实测环境里返回 {"message":"404: Not Found","code":0}（路由级 404，不是权限问题），Guild 级 GET /guilds/{guildId}/threads/active 才可用；模板帖因此走 guild 级列表 + parent_id 过滤。
- prune 判断基于本次运行的本地投影（现有频道 + 本次创建/改动），不重读远端；若期间他人往待清理分类里加了频道，本地看不见。
- position 用全局连续序号分配，若将来有人在 Discord 里手工拖动排序，下一次 apply 会把顺序拉回契约顺序。
- 目录参数的可移植写法：Node 26.13.1 下 `node --test discord/test/` 与 `node --test discord/bot/test/` 都直接展开；Node 24.22.3 与 25.8.1 上 `node --test discord/test/` 会把目录当模块路径加载并报 MODULE_NOT_FOUND（`bot/test/` 因为有 `test/index.js` 兼容入口而照常工作），这两个版本要用 glob 或裸 `node --test`。这是运行时行为，不是测试本身失败。

## 许可证

Apache License 2.0，见 [`LICENSE`](../LICENSE)。
