# Agent Note: 后台任务完成通知画成一条任务行，不再把协议句子当正文

Status: implemented

## Problem

宝宝在会话页贴了一张截图：一张卡上是 `>_ Tool` 胶囊，下面七行英文，内容是

```
background job bash-f414edfca94c4d35 (bash: grep -rll -i 'CLOUDFLARE_API_TOKEN' ~/.zshrc … | head -40) finished [status: completed, exit code: 0]. Read its output with job_output.
```

这一型在 App 里没有任何呈现器。它来自 `@deepseek-ai/dsh-tool-jobs`：后台任务结束时，宿主给拥有它的 agent 发一条**会话内消息**，
文本由 `fitCompletionNotice` 生成，`source` 是 `{"kind":"tool-jobs","form":"notice"}`（字节预算不够时换成
`background job <id>\n[notice truncated]\nDone; job_output.`）。桥按 [protocol-v1](../../../../docs/protocol-v1.md) §13.2 机械派生
`actor.kind = system`、`sourceKind` 逐字透传；[工具结果不是"你"](../bug-fix/2026-10-18-a-tool-result-is-not-the-operator.md) 把
`tool-jobs` 归到 `Author.tool`，于是这行戴上 "Tool" 胶囊——归属对了，正文没有。

正文落到 [SessionDetailView](../../../../ios/App/SessionDetailView.swift) 的最后那一档 `prose`：一句写给模型看的协议英文，
被排成十七点的正文段落，一条命令被当成普通句子重新折行，占掉整屏。这与这一页已经立过的两条规矩直接冲突——
"宿主自己的话折成一行，不是一面提醒墙"（注入上下文的处理），"没有一行打印 harness 的信封"（工具卡的处理）。

## Decision

### 1. `JobNotice`：把句子读成四个事实

新增 [JobNotice.swift](../../../../ios/Sources/RemoteKit/JobNotice.swift)。`JobNotice.parse` 从两端向里读，而不是用一个模式匹配：
id 到第一个空格为止，状态是句末最后一个 `[status: …]`，两者之间那对括号里是 `<kind>: <label>`。
这样一条命令里出现 `)`、`[`、引号或句子自己的词，都不会把读法挪位（有单测守着这一条）。`Read its output with job_output.`
与截短版的 `Done; job_output.` 是句子的锚点，不认识就返回 nil。

`status` 是 `JobStatus?`：截短版只说了"结束了"，没说怎么结束，空着比编一个"unknown"诚实。

### 2. 分类只做一次，baseline 与 live 同一条规则

`TranscriptItem` 多一个 `jobNotice`，由 `JobNotice.matching(sourceKind:text:)` 填：两个条件都要——句子是宿主的语法，**且**这一行的
`source.kind` 是 `tool-jobs`。人自己在输入框里打出同一句仍是散文。快照（`Transcript.render`）与实时增量
（`appendUserMessage`）各调这一个函数，所以同一条通知刷新前后是同一行。

### 3. `JobNoticeRow`：一条任务行

- 首行：终端字形 + "Background job" +（右侧）相对时间，与这一页每条有类型的行同一个开头。
- 正文：`notice.subject`——宿主自己的 label（shell 任务就是那条命令），等宽 `l3`、可选中、保留自己的换行；截短版没有 label，就印 job id 本身。
- 状态：`DSMetaLine` 里一枚 `DSStatusDot` + 宿主的状态词，后面跟 detail（`exit code: 0`）。这是任务列表 sheet 的 `JobRow` 同一个画法，
  颜色取自新提出的 `JobStatus.statusRole` 一处定义，两页不会对"哪种结束算失败"各说一套。
- 不画 `kind`、不画 `id`（有 label 时）、不加按钮：手机读不到单个任务的输出，多一个门就是多一个开不了的门。

### 4. 缓存升到 v4

新增字段进了行缓存，旧文件里的行没有它就会一直是散文卡。[工具结果不是"你"](../bug-fix/2026-10-18-a-tool-result-is-not-the-operator.md)
的先例是换文件名重投影而不是写迁移，这次照办：`transcripts-v4.sqlite`。

## Alternatives considered

- **B：折成一行宿主提示**（一行 "Background job · completed"，展开才看原句）。信息一点不丢，但要看"是哪条命令"得多点一次，
  而这正是这一行唯一有用的问题。宝宝选了 A。
- **C：保留正文卡，只把命令改成等宽**。改动最小，但一句协议英文仍然占一张卡，长度不受控，且 "Read its output with job_output."
  这句是对模型说的，留在会话里没有读者。
- **把状态画成 `DSBadge` 胶囊**。任务列表的同一件事用点加词，两处不一致；而且一张通知卡上再放一枚胶囊，比它报告的事实更响。
- **折进发起它的那张 bash 卡**（把通知当那张卡的补记）。宿主的 jobs 注册表里确实带 `toolCall`，但桥上没有这个字段，
  手机只能从工具结果文本里反解 job id——那是猜，猜错就把一条通知挂到别人的卡上。
- **在视图里比较文本**（`text.hasPrefix("background job")`）。那样作者、正文与分类三处各读一次同一句话，
  上一次"把消息画成命令"的缺陷就是这么长出来的。

## Consequences

- 这一型之后，会话页对"宿主自己说的话"有三种画法：注入上下文折成一行、子代理落定走任务行、后台任务走任务行；散文卡只剩真人、模型与未识别的宿主投递。
- `JobStatus` 现在带 `Codable`（按宿主自己的词写盘），并在 App 侧有了一处 `statusRole`；`JobRow` 与 `JobNoticeRow` 共用它。
- 证据：`make check` 通过（1405 例测试，含新增 9 例；结构校验 186 条记录；对齐守卫）。App 目标在真实 checkout 上
  `xcodebuild -sdk iphoneos` 构建并签名通过，装到 iPhone 17（`00008150-001C225C3EBB401C`）后打开本会话截图：
  `docs/evidence/2026-10-30-job-notice-row.png`。画面里那条
  `>_ Background job / echo notice-probe-2 / ● completed  exit code: 0` 就是这一型的新形态，上下文里相邻的仍是工具卡。
- **未证明**：深色外观、大号动态字体下这一行的排版，以及截短版（`[notice truncated]`）的渲染——三者都需要再造一次对应状态
  才能截图，本轮没有取。渲染只证明了一条完整通知在浅色默认字号下的样子。
