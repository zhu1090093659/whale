# Agent Note: 开源 Apache-2.0 与 whale 跨平台改名

Status: implemented

## Problem

仓库准备以 Apache License 2.0 开源并即将支持 Android，原标识存在三个问题：一是本地目录名 `iphone_remote_use_dsh` 绑定 iPhone，与跨平台定位不符；二是根 README 以中英逐句对照写了 197 行偏营销话术的介绍，只讲 iOS，缺少平台状态、目录结构、构建/测试、签名替换、许可证与路线图，且 `AGENTS.md`、`Makefile` 注释仍把已在 `79d9334` 退役的根测量包当作现存模块；三是 `.gitignore` 虽已忽略 `docs/evidence/`，但历史上有 128 个证据文件仍被 Git 跟踪，其中多个日志含配对 token、查询串 token、Bearer 串等高熵凭据（共 81 处），连同旧提交历史一旦推到公开仓即构成泄露。

## Decision

1. **名称与目录**：仓库对外名定为 `whale`（沿用既有产品品牌 Whale，App 名、bundle id 前缀 `dev.dsh.Whale`、`whale://` scheme、`RemoteKit` 模块名均不改）；iOS 工程目录 `Remote/` 用 `git mv` 改为 `ios/`，为将来平级的 `android/` 留出位置。本机仓库根目录迁移到 `/Users/zcl/code/whale`，同步更新 `~/Library/LaunchAgents/dev.whale.discord-bot.plist`、仓内 [plist 模板](../../../../discord/deploy/launchd/dev.whale.discord-bot.plist) 并重启该 launchd 服务；`~/.agents` 中引用旧路径的规则与日志清理脚本同步改指 `code/whale`。
2. **许可证与归属**：加入 Apache-2.0 官方正文 [LICENSE](../../../../LICENSE) 与 [NOTICE](../../../../NOTICE)（`Copyright 2026 zhu1090093659`，`zhu1090093659` 为按 GitHub 账号推定的版权署名，未经用户另行指定为法定主体名）。批量给源码文件加许可头暂不做。
3. **README 分语言双文件**：根 [README.md](../../../../README.md) 用英文（GitHub 开源社区主入口），[README.zh-CN.md](../../../../README.zh-CN.md) 用中文完整对应，顶部互链；结构统一为简介、平台状态、核心能力（区分协议层能力与 iOS 专属集成）、目录、宿主连接与配对、构建与测试（含外部开发者替换 bundle ID / App Group / team 的步骤及 `CODE_SIGNING_ALLOWED=NO` 无签名检查）、文档表、Android 路线图、贡献与许可。两份 README 列入 `make structure` 的必需文件与链接检查，`LICENSE`、`NOTICE` 列入必需文件。`docs/` 中文规格与 [ios/README.md](../../../../ios/README.md)（英文）保持原有语言约定。
4. **证据去跟踪与公开快照分支**：对 `docs/evidence/` 执行 `git rm -r --cached`（本地文件保留，继续受 `.gitignore` 保护），对本地留存的证据文件做令牌脱敏；被跟踪 Markdown 中指向 `docs/evidence/` 的 97 条链接改为反引号路径文本，避免公开仓出现 404。改 `Remote/` 相关的 483 条 Markdown 链接目标同步改指 `ios/`（只改目标实际存在的链接，不改历史正文叙述），并顺手修复 [discord/README.md](../../../../discord/README.md) 原有的 2 条 `../../.agents` 错路径。
5. **历史与首推隔离**：本地 `main` 不重写、不丢提交历史，另建轻量分支 `backup/pre-opensource` 指向整理前 HEAD `5070fa4`；同时用 `git commit-tree` 从 `main^{tree}` 生成一个无父提交的干净根提交放在本地分支 `public-main` 上。公开 GitHub 仓首推及后续同步只推 `public-main` 到远端 `main`（后续同步用 `git commit-tree main^{tree} -p public-main` 接快照链），严禁把本地 `main` 或 `--all` 推到公开仓。本次变更只做本地提交与本地分支准备，不创建 GitHub 远端、不推送。
6. **顺带可移植性修复**：[formal/run.sh](../../../../formal/run.sh) 的 `JAVA`、`TLA_JAR`、`PYTHON`、`STATES_ROOT` 改为环境变量可覆盖、默认值不变，使外部贡献者不必修改脚本即可跑形式化检查。

## Alternatives considered

- **仓库名用 `dsh-remote` 或 `dsh-whale`**：与 `dsh-web` 系列命名更一致，但宝宝明确选择了产品品牌名 `whale`。
- **只改根目录、保留 `Remote/`**：改动文件更少，但 `Remote/` 直接是 Swift 包根与 Xcode 工程目录，未来 Android 无法自然与之并列；改为 `ios/` 后目录语义直接表达平台边界。
- **根目录 + `Remote/→ios/` 同时把 `Server/` 改为 `server/`**：统一小写更整齐，但扩大无必要的引用改动面，宝宝未选择。
- **中英同页 README 或中文主 README**：减少一个文件，但 197 行逐句对照可读性差，且英文是 GitHub 国际开源社区通用门面；由宝宝选定英文主 + 中文副双文件，并作为根 README 的语言约定例外写入 `AGENTS.md`。
- **用 `git filter-repo` 重写全部本地历史保留 commit 记录**：可以保留提交说明并清洗证据，但需额外安装工具、重写所有 commit hash、改变本机既有提交引用与历史验收基线引用（`docs/`、`formal/REPORT.md`、notes 中大量按 hash 引用的基线）。宝宝选择了保留本地完整历史、公开首推用干净初始快照的方案。
- **只删当前证据文件但推完整 `main` 历史**：旧 commit 中仍含令牌与日志，推公开即泄露，明确否决。

## Consequences

- 公开 GitHub 仓从 `public-main` 的干净单根提交开始，不带本地历史 commit 记录与 `docs/evidence/`；本机 `main`、`backup/pre-opensource` 仍含历史证据与旧 token 字符串（仅本地保存，令牌可能已过期或已轮换，但不依赖这一点）。今后每次对外同步公开仓都必须更新 `public-main` 快照并只推该分支。
- 后续发布落地（2026-12-25）：公开远端已创建为 `https://github.com/zhu1090093659/whale`（public，默认分支 `main`），本地 remote 名为 `origin`；公开同步一律执行 `git push origin public-main:main`，`public-main` 在根提交 `5d2c184` 之上以 `git commit-tree main^{tree} -p public-main` 接快照链。
- 所有跟踪的 Markdown 文件链接现在都指向被 Git 跟踪的路径，不再出现指向本地未入库证据的链接；`make structure` 同时检查中英两份根 README。
- 根目录物理改名为 `/Users/zcl/code/whale` 后，依赖绝对路径的 launchd 机器人和 `~/.agents` 路径引用已同步；DSH 侧与旧 cwd 绑定的历史会话目录名（`--Users-zcl-code-iphone_remote_use_dsh--`）不会自动迁移，新路径下产生的会话使用新目录，属预期行为。
- 外部开发者用自有 Apple 账号签名时仍需按 README 替换 `dev.dsh.Whale*`、`group.dev.dsh.Whale` 与 `DEVELOPMENT_TEAM`；`project.yml` 保持官方分发配置不变。
- 根 README 如实标注 Android 为「即将支持 / 规划中」，没有 Android 源码或承诺发布时间；宿主侧桥接 `dsh-remote-bridge` 明确指向 `dsh-web` 仓库，避免开源用户误以为克隆本仓即可在宿主侧直接跑通桥接。