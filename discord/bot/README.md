# Whale 反馈机器人 · Discord 论坛自动回帖与分流

<p align="center">
  <img src="https://img.shields.io/badge/Node.js-26-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="Node.js 26">
  &nbsp;
  <img src="https://img.shields.io/badge/dependencies-0-4c6ef5?style=flat-square&amp;labelColor=454a54" alt="零依赖">
  &nbsp;
  <img src="https://img.shields.io/badge/license-Apache--2.0-blue?style=flat-square" alt="License">
</p>

<p align="center">
  <strong>在反馈论坛里回帖、打标签，答不了就转人工</strong><br>
  <em>Discord Gateway · 严格 JSON 输出 · 按模板追问 · 失败降级 · launchd 常驻</em>
</p>

这个机器人服务于 Whale（DeepSeek Harness (DSH) 的手机遥控客户端）的社区服务器。它用 Discord Gateway 长连接接收新帖，经本机 magpie 网关调用模型，只在 FEEDBACK 分类的三个论坛频道里自动回复。

- **缺什么问什么：** 必填信息不全时，由程序拼出只含缺项的模板来追问，不替用户猜。
- **不刷屏：** 同一帖最多自动回复 3 次；缺项没有变化就不再回帖。
- **出错有退路：** 模型不可用时回复固定话术、打上 `Needs human`，并在 bot-ops 频道留一条摘要。

Discord 里给用户看的内容一律是英文：分类名、频道名、topic、标签名、模板帖、机器人回复和系统提示词。日志、CLI 报错和本文档是中文。

## 功能

| 路径 | 作用 |
| --- | --- |
| index.mjs | 入口。解析环境变量、加载频道结构、解析频道 id、连 Gateway、分发事件；`--selfcheck` 跑离线自检 |
| lib/gateway.mjs | Gateway 客户端（心跳、identify、指数退避重连）与 Discord REST 传输层（含 429 重试） |
| lib/feedback.mjs | 业务编排：取上下文、调模型、回帖、打标签、降级 |
| lib/model.mjs | magpie OpenAI 兼容客户端：严格 JSON 解析、空内容升级重试、429 退避 |
| lib/state.mjs | 去重与冷却状态，落 `bot/state/state.json` |
| test/bot.test.mjs | node:test 单测，mock fetch 与假 WebSocket |
| test/index.js | 兼容入口，只为让 `node --test discord/bot/test/` 能跑（见下文「已知限制」） |

频道结构的单一事实源是 `discord/structure.json`（由调度方维护，机器人只读）。文件缺失或损坏时回落到 index.mjs 里的内置默认值（`DEFAULT_STRUCTURE`），并在日志里留一行 `structure.fallback`。`DEFAULT_STRUCTURE` 与 `discord/structure.json` 保持逐字段零差异（实测 differences: 0），单测已锁定结构一致性，任一边漂移立即红灯。

## 快速开始

需要 Node 26（用到全局 WebSocket、全局 fetch 与 `node:test`；24 与 25 下单测同样通过），不安装任何 npm 包。

```sh
mkdir -p discord/bot/state
DISCORD_BOT_TOKEN=... MAGPIE_BASE_URL=http://127.0.0.1:3425 MAGPIE_MODEL=antigravity/gemini-3.8-flash \
  node discord/bot/index.mjs
```

缺 `DISCORD_BOT_TOKEN` 时立刻打印 `缺少环境变量 DISCORD_BOT_TOKEN：请先导出机器人令牌再启动。` 并以退出码 1 结束，不会连网。

### 自检

```sh
DISCORD_BOT_TOKEN=dummy node discord/bot/index.mjs --selfcheck
```

自检不发起任何网络请求（单测里把 `globalThis.fetch` 换成抛异常的桩来证明这一点），正常输出一行：

```
selfcheck ok checks=17/17 failed=0
```

失败项会逐行打到 stderr，退出码 1。

### 单元测试

