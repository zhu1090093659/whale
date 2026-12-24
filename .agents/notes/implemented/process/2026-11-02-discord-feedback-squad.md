# Agent Note: Discord 反馈小队与看板定时批量归集

Status: implemented

## Problem

随着 Discord 社区反馈渠道的开通（见 [discord/README.md](../../../../discord/README.md) 与 [discord/bot/README.md](../../../../discord/bot/README.md)），用户在论坛频道持续提交 bug-reports、feature-requests 与 help 帖子。单纯依赖机器人单帖被动回复存在以下痛点：
- 反馈散落在各论坛帖中，缺乏统一的应用级归集、去重和宏观归类，维护者难以把握版本迭代的整体反馈画像。
- 缺乏定时的自动化批处理机制，无法对比跨天遗留问题（「昨天就有、今天还在」）的演进状态。
- 若由人工逐帖汇总并在看板建卡，操作繁琐且易遗漏；若直接自动化端到端执行，又面临无人工把关导致的不可控配额消耗与变更风险。
- 未来多个应用接入时，需要一套能够横向扩展且配置隔离的统一归集架构。

## Decision

- **小队架构与单一服务器映射**：建立「Discord 反馈小队」（id `31aeb443-a5ff-43e4-80b2-bd080c08337b`，工作区 `9cdb5fb0-5b37-4215-b927-6407c766a0b2`，即本仓）。确立「一个 Discord 服务器 = 一名成员 = 一个应用」的划分原则，当前唯一成员为 Whale DSH（成员 id `fdea7942-5d87-4b5c-8494-de45e41797a3`，权限 `danger-full-access`，模型 `magpie/ollama-cloud/deepseek-v4.1-flash:1017`，effort `max`，未绑 preset，角色全在 member brief 里）。上下文按服务器彻底隔离，避免跨应用混淆。
- **角色下沉 Member Brief 而非预设**：成员的 agent preset 留空，全部角色定义、所属 guild、频道 id 清单、规则与禁令均写入 member brief。brief 在会话拉起时直接作为 system prompt 生效，无需变动环境配置即可支持新应用扩展。
- **定时点名器驱动小队成员自跑**：看板定时任务卡（id `67770e38-420d-4705-8208-d2d6cc3f9988`，标题「Discord 反馈定时点名（每天 19:00 拉起小队成员）」，cron `0 19 * * *`，时区 `Asia/Shanghai`；旧卡 `00255883-678e-4824-b54e-51eb3245ddc8` 已归档停用，原因：标题与描述在首次执行后冻结，改时间只能重建）退化为纯点名器，自身不访问 Discord、不写文件、不建卡、不跑成员建出来的卡。其 prompt 只有一个职责：按内置「服务器清单」表格对每个成员调用 `squads_run_member`（传入 `squadId` + `memberId` + 模板化的 `firstMessage`，带当天日期与本轮要求），检查返回值是否为 `running`，失败最多重试一次并如实记录，然后汇报 run id 与 session id。
- **小队成员独立整轮归集与 0 条不落盘**：真正干活的是成员，被拉起后在小队工作区（本仓）下独立完成整轮——收集三个 FEEDBACK 论坛频道（bug-reports `1565903265185398895` / feature-requests `1565903267010052236` / help `1565903268981243924`）的新反馈与未答帖、逐条英文回复并 PATCH `applied_tags` 校正标签、按七大功能组归并、编写 `discord/feedback/whale-dsh/YYYY-MM-DD.md` 摘要并提交该文件、按功能组在看板创建主卡与子卡（parentId 指向主卡，只落 todo 列不执行）。成员 brief 另明确规定本轮没有任何待处理反馈时不写摘要、不建卡、不提交，只汇报 0 条并说明扫描范围。成员会话的工作目录即小队工作区（本仓），摘要与提交自然落在本仓。
- **主卡与子卡批量任务模型**：归集任务不在看板上散落单条平铺卡片，而是按功能组创建主卡、组内单项创建子卡（parentId 关联主卡）。运行主卡即可并发调度执行整棵子任务树，兼顾聚合视图与原子追踪。
- **建卡不自动执行的人工安全门禁**：成员生成的全部主卡与子卡均仅落入 todo 列，严禁自动调用 task_board_run。批量执行的时机与范围完全由维护者人工审查后确认启动。
- **摘要入 Git 作为显式比对基线**：有反馈产出时，每日生成的归档报告落盘于 [discord/feedback/README.md](../../../../discord/feedback/README.md) 规定的目录结构（如 `discord/feedback/whale-dsh/YYYY-MM-DD.md`）并提交版本控制，为后续轮次提供确定性的「昨天已有」比对基线。
- **语言纪律**：面向 Discord 用户的文字（频道、标签、模板、回复）统一使用英文；仓库内部文档、归集摘要与决策记录统一使用中文。

## Alternatives considered

- **被取代的旧形态：定时卡自己收集、回帖并建卡**：最初曾落地过由定时卡自己在单个会话内拉取论坛数据、回帖打标、建卡并落盘的形态。该形态导致业务处理规则与频道清单在定时卡 prompt 与成员 member brief 两处重复维护；同时与「成员自己定时收集所属应用反馈」的设计初衷不一致。重构为「定时点名器 + 成员自跑」后规则只有一个家（member brief），虽增加一层调度会话与一次额外拉起开销，但多会话开销完全可接受，且职责解耦清晰。
- **给小队新建专用 agent preset bundle**：要改 desktop profile 并重启 DSH，而预设只承载工具组合，服务器差异仍得写进 brief，成本高收益低，因此成员 preset 留空、角色写进 brief。
- **让成员收集完直接 task_board_run 主卡自动批量执行**：无人复核就并发开跑，烧配额且不可控，因此只建卡不跑。
- **每个应用再写一套独立脚本**：与 discord/bot/ 已有能力重复，维护成本翻倍，因此复用同一套 REST 调用口径，只靠 brief 与 prompt 区分服务器。
