# Agent Note: Discord 社区与 AI 反馈机器人落地架构决策

Status: implemented

## Problem

Whale 作为面向真实用户的 iOS 遥控器与开发辅助产品，需要一个用户社区来集中收集 Bug 反馈、功能建议与使用求助。如果直接采用传统的单一大群聊或扁平文字频道，反馈很快会被闲聊淹没，无法形成结构化的缺陷跟进；维护者也无法做到 7x24 小时实时回复每一个使用疑问。

我们需要一套开箱即用、维护成本极低且能自闭环的社区支持机制：既能提供秒级的自动首轮响应与基础排错，又不能任由 AI 自由幻觉或在复杂故障时给出错误承诺；同时基础设施必须轻量可控，不引入额外的重型运维组件、不泄露云端鉴权凭据，并在权限和网络层面对 Discord API 的边界有清晰的工程保障。

## Decision

已在 [discord/README.md](../../../../discord/README.md) 与 [discord/bot/README.md](../../../../discord/bot/README.md) 落地完整的 Discord 社区结构与零依赖 Node 25 AI 反馈机器人，事实与契约收拢在单一事实源 [discord/structure.json](../../../../discord/structure.json)。

### 1. 实体与常驻拓扑

- 服务器：Whale DSH，guild id 1565894382421286972，owner id 1005862327775662162。
- 机器人：用户名 Whale，application id 1565900726763520040，Node 25 零依赖实现，由本机 launchd 托管（label dev.whale.discord-bot）。
- 凭据隔离：机器人令牌仅存放在本机 ~/.config/whale-discord-bot/env（权限 chmod 600），代码与仓库不落地任何密钥。
- 日志管道：运行输出直接定向至 discord/bot/state/bot.out.log 与 discord/bot/state/bot.err.log，支持结构化 JSON 日志排查。
- 机器人权限：整数固定为 292326337616。由 11 个权限位按位或累加构成：
  VIEW_CHANNEL(1024) + SEND_MESSAGES(2048) + SEND_MESSAGES_IN_THREADS(1<<38 = 274877906944) + ADD_REACTIONS(64) + MANAGE_CHANNELS(16) + MANAGE_MESSAGES(8192) + EMBED_LINKS(16384) + ATTACH_FILES(32768) + READ_MESSAGE_HISTORY(65536) + MANAGE_ROLES(1<<28 = 268435456) + MANAGE_THREADS(1<<34 = 17179869184) = 292326337616。

### 2. 为什么是论坛频道 + 帖子标签

- 传统文字频道（Text Channel）是扁平且非结构化的连续消息流。多个用户并发反馈时，文字频道内的消息会严重交错，维护者无法追踪单个问题的状态、复现进展与归档历史。
- 论坛频道（Forum Channel）天然以帖子（Thread）为隔离边界。用户发起的每一个问题都拥有独立的标题、首帖正文与跟帖上下文，天然适配 issue/ticket 的生命周期管理。
- 帖子标签（applied_tags）充当了免数据库的轻量级状态机。各论坛频道标签整组采用英文：在 bug-reports 中使用 Pending / AI replied / Needs human / Fixed / Cannot reproduce，在 help 中使用 Pending / AI replied / Needs human / Resolved，在 feature-requests 中使用 Pending / AI replied / Needs human / Evaluating / Planned / Implemented / Not planned（该次实测在初期使用中文「待处理」「AI已回复」「需人工」等标签，后随全英文改造整组迁移为英文）。机器人通过 Discord 原生 REST 接口直接修改 applied_tags，不仅让提问者与社区成员直观看到处理进度，还让机器人、社区成员与维护者基于 Discord 原生 UI 达成状态共识，无需引入外部看板系统。

### 3. 为什么全自动首轮 + 需人工升级

- 自动化首轮响应解决的是「等待体验与信息补全」。用户在 Discord 发帖时往往缺少关键环境信息（如设备型号、iOS 系统版本、操作步骤或报错日志）。机器人通过 Gateway 监听 THREAD_CREATE 事件，在几秒内提供首轮结构化回复，引导用户补充缺失信息，或针对已知常识问题提供直接解答，极大降低了维护者的重复沟通成本。
- 需人工升级（Escalation）守住质量与安全底线。大语言模型存在幻觉风险，且无法越权处理账号安全、未定型的功能决策或深度代码级缺陷。机器人设计了严格的 JSON 输出契约：若模型判定 escalate 为 true，或输入信息不足以给出确切答案，机器人会自动打上 Needs human（需人工）标签，并在回复中前置 `<@ownerId>` 呼叫服务器管理员介入。
- 频次保护与死循环防护：同一 message id 去重防抖；单个帖子最多允许 3 次自动回复；同一帖子两次自动回复必须间隔至少 10 分钟；严格忽略机器人自身与其他 Bot 消息，彻底杜绝多 Bot 互相触发死循环或刷屏。

### 4. 为什么用本机 magpie 而不是云端 key

- 架构自治与凭据收敛：本机已部署统一的 magpie 模型网关（http://127.0.0.1:3425），提供标准 OpenAI 兼容的 /v1/chat/completions 接口。机器人直接连接 127.0.0.1 闭环通信，无需直接管理或持有各云端大模型厂商的 API Key，避免了凭据外泄与计费失控风险。
- 实测选型对比：
  对同一份真实用户反馈提示词进行了基准测试：
  - antigravity/gemini-3.8-flash：4.0 秒返回合法 JSON。
  - ollama-cloud/deepseek-v4.1-flash:1017：需要 21.8 秒，且其 reasoning 输出消耗了大量无谓 token。
  在 Discord 交互场景中，4 秒响应能给用户实时的对话感，而 22 秒延迟极易让用户误以为 Bot 掉线或无响应；且结构化提取不需要长思考链消耗 token。因此选定 MAGPIE_MODEL 为 antigravity/gemini-3.8-flash。

### 5. 发帖模板、字段抽取与跟帖闭环机制

- 为什么是「三处落点」而非官方模板：
  Discord 原生论坛频道的 template 字段对第三方 Bot 不可用（PATCH 请求返回 403 Forbidden，code 20017），forum-guidelines 端点实测返回 404 Not Found；而调用文字频道置顶接口 PUT /channels/{id}/pins/{messageId} 则返回 403 Forbidden（code 50013）。因此模板规范无法依靠 Discord 官方单一表单功能承载，改为三处落点组合落地：
  1. 频道 topic：打开频道即可看到的一句话发帖指引，由 provision.mjs 在 apply 时写入。
  2. 置顶模板帖：频道内唯一一条置顶帖，包含字段说明、可直接复制的代码块与填写示例。置顶帖子必须使用论坛线程专属接口 PATCH /channels/{threadId} {"flags": 2}（实测返回 200，thread 的 flags 变为 2；切勿使用 pins 端点）。
  3. 机器人追问：在用户发帖缺少必填项时，由机器人自动回帖追问。
- 字段契约与单一事实源：
  各频道的字段定义（key、英文名称、是否必填、hint、模板行与示例）统一定义在 [discord/structure.json](../../../../discord/structure.json) 的 postFormats 对象中，三个论坛频道通过 format（bug / feature / help）引用。反馈机器人启动和运行时优先读取该文件；若文件缺失或损坏，回退至 lib/feedback.mjs 内置的 DEFAULT_POST_FORMATS 兜底配置。
- 标签状态机与三频道共用：
  三个论坛频道共用同一套状态流转标签：feature-requests 保留原有的 4 个产品阶段标签（Evaluating、Planned、Implemented、Not planned），在前方统一插入 Pending、AI replied、Needs human 三个状态标签。状态机流转规则：
  - 缺失必填字段：打 Pending 标签；
  - 必填字段齐全：摘除 Pending 标签，打上 AI replied 标签；
  - 满足升级条件：在打上 AI replied 的基础上追加 Needs human 标签，并前置 mention 服务器 owner。
- 升级条件硬约束与降级收窄（resolveEscalate）：
  escalate 仅在必填前置条件齐全且满足四类情形之一时为真：结论仍不明确、涉及隐私、疑似服务故障、用户明确要求人工。当必填字段缺失时，escalate 必须为假。代码中通过 resolveEscalate 施加硬约束：只要 missing 列表非空，无论模型输出何值，一律强制降级为 escalate=false，并记录日志 escalate.downgraded（message=missing-not-empty）。实测针对三条真实极简发帖（该次实测发生在中文版本：「用不了」「加个深色模式」「配对不上」；英文提示词下极简发帖同样返回 missing=[device_os,app_version,steps,expected_actual] 且 escalate=false，信息齐全帖返回 missing=[]），在收窄约束下判定 escalate 全为 false，彻底杜绝了因信息不全而误 @ 人工的打扰。
- 程序化拼装追问正文：
  当 missing 非空时，追问正文完全由代码程序化拼装，该分支下大模型返回的 reply 整段丢弃。拼装格式固定为：第一段列出缺项英文名清单（`To pinpoint this I still need: ...`）、第二段引导语（`Copy the block below, fill it in, and reply here:`）、第三段为三反引号包裹的等宽代码块，内容从 postFormats 模板中精准提取对应的缺项行（例如缺失 steps 时自动带出 1. 2. 3. 占位行，缺失 expected_actual 时同时带出 [Expected] 与 [Actual] 两行）。代码块输出前统一剔除内部反引号防止提前闭合，并受 1600 字截断保护。
- 跟帖闭环判据与移除时间冷却：
  论坛帖内普通跟帖触发评估必须严格同时满足三项判据：
  1. 发言者为原帖作者本人（非作者、机器人、webhook 一律忽略）；
  2. 该帖子当前 applied_tags 中仍挂有 Pending 标签（已解决或未进入追问流程的帖子不处理）；
  3. 本次提取的缺项签名较上次发生变化（若缺项未变，直接跳过并记录 followup.unchanged，不发消息、不消耗回复配额）。
  防刷机制完全由同帖最多 3 次自动回复上限（与新帖主路径共享配额）和缺项签名判重兜底。补帖路径彻底移除了时间冷却：早期版本曾设置 60 秒冷却，实测中用户在看到追问后平均 41 秒即完成关键信息补充，结果直接被 action=thread-cooldown 拦截并丢弃，导致跟帖闭环断裂；移除冷却后用户能即时得到响应。
- 补帖多轮历史上下文拼接（composeAuthorHistory）：
  跟帖闭环的评估上下文采用 composeAuthorHistory 动态拼装：拉取该帖最近 50 条消息，筛选出原帖作者本人的全部发言（包含首帖），按时间正序排列，最多保留 20 条，单条截断至 800 字，合计总字符数上限为 4000 字（超出时从最早的历史消息开始淘汰）。此举保证了用户分多轮补充的设备型号、版本、复现步骤等关键信息能完整呈现在模型视野中。
- 收敛性的实测重放证据：
  针对真实工单 thread 1565920004027719720 进行历史重放验证（该次实测发生在中文版本）：composeAuthorHistory 成功聚合两条作者发言，模型评估返回 missing=[]（缺项清零）、escalate=true、reply 为「已将此异常转交技术人员排查。建议您先尝试重启应用并检查网络连接后重试。」。帖子状态机顺利将 Pending 标签摘除，替换为「AI replied + Needs human」并成功 @ownerId，证明多轮跟帖能够稳定收敛并形成闭环（英文化后同一路径返回全英文且非 ASCII 字符为 0）。
- 纯 `@` 跟帖前置回落（`mention-without-content`）：
  `discord/bot/lib/feedback.mjs` 的 `handleMessageCreate` 此前把纯 `@` 跟帖（`stripMentions` 后为空串）照样送进 `processPost`，模型对着空正文判三项全缺，于是重复追问并把已回复的帖打回 `Pending`（现场案例：thread `1566653584718696559` 的消息 `1566662437112123393` 引出 `1566662464958111797`）。已在 commit `664a7e6`（仅改 `discord/bot/lib/feedback.mjs` 与 `discord/bot/test/bot.test.mjs`）在 `stripMentions` 之后增加一条前置回落：`mentioned` 且 `body === ''` 时记一行 `feedback.ignored` / `mention-without-content` 并返回 `{ action: 'ignored', reason: 'mention-without-content' }`；不重读首帖、不喂模型、不产出追问、不动标签，模型评估链路（`buildUserPrompt` / `missingFor` / 提示词 / 标签判据）零改动。复核证据：`stripMentions` 自身 `replace` + `trim`，实测 `<@123>`、`<@123> `、` <@123>`、`<@!123>`、`<@123>\n`、`<@123>  `、双 `@` 全部剥成 `""`；新单测断言 `model.calls=0`、无 `getMessage`、无 `createMessage`、无 `editChannel`、`applied` 仍 `['a']`、恰好一行 `feedback.ignored`；`node --test discord/bot/test/` 65/65 绿；重启后新 `gateway.ready`，`tags.skipped` 与 `feedback.degraded` 0→0。

### 6. 全英文改造与线上迁移（语言决定、渲染根因、迁移顺序与兜底保障）