```sh
node --test discord/bot/test/                    # 目录形式（靠 test/index.js 兼容）
node --test 'discord/bot/test/*.test.mjs'        # glob 形式，永远可用
```

## 配置

- 目标服务器：Whale DSH，guild id 1565894382421286972，owner id 1005862327775662162。
- 机器人实例：用户名 Whale，application id 1565900726763520040。
- 常驻服务：本机 launchd 托管，label 为 dev.whale.discord-bot。
- 环境变量与令牌：文件路径 ~/.config/whale-discord-bot/env（权限 chmod 600），令牌绝不写入仓库或代码。
- 运行日志：discord/bot/state/bot.out.log 与 discord/bot/state/bot.err.log（即 bot.{out,err}.log）。

### 模型网关与选型

- 模型通道：本机 magpie 网关 http://127.0.0.1:3425，提供 OpenAI 兼容的 /v1/chat/completions 接口。
- 模型取值：MAGPIE_MODEL=antigravity/gemini-3.8-flash。
- 选型理由与实测对比：
  对同一个真实反馈提示词进行基准实测（该次实测发生在中文版本）：
  - antigravity/gemini-3.8-flash：4.0 秒返回合法 JSON。
  - ollama-cloud/deepseek-v4.1-flash:1017：需要 21.8 秒且 reasoning 吃掉大量 token。
  由于机器人面向 Discord 社区用户实时交互，4 秒与 22 秒是交互体验的质变，且无需为 reasoning 消耗额外 token，因此选定 gemini-3.8-flash。

## 常驻运行

配置文件与日志路径：
- env 配置文件：~/.config/whale-discord-bot/env（必须 chmod 600）。
- 日志输出：discord/bot/state/bot.out.log 与 discord/bot/state/bot.err.log。

配置与部署步骤：

```sh
mkdir -p discord/bot/state ~/.config/whale-discord-bot
cp discord/.env.example ~/.config/whale-discord-bot/env && chmod 600 ~/.config/whale-discord-bot/env
# 填好 DISCORD_BOT_TOKEN 与 MAGPIE_MODEL=antigravity/gemini-3.8-flash
cp discord/deploy/launchd/dev.whale.discord-bot.plist ~/Library/LaunchAgents/
```

三条核心运维命令（装载 / 卸载 / 查看状态）：
- 装载：`launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/dev.whale.discord-bot.plist`
- 卸载：`launchctl bootout gui/$(id -u)/dev.whale.discord-bot`
- 查看状态：`launchctl print gui/$(id -u)/dev.whale.discord-bot`

改过 plist 或 env 之后先 `bootout` 再 `bootstrap`，只 `kickstart` 不会重读环境变量。

KeepAlive 为真：进程退出（含重连 8 次后的非零退出）会被 launchd 在 `ThrottleInterval` 10 秒后拉起。标准输出与错误日志分别落到 `discord/bot/state/bot.out.log` 与 `discord/bot/state/bot.err.log`。

## 行为契约

