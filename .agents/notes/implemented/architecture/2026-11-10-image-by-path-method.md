# Agent Note: 工具结果与占位符按路径取图：会话自算白名单与每次直取

Status: implemented

## Problem

会话里有三类图片，但 [protocol-v1 §10.2](../../../../docs/protocol-v1.md) 的 `session.attachment`（第 326–338 行）只覆盖了第一类——带 `attachmentId` 的上传附件。另外两类图片在持久 transcript 里从头到尾只有宿主磁盘上的绝对路径 `path`，没有 `attachmentId`：

1. **消息体里的 offload 图片占位符**：harness 把历史消息里的图片字节剥离出持久消息体时，只留下一段含 `<path>…</path>` 紧跟 `<type>image</type>` 的文本块（语法见 [OffloadedImage.swift](../../../../ios/Sources/RemoteKit/OffloadedImage.swift) 头注释第 10–16 行）。
2. **持久工具结果里的 `ImageRef.path`**：如 `read_image`、`browser_screenshot` 等工具返回的图片引用，桥在转录映射时已经把它画进 `ToolBlock.image`（结构见 [ToolCard.swift](../../../../ios/Sources/RemoteKit/ToolCard.swift) 第 132–146 行），载荷里同样只有 `path` 与尺寸/字节数元数据。

由于线上没有按路径取回字节的方法，手机端对这两类图片只能渲染成一行只读文件名芯片，用户看得到文件名与分辨率，却看不到像素。但反过来，如果直接开一个「客户端传路径、桥读文件」的接口，又会把桥变成任意宿主文件读取原语。因此需要在「让手机拿到这两类图片的真实像素」与「绝不放开任意宿主文件读取」之间定下一条精确的协议边界。

## Decision

在 [protocol-v1 §39](../../../../docs/protocol-v1.md) 追加能力名 `session.attachment.path.v1`（`hello.r.minor` 由 `21` 抬到 `22`，`proto` 仍为 `1`）与只读方法 `session.attachment.path`（常量 `METHOD_SESSION_ATTACHMENT_PATH`）：

- **按路径取图，请求与 `ImageRef` 对齐**：请求为 `{sessionId, path}`；成功响应为 `{image:{path, mediaType?, bytes?, width?, height?, name?}, data:"<base64，无 data: 前缀>"}`，字段名以 `ImageRef` 为准（用 `bytes`，不用 `byteSize`，与 [§10.2](../../../../docs/protocol-v1.md) 第 337 行及 [早期附件记录](../feature/2026-10-17-ios-composer-parity.md) 一致）。
- **能力名只由宿主公告、客户端不声明，方法对所有已配对连接开放**：与 [§18.5 `session.history.deep`](../../../../docs/protocol-v1.md) 同例，本方法不做桥侧门控，客户端在 `hello.cap` 中不声明该能力名（`hello` 逐字节不变），仅以宿主 `hello.r.capabilities` 是否含 `session.attachment.path.v1` 为唯一判据。
- **桥按会话自算白名单（规范的一部分）**：白名单输入**只有**该会话自己的持久 transcript，来源恰好两处——消息体里的 offload 占位符（`<path>…</path>` 紧跟 `<type>image</type>`）与持久工具结果里的 `ImageRef.path`。不接受客户端自选路径、不接受列目录、不跨会话、不读白名单之外的文件。
- **四步严格判定顺序**：`path` 必须与白名单某项逐字节相等（否则 `path-not-in-session`）→ `realpath()` 解析结果仍须逐字节等于该字符串（文件不在回 `not-found`，符号链接漂移拒绝并回 `path-not-in-session`）→ 必须是常规文件（非目录、非设备、非 fifo）→ 文件头魔数必须是 `png` / `jpeg` / `webp` / `gif` 之一，扩展名不作数（否则 `not-an-image`）。
- **每次直取、不加缓存，超限回 `frame-too-large`**：照 [§10.2](../../../../docs/protocol-v1.md) 第 334–335 行，桥不加缓存，编码后应答帧超 `MAX_FRAME_BYTES`（10 MiB）回 `frame-too-large`。

## Alternatives considered

- **让客户端复用消息体占位符卡片（只把 `ImageRef` 画成同一张静态卡片）**：不用改协议、也不用碰桥，只需在客户端把工具结果里的 `ImageRef` 接到现有的 `OffloadedImage` 芯片样式上。落选：这样只多一行字、看不到像素；用户点开截图工具或读图工具的结果是为了看画面本身，静态文件名卡片没有解决核心缺口。
- **接受客户端任意传宿主路径（只校验绝对路径与图片魔数，不算会话白名单）**：实现最省事，桥收到 `path` 直接读盘、验魔数后返回。落选：桥运行在宿主用户权限下，即便限制了文件头魔数，客户端仍可探测宿主任意路径是否存在（通过 `not-found` 与 `not-an-image` 的区分）、跨会话读取其他工作区的敏感截图，或利用符号链接与特殊文件（fifo / 设备文件）触发阻塞与越权读取。安全边界必须钉在「该会话 transcript 已经披露过的图片路径」上。
- **让客户端猜或合成 `attachmentId`，复用既有的 `session.attachment`**：省掉一个新方法名，由桥在内部把路径哈希成假 `attachmentId` 或由客户端按规则拼出 ID。落选：`session.attachment` 在 [§10.2](../../../../docs/protocol-v1.md) 第 330–338 行直通宿主的附件存储（认的是 harness 铸造的 `attachmentId` 与 `attachment-not-referenced` 错误码），而 offload 占位符与工具结果的 `ImageRef` 根本不在宿主附件表里；强行混用要么让客户端去猜不透明 ID，要么污染 `attachmentId` 的键空间并改写既有方法的错误语义。
- **在桥侧加内存或磁盘缓存**：同一张图被多次查看或重连翻页时少一次磁盘读取。落选：[§10.2](../../../../docs/protocol-v1.md) 第 334 行已经定下「桥不加缓存：每次直取」；按路径取回的工具产物（如截图输出路径）可能在同一会话内被后续命令覆盖更新或删除，桥侧缓存不仅占驻留内存，还会把磁盘上已经更新或已删除的旧图当成现状返回给手机。

## Consequences

- **有宿主绝对路径的图片能在手机上看到真像素**：消息体里的 offload 图片与工具结果里的 `ToolBlock.image` 共用同一条 `session.attachment.path` 通道（客户端工具卡缩略图与展开大图的呈现决策见 [工具卡表头缩略图与按路径取图状态机](../feature/2026-11-10-tool-card-image-thumbnail.md)），客户端只对以 `/` 开头的宿主绝对路径按需拉取，不放大 `session.snapshot` 首帧体积；形如 `browser-view:screenshot/...` 的插件命名空间引用因磁盘无对应文件，客户端不发请求并维持原芯片外观。
- **安全边界写进协议规范**：任何不在该会话持久 transcript 两处来源里的路径、任何 `realpath()` 发生漂移的符号链接、任何非常规文件或非四种图片魔数的文件都被当场拒绝，并有独立错误码（`path-not-in-session` / `not-found` / `not-an-image`）可供测试逐项断言。
- **兼容三档零破坏**：旧宿主不公告能力时新客户端一帧都不发、保持芯片外观；旧客户端面对新桥时线上逐字节不变。