- 语言决定与受众边界：
  Whale 的 Discord 社区面向美国用户，因此凡是在 Discord 里用户可见的内容全部采用英文——包括分类名（FEEDBACK / COMMUNITY / VOICE）、频道名、频道 topic、标签名、置顶模板帖正文、机器人回复与系统提示词。仓库文档、CLI 报错与机器人运维日志则保持简体中文，因为它们只在终端与日志中展示，面向内部维护者。
- 渲染根因（英文化的直接诱因）：
  此前置顶模板帖排版出现视觉缩进错位，经逐行 dump 码点排查确认，42 行正文没有任何前导空白；但其中的【 是 U+3010、】 是 U+3011 全角括号。Discord 客户端代码块的等宽字体不含中日韩字形，遇到全角字符时退回到系统的比例字体渲染，导致【 开头的行在视觉上比 1. 开头的行缩进了一截。改成 ASCII 方括号 [ ] 与全英文正文后，等宽对齐恢复正常。
  放弃的方案：在代码块里补前导空格对位。由于不同操作系统与客户端的 fallback 字体和字形度量各异，在一个客户端补空格只是把错位搬到其他客户端，无法普适解决。
- 线上迁移现状：
  - 分类原地改名：分类通过 existingId 定位改名为 FEEDBACK / COMMUNITY / VOICE，provision.mjs 脚本发出 [update] 而非 create，实测执行结果为 created=0 updated=11，平滑完成原地更新；
  - 语音频道：现有语音频道按 existingId 原地改名为 Voice Lounge（id 1565894383126188189）；
  - 论坛标签整组替换：三个论坛频道标签整组换成英文（Pending / AI replied / Needs human / …），实测 available_tags 经整表替换后，Discord 服务端旧中文标签没有残留，无需在客户端手工清理；
  - 频道 topic：全部七个频道的 topic 完成全英文更新；
  - 模板帖重建与置顶：三条模板帖删掉中文版后，按英文标题重新创建（新 id 分别为 bug-reports: 1565937226922328084、feature-requests: 1565937234308243536、help: 1565937241677766656），并通过 PATCH flags=2 重新置顶。
- 迁移时踩到的顺序问题：
  provision.mjs 维护模板帖时以帖子标题（postFormats[fmt].title）为匹配键。标题从中文改为英文等同于全新帖子；若直接 apply，脚本会判定原英文标题帖子不存在而直接新建，导致中英各三条并存。因此这一步必须人工按顺序执行：先在 Discord 客户端手工删除旧中文模板帖，然后再执行 provision.mjs --apply 进行英文帖创建与置顶。
- 兜底结构一致性保障：
  反馈机器人代码内部的 DEFAULT_STRUCTURE（用于在 structure.json 读取失败或损坏时的运行时兜底）必须与 discord/structure.json 保持逐字段零差异（实测 differences: 0）。并通过新增单测（test/bot.test.mjs 中深度比对 DEFAULT_STRUCTURE 与 structure）将一致性钉住——任一边发生漂移立即红灯报警。
- 追问正文关键词对齐机制：
  追问正文里「字段名」与「模板行标签」不是逐字相同（例如 "Where you get stuck" 对应 [Where I get stuck]，"Expected vs actual" 对应 [Expected] 与 [Actual]）。代码中匹配逻辑不能采用恒等匹配，而是通过 labelCoversField 过滤掉冠词与人称（NAME_NOISE: a, an, the, i, you, my, your, and, or, vs）后提取核心关键词对齐；否则英文追问无法正确命中模板占位行，会退化成裸字段名。
- 收敛与语言无关：
  英文化后对模型提示词与状态机流转进行了全面实测验证：在英文提示词下，极简帖仍稳定返回 missing=[device_os,app_version,steps,expected_actual] 且 escalate=false，信息齐全帖稳定返回 missing=[]；实测程序化拼装生成的追问正文非 ASCII 字符为 0，证明英文化改造彻底且功能收敛性与语言无关。

## Alternatives considered

- **Discord Webhook 方案**：
  Webhook 是单向的 HTTP 推流入口，无法与 Discord Gateway 建立持久化的 WebSocket 双向长连接，无法监听论坛频道的 THREAD_CREATE 或 MESSAGE_CREATE 事件；更无法调用 REST API 修改论坛帖子的 applied_tags 标签或读取上下文历史。要实现双向响应与状态机流转，必须使用带有完整权限的 Bot 身份与 Gateway 客户端。