- Gateway intents = 1 + 512 + 32768 = 33281。收到 HELLO 就发心跳并按 `heartbeat_interval` 续心跳（心跳带最近一次 seq），READY 之前发 IDENTIFY。
- 心跳存活判据按 tick 计数、不看墙钟：READY 之后连续两个心跳周期一个入站帧都收不到（ACK 或任意帧都算活着），就以 4000 / `no-ack` 主动断开并走同一套退避；READY 之前不计时。僵尸连接（TCP 还挂着、对端已死）靠这条收敛，正常连接每拍都有 ACK，不会被误杀；触发时先留一行 `gateway.heartbeat-unanswered`。
- 断线按 1s、2s、4s、8s、16s、32s、60s、60s 退避重连，累计 8 次仍失败则退出码 1。op7 与 op9 都按重新 identify 处理（不做会话续传），READY 之后重连计数归零。
- 触发点：论坛频道里的 THREAD_CREATE（type 11），以及文本频道的 MESSAGE_CREATE。文本频道只处理 @ 机器人或该频道首条消息；论坛帖内的 @ 消息照常处理，普通跟帖只在帖作者本人补信息且该帖还挂着 `Pending` 时进跟帖闭环（见「按模板追问」）。自己与其他 bot 的消息一律忽略。
- 模型：`POST ${MAGPIE_BASE_URL}/v1/chat/completions`，要求严格 JSON（category/severity/escalate/fields/missing/reply）。`max_tokens` 先 1200；内容为空或不是合法 JSON 就升到 2000 再要一次；仍失败按降级处理。只读 `choices[0].message.content`，`reasoning` 一类字段不当正文。
- 回帖：正文超过 1600 字时截断且保留结尾；不在回复前附加原帖内容。escalate 为真时用 `<@ownerId>` 前置 mention 服务器 owner。
- 打标签：只要 structure.json 声明过、且运行时 `available_tags` 里真实存在的名字。缺项非空打 `Pending`；缺项补齐打 ackTag（`AI replied`）并摘掉 `Pending`；escalate 额外打 escalationTag（`Needs human`）。名字对不上就跳过并记一行 `tags.skipped`。
- 去重与冷却：同一 message id 只处理一次；同一帖最多 3 次自动回复，两条路径共用这份计数；新帖主路径两次自动回复至少间隔 10 分钟，补帖路径不设时间冷却（见「按模板追问」）。状态在 `bot/state/state.json`，损坏时重建。
- 降级：模型连续失败 → 回固定话术 `Thanks, I have flagged this for a human to look at.` + 打 `Needs human` + 把错误摘要（`[degraded] auto-reply failed thread=... reason=...`）发到 bot-ops。
- 启动：解析频道（`GET /guilds/{id}/channels`）遇到网络错误（Node 的 `fetch failed`）时在进程内按 1s、2s、4s、8s、16s、32s、60s 退避重试，最多 8 次（次数与节奏都取 Gateway 重连那一套：`RECONNECT.maxAttempts` 与 `backoffDelay`，合计等待约 123 秒），第 8 次仍失败才以退出码 1 结束；确定性的 REST 拒绝（401/403/404…）不重试，直接退出。顶层失败行带 `cause.code`（`启动失败：fetch failed (ECONNREFUSED)`），十分钟的断网因此只换来约 4 次冷启动而不是每分钟一次。
- 429：读 `retry_after` 等待后重试，同一请求最多两次。

## 按模板追问

- 字段表在 `discord/structure.json` 的 `postFormats` 里，三个论坛频道用各自的 `format`（`bug` / `feature` / `help`，键名不变）引用；文件里没有 `postFormats` 时用 `lib/feedback.mjs` 的内置兜底常量，读文件优先。字段名、hint、模板、示例一律英文，模板行一律 ASCII 方括号（`[Device / OS]`），不用全角【】：Discord 代码块的等宽字体没有中日韩字形，会退回比例字体，全角括号那几行看起来就像多缩进了一截。
- 系统提示词按频道 format 生成，全英文：角色、JSON 契约、该频道的字段表（`key | field name | required 或 optional | hint`）、模板原文，外加三条硬规则——never promise a fix timeframe、never guess facts the user did not state、`fields` carries only text that actually appears in the post。`escalate` 的四种触发条件也写在提示词里。用户提示词同样英文（`Channel` / `Template` / `Title` / `Poster` / `Body` / `Author follow-up (thread reply)`），带原帖标题与正文。
- 模型返回 `{ category, severity, escalate, fields, missing, reply }`。`fields` 不是对象就置空对象；`missing` 不是数组就按该模板的必填项减去 `fields` 里已有值推导；缺 `reply` 仍算无效输出，照旧走 1200→2000 tokens 升级重试。
- 追问话术：`missing` 非空时**正文由程序拼装，不看模型排版**：Discord 会把以 1. 2. 3. 开头的行渲染成有序列表，把后续行吸进列表项造成缩进错乱；所以改为程序确定性拼装——第一段 `To pinpoint this I still need: Device / OS, Whale version, …`（缺项字段名用英文逗号加空格连接），第二段一句 `Copy the block below, fill it in, and reply here:`，第三段一个三反引号代码块（等宽、可一键复制、不被 markdown 吃掉），内容是 `postFormats[fmt].template` 里挑出的缺项行——`steps` 缺了就带 `1.` `2.` `3.` 三行，`expected_actual` 缺了就同时带 `[Expected]` 与 `[Actual]` 两行。模板行与字段名按关键词对齐（去掉冠词与人称后一致即可）：字段名 `Where you get stuck` 命中的是模板里的 `[Where I get stuck]` 那行，追问里出现的始终是模板自己的写法。代码块内一律剔除反引号，避免提前闭合；整条正文仍受 1600 字截断保护。这一分支模型返回的 `reply` 整段丢弃。`missing` 为空时才用模型的 `reply`：给可执行的下一步，或说明已转人工。
- 状态机：缺字段 → 只打 `Pending`；齐了 → 摘 `Pending` 打 `AI replied`；升级才加 `Needs human` 并 mention owner。三个论坛频道共用这三个状态标签，且顺序固定为 `Pending`、`AI replied`、`Needs human` 打头：feature-requests 后面再接 `Evaluating`、`Planned`、`Implemented`、`Not planned`，bug-reports 后面再接 `Fixed`、`Cannot reproduce`，help 后面再接 `Resolved`。因此三个论坛频道都走同一套状态机，不会再在 feature-requests 静默跳过打标。缺字段时不升级、不 @ 人：`escalate` 只在前置条件必填齐全但结论仍不明确、涉及账号隐私、疑似服务故障、用户明确要求人工这四种情况为真；缺字段时必须为假——代码另有 `resolveEscalate` 硬约束：`missing` 非空时无论模型返回什么，一律按 `escalate=false` 处理并记一行 `escalate.downgraded`（`message=missing-not-empty`）。实测三条极简帖在收窄后 `escalate` 全为 false（该次实测发生在中文版本：「用不了」「加个深色模式」「配对不上」；英文提示词下极简帖同样返回 missing=[device_os,app_version,steps,expected_actual] 且 escalate=false，信息齐全帖返回 missing=[]）。
- 跟帖闭环：跟帖触发闭环评估需满足三条判据（作者本人 + 仍挂 `Pending` + 缺项签名有变化）。评估前现拉该帖最近 50 条消息（`GET /channels/{threadId}/messages?limit=50`），通过 `composeAuthorHistory` 聚合作者发言：补帖上下文 = 首帖 + 该作者在帖内的全部发言（最近 20 条、单条 800 字、合计 4000 字，超出从最早的丢）；早期只把当前一条当上下文，导致用户补过的设备/版本/步骤根本没进模型视野，永远收敛不了。拉取失败退回「首帖 + 当前这条」并记一行 `followup.history-failed`，不整条忽略。**补帖没有时间冷却**：早期版本的 60 秒冷却把用户 41 秒后补的关键信息直接丢弃，日志 `action=thread-cooldown`，闭环因此断掉；现已彻底移除补帖冷却，防刷只靠两道已有的闸——同帖 3 次自动回复上限（与新帖主路径共用同一份计数），以及「缺项签名未变不回帖」（连配额都不消耗，只记一行 `followup.unchanged`）。缺项补齐 → 摘 `Pending`、打 `AI replied`，回一句可执行的下一步；缺项变少 → 继续留 `Pending`，只追问新缺的那几项（同样走代码块）；缺项一字未变 → 不回帖。非作者、机器人、webhook、没有 `Pending` 标签的跟帖都不评估。新帖主路径的 10 分钟间隔保持不变；补帖冷却配置项已移除——补帖无时间冷却，`discord/structure.json` 里再写也不会被读，`--selfcheck` 也不再校验它。收敛性实测证据：用真实帖 thread 1565920004027719720 的历史重放，`composeAuthorHistory` 拼出两条作者消息，模型返回 `missing=[]`、`escalate=true`、reply「已将此异常转交技术人员排查。建议您先尝试重启应用并检查网络连接后重试。」——即缺项清零、标签会从 `Pending` 翻到 `AI replied + Needs human` 并把 owner @ 上。该次实测发生在提示词仍是中文的版本，所以贴的是当时的中文回复原文；英文化后同一路径返回的是英文，实测追问正文非 ASCII 字符为 0。
- 关掉跟帖闭环：把 `discord/structure.json` 顶层的 `followUpOnAuthorReply` 改成 `false`，再重启 LaunchAgent（先 `bootout` 再 `bootstrap`）；缺省按 `true` 处理。关掉后未 @ 的跟帖连频道元数据都不查。
- 信息不全时机器人会追问而不是乱答：原文里没写的东西不替用户编，缺什么问什么，同时在标签上留 `Pending`，一眼能看出这条还没闭环。