- **Cloudflare Worker 常驻方案**：
  Discord Gateway 协议依赖持久化保持的心跳与长连接。Cloudflare Worker 是无状态的边缘 Serverless 环境，维持常驻的长连接不仅需要消耗昂贵的高级网络配置与 Durable Objects，还存在连接超时限制；更重要的是，Worker 运行在公网边缘，若要调用本机的 magpie 网关，需要配置 Cloudflare Tunnel 或反向代理将内网服务暴露到公网，破坏了内网自闭环的安全边界。因此采用本机 launchd 守护进程运行最为简单、稳定且免费。

- **草稿模式（Draft Mode，人工确认后再发送）**：
  草稿模式指机器人生成回复后不直接公开发送，而是暂存在内部或私密频道中等待管理员点击确认按钮再发送。这种模式需要引入持久化存储以保存草稿状态，还要在 Discord 内搭建基于 Message Component 的审批交互流，极大增加了架构复杂度；同时破坏了首轮响应的秒级时效性。鉴于机器人已经拥有「需人工」升级标签、@ownerId 呼叫机制、3 次回复上限与 10 分钟冷却限制，直接发送并在必要时由人工在帖子中接管是更轻量、更可靠的工程平衡。

- **Discord 官方论坛模板字段与 Pins 置顶接口**：
  最初尝试利用 Discord 官方提供的论坛模板功能，调用 PATCH /channels/{id} 尝试设置 template 字段，服务端返回 403 Forbidden（错误码 20017）；尝试请求 forum-guidelines 端点返回 404 Not Found；随后尝试通过普通文字频道的置顶接口 PUT /channels/{id}/pins/{messageId} 置顶模板帖，返回 403 Forbidden（错误码 50013）。实测证明这些官方机制对第三方 Bot 均不可用。最终放弃官方单点模板方案，改为「频道 topic + PATCH flags=2 论坛置顶帖 + 机器人代码块追问」的三处落点组合。

- **大模型自由 Markdown 排版追问内容**：
  早期尝试让模型自由生成追问文案，但 Discord 客户端存在 Markdown 渲染缺陷：以 1. 2. 3. 开头的行会被强制渲染为有序列表，并将其后的缩进行吸入列表项内部，导致整体缩进严重错乱，用户也无法干净复制代码。因此放弃让模型自由排版，改为代码确定性拼装「清单 + 引导语 + 三反引号等宽代码块」，并将该分支下的模型 reply 整段丢弃，确保排版一致且支持用户一键复制。

- **跟帖闭环设置 60 秒时间冷却（thread-cooldown）**：
  早期实现对跟帖闭环设置了 60 秒的时间冷却。然而现场日志排查发现，用户在看到追问后平均 41 秒即补齐了关键信息，但恰好落在 60 秒冷却期内，被系统判定为 action=thread-cooldown 并在日志记录后直接丢弃，导致跟帖闭环彻底中断。因此放弃补帖的时间冷却限制，完全依靠「同帖 3 次回复上限」与「缺项签名未变不回帖」作为防刷屏屏障。

- **补帖仅以最新一条消息作为上下文（只看最后一条消息）**：
  早期版本在跟帖闭环中仅将「首帖 + 当前最新一条消息」作为模型的评估输入。当用户分批次补充信息时（例如第一轮补充版本号，第二轮补充复现步骤），早前补充的内容在最新上下文里丢失，模型反复误报缺失上一轮已补充的字段，导致工单永远无法收敛。因此放弃单一消息上下文，改为由 composeAuthorHistory 聚合作者在帖内的全部发言（最近 20 条、单条 800 字、合计 4000 字上限）。

- **在代码块中为全角括号补前导空格对位（放弃）**：
  在排查置顶模板帖排版视觉错位时，曾考虑保留中文【】并在代码块内手工添加前导空格以对齐 1. 2. 3. 行。但经码点 dump 与实测证明，【 是 U+3010、】 是 U+3011 全角括号，Discord 代码块所用的等宽字体缺少 CJK 字形而退回比例字体渲染；且不同操作系统的 Discord 客户端（macOS / Windows / iOS）其 fallback 字体与字符度量各异，补空格只是把错位搬到其他客户端，无法普适解决。因此放弃补空格方案，全面改为 ASCII 方括号 [ ] 与全英文正文。