## 日志

每行一个 JSON 对象，固定带 `ts`/`level`/`event`/`channelId`/`threadId`/`action`，可选字段按需附加。令牌在写日志前就被替换成 `[redacted]`，任何字段都不会出现原文。

```sh
tail -f discord/bot/state/bot.out.log | grep -v '"level":"debug"'
```

## 故障排查

| 现象 | 排查方向 |
| --- | --- |
| 退出码 1 且 stderr 提示缺少 `DISCORD_BOT_TOKEN` | LaunchAgent 的 env 文件没 source 成功：确认 `~/.config/whale-discord-bot/env` 存在且可读 |
| 启动后立刻 `gateway.reconnect-exhausted` | 令牌失效、网络不通或 intents 未在 Bot 页面开启（Message Content 必须打开） |
| 一直在 `gateway.reconnect-scheduled` | 看 `delayMs` 是否已经顶到 60000；8 次后会退出，launchd 再拉起等于无限重试，日志会很长 |
| 收到帖子但没回帖 | 查 `feedback.skipped`：`duplicate-message` 是同一消息二次投递，`thread-limit` 是打满 3 次，`thread-cooldown` 是新帖主路径的 10 分钟冷却（补帖路径不会出现这个原因） |
| 回帖了但没打标签 | 查 `tags.skipped`：论坛频道的 `available_tags` 里没有该名字，或频道元数据没取到 |
| 报 `feedback.degraded` | 模型服务不可用或输出始终不是 JSON；同时会在 bot-ops 频道留一条摘要 |
| 403 / 401 | 机器人在该频道没有发消息或管理帖子的权限，或令牌被重置过 |

## 已知限制

- Node v25 把 `node --test` 的位置参数里的目录当成模块入口，`node --test discord/bot/test/` 会先落到 `test/index.js` 再由它 require 真正的测试文件；用 glob 形式则绕开这层兼容。
- 论坛帖只按 `THREAD_CREATE` 触发，机器人上线前的历史帖不会被补回复。
- 机器人不上传附件、不读图片，帖子里只有图片时按「正文为空」处理。
- `discord/bot/state/` 是运行期产物（state.json 与两个日志），不进版本库。
- 首帖取不回来时（首帖被删或读权限不足）只记一行 `starter-missing`，既不回帖也不降级，表现为「有新帖但机器人一声不响」，只能翻日志发现。
- 「缺项未变化就不回帖」的判据放在进程内存里：重启后第一轮跟帖会再答一次（此后恢复去重），3 次配额是按帖落盘的，不受影响。
- 打标签失败只留一行 `tags.apply-failed`，回帖照样成功，表现为「机器人回了但工单状态没变」。
- Gateway 不做 resume：令牌失效或 Bot 页面的 Message Content intent 被关掉时，会进入「重连 8 次 → 退出码 1 → KeepAlive 10 秒后拉起」的死循环，日志快速增行并持续消耗 IDENTIFY 配额，需要手动 `launchctl bootout` 止损。

## 许可证

Apache License 2.0，见 [`LICENSE`](../../LICENSE)。