- **纯 `@` 跟帖时重读首帖再评估（放弃）**：
  当跟帖被 `stripMentions` 剥成空串时，若回退去重读首帖再送入 `processPost`，会把已经被回复过的正文再喂一次模型，换来重复追问或重复回复；纯 `@` 本身不携带新信息，带正文的跟帖仍归 `handleThreadReply` 处理，因此直接按无新增信息忽略（`mention-without-content`）。

## Consequences

- 社区反馈与自动化客服完整落地，运行于单一的 Whale DSH 服务器与独立 Node 25 进程中，不依赖任何第三方 npm包与外部数据库。
- 频道结构与权限由 provision.mjs 结合 structure.json 幂等管理，任何人为误操作均可通过 --apply 快速校正恢复。
- 落地与迁移过程中真实踩过的坑及其工程约束：
  1. 用户 id 的频道权限覆盖必须用成员类型（type=1）：写成角色类型（type=0）时 Discord REST API 不报错，但整条覆盖会被服务端静默丢弃。创建 bot-ops 后实测 permission_overwrites 只剩 @everyone 一条；正确做法是用户 id 统一显式指定 type=1。
  2. 对 @everyone 关闭「查看频道」的私密频道存在自锁风险：若创建时未显式加入机器人自身的放行覆盖，机器人发出的 PATCH 与 DELETE 全部返回 403 Missing Access 发生自锁，连修改自身覆盖都无权限，只能由服务器 owner 在客户端删除或放行；正确做法是创建私密频道时一次性带上机器人的成员放行覆盖（实测创建路径返回 201 成功并完整保留三条覆盖）。
  3. 修改他人创建的论坛帖的 applied_tags 需要 MANAGE_THREADS（1 << 34）：早期误按 1 << 30（MANAGE_GUILD_EXPRESSIONS）计算权限，导致真实用户帖打标签稳定遭遇 403 Forbidden，只有机器人自己建的帖能改；正确做法是赋予机器人 MANAGE_THREADS（1 << 34 = 17179869184）权限，修好权限后实测 tags.applied 成功。
  4. 官方论坛模板与 Pins 端点不可用：频道 template 字段返回 403 code 20017，forum-guidelines 返回 404，PUT pins 返回 403 code 50013；论坛帖置顶唯一有效姿势是 PATCH /channels/{threadId} {"flags": 2}。
  5. Discord 列表渲染吸入错乱：以数字加点开头的文本行会被 Discord 客户端强制转换为有序列表并吞入后续文本；结构化追问必须以等宽三反引号代码块输出，确保格式稳定、不被 Markdown 破坏且便于用户复制。
  6. 补帖 60 秒冷却导致闭环中断：用户在 41 秒快速补料时触发 thread-cooldown 遭到静默丢弃；补帖路径必须移除时间冷却，由缺项签名判重与同帖 3 次上限共同防刷。
  7. 单条跟帖上下文导致状态不收敛：作者分轮补充的信息若未进入模型视野会导致反复追问；必须由 composeAuthorHistory 拼接作者全部发言。真实帖 thread 1565920004027719720 重放验证缺项成功清零、标签平滑流转为「AI已回复 + 需人工」并完成闭环。
  8. Discord 代码块等宽字体回退与全英文改造：置顶模板帖 42 行逐行 dump 码点确认无前导空白，【（U+3010）与】（U+3011）因客户端等宽字体无 CJK 字形退回比例字体渲染导致视觉多缩进；全面改用 ASCII 方括号 [ ] 与英文后等宽对齐恢复正常。
  9. 模板帖改标题迁移顺序约束：模板帖按 title 匹配，标题变更为英文相当于全新帖子；必须先在客户端人工删除旧中文模板帖，再运行 provision.mjs --apply 重建并置顶（新 id 1565937226922328084 / 1565937234308243536 / 1565937241677766656），否则会中英各三条并存。
  10. DEFAULT_STRUCTURE 与 structure.json 零漂移约束：单测深度断言两者逐字段零差异（实测 differences: 0），任一边漂移立即红灯报警。
  11. 英文追问正文关键词对齐：针对英文下字段名（"Where you get stuck"、"Expected vs actual"）与模板行标签（[Where I get stuck]、[Expected]/[Actual]）不逐字相同的问题，采用去冠词/人称的关键词包含对齐算法，避免追问退化为裸字段名；实测追问正文非 ASCII 字符为 0，英文提示词下极简帖与齐全帖收敛性保持一致。
