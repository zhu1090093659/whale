# Agent Note: 工具卡表头缩略图取代「图片块只归折叠区」

Status: implemented

## Problem

工具卡自 [工具行改称工具族名称，并默认折叠](2026-10-19-tool-rows-name-the-family-and-fold.md) 起默认全折叠（`expandedByHand ?? false`），又在 [代码行摊出内层调用的种类](2026-10-27-code-calls-carry-their-kind.md) 中把卡片内容块分成常驻的 `summaryBlocks`（仅 `.calls`）与折叠区的 `foldedBlocks`（其余所有块，含 [手机侧的逐工具卡片](2026-10-17-ios-tool-cards-and-transcript-cache.md) 引入的 `ToolBlock.image`；宿主注入消息行的同类折叠见 [注入上下文块折成一行](2026-10-20-context-blocks-as-folded-rows.md)）。

在这套「图片块只归折叠区」的旧规则下，一张 `read_image` 或截图工具卡在折叠态只有一行文字表头；即便展开，看到的也只是一枚写着文件名与分辨率的静态芯片。而用户把手机当作「瞥一眼就知道宿主在干什么」的窗口：折叠行正是「瞥一眼」的那一眼，如果只有点开才出像素，等于每次看截图都要手动点一下。随着 [protocol-v1 §39](../../../../docs/protocol-v1.md)（架构取舍见 [工具结果与占位符按路径取图](../architecture/2026-11-10-image-by-path-method.md)）补齐了 `session.attachment.path`，客户端需要把图片从「折叠区里的静态芯片」升级为「折叠表头即可瞥见的缩略图 + 展开原比例大图」。

## Decision

本记录**部分取代** [工具行改称工具族名称，并默认折叠](2026-10-19-tool-rows-name-the-family-and-fold.md) 与 [代码行摊出内层调用的种类](2026-10-27-code-calls-carry-their-kind.md) 中「除 `.calls` 外其余 `ToolBlock` 一律只在折叠区出现」的决定（客户端已在 `098456ec` 落地，落点为 [ToolCardView.swift](../../../../ios/App/ToolCardView.swift)、[ToolImage.swift](../../../../ios/Sources/RemoteKit/ToolImage.swift) 与 [SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift)）：

- **折叠表头缩略图 + 展开原比例大图**：
  - 折叠行表头右侧（首张图片，状态非 `.chip` 时）画一张 **40pt 见方**缩略图（`toolImageSide = DS.Space.xxl + DS.Space.s`，`DS.Radius.chip` 连续圆角，`scaledToFill` 裁切，后台按屏幕 `displayScale` 预生成缩略图）；有缩略图时表头 `HStack` 垂直对齐由 `.firstTextBaseline` 切为 `.center`。
  - 展开后在折叠区原处保留原路径芯片（`imageChip`），并在其下方画 `scaledToFit`、`maxWidth: .infinity` 的原比例大图（`ToolImageLarge`）。
- **六种状态（五种可见呈现 + 一种静默降级），互不相同且不落空白**（`ToolImagePresentation`）：
  1. **未取 / 排队（`.waiting`）**：表头 40pt 灰底图框（`DSColor.surface2` + `DSGlyph(.mediaImage)`）；展开区画图标加 `Not loaded yet`。
  2. **取图中（`.loading`）**：表头 40pt 框内转圈（`ProgressView().controlSize(.mini)`）；展开区画转圈加 `Loading`。
  3. **失败（`.failed(code)`）**：表头 40pt 框内画警告色 `.mediaImageXmark`；表头下方**常驻**（无论折叠或展开）一行警告色图标 + 原因短句 + 右侧刷新图标（可点重试，调用 `retryToolImage`）。
  4. **超帧（`.tooLarge`，对应 `frame-too-large`）**：表头 40pt 框内画警告色 `.scaleFrameEnlarge`；表头下方常驻短句 `Larger than the 10 MB single-frame limit, so it isn't sent`，禁用点击、**不重试**。
  5. **已取（`.image(Data)`）**：表头 40pt `scaledToFill` 缩略图，展开区 `scaledToFit` 原比例大图。
  6. **降级（`.chip`）**：宿主未公告 `session.attachment.path.v1`、或回 `unknown-method`、或链路未连、或路径非宿主绝对路径时，表头不画方框、表头下不画句子、展开区只画今天的路径芯片，**零帧零句子**。
- **取图前置门控**：
  - 必须同时满足两条：宿主 `hello.r.capabilities` 公告了 `session.attachment.path.v1`，且当前链路 `isLive`（`SessionStore.servesToolImages`）。客户端不在 `hello.cap` 里声明该名字。
  - 收到 `unknown-method` 视为旧宿主事实（`ToolImageOutcome.unsupported` → `hostRefusedMethod = true`），清空排队队列，**本次连接内不再发帧**，所有卡片退回芯片；新 socket 连上时重置。
  - **只对以 `/` 开头的宿主绝对路径发起**（`ToolImageBook.isRequestable`）：形如 `browser-view:screenshot/…` 的插件命名空间引用不对应宿主磁盘文件，客户端直接判为 `.chip`、一帧不发。
- **有界队列与缓存**（`ToolImageBook` / `ToolImageCache`）：
  - 最多 **2 个在途**（`maxConcurrent = 2`）、FIFO 排队；卡片进入视图（`.task(id: ToolImageAsk)`）即入队，无需等待点击展开。
  - 同一 `path` 在单次会话内只取一次（命中缓存只 `touch` LRU 顺序，已在途或已失败不重复自动入队，仅手工点失败句才 `retry`）。
  - 内存 LRU 缓存上限 **24 MiB 且 32 条**（`defaultByteLimit = 24 * 1024 * 1024`、`defaultCountLimit = 32`），超出时按最久未用淘汰，但最新插入的单条永不因自身超限被当场丢弃。
  - 切换会话或关闭会话时调用 `reset()` 清空队列与缓存，并递增 `generation` 丢弃在途旧会话回包。

## Alternatives considered

- **维持「图片块只归折叠区」，展开才拉取并显示图片**：保住所有折叠工具行完全一致的单行高度。落选：折叠行是「瞥一眼」的那一眼，而本次改动的动机正是把手机当作看得见宿主在干什么的窗口；只有展开才出像素等于每次看截图都要点一下。
- **把失败与超帧句子放在折叠区内部（展开才看见为什么没图）**：表头只留一枚 40pt 警示方块。落选：一个 40pt 方块本身说不清是「文件已删」「不在白名单」还是「超过 10 MB 单帧上限」；把句子放在表头下常驻，折叠态一眼就能读到原因并直接点重试。
- **对 `browser-view:screenshot/…` 等非绝对路径照常发请求，靠桥回 `invalid-args` 显示失败句**：实现少一行前缀判断。落选：`local1` 实测 80 个会话里此类插件命名空间占位符大量存在且磁盘上根本没有对应文件，发出去只会制造注定失败的请求与满屏报错句；保持静默芯片才是诚实表现。
- **不设并发上限，卡片出现时全部并发请求**：桥每次直取磁盘且整帧上限 10 MiB，一屏多张截图同时拉取会瞬间挤占同一条 WebSocket 的下行带宽并阻塞实时流 delta；限制 2 个在途 + FIFO 排队让流式响应与缩略图加载互不饿死。

## Consequences

- **放弃了折叠工具行的统一行高**：带可取图路径的工具卡在折叠态表头右侧有 40pt 缩略图，行高高于普通纯文字工具行；失败或超帧时表头下还会多常驻一行说明句。
- **旧宿主与非文件路径零退化**：不公告能力的旧宿主、未连链路、或 `browser-view:` 命名空间路径下，`ToolImagePresentation` 恒为 `.chip`，界面像素与线上帧与改动前逐字一致。
- **单测全覆盖状态机**：[ToolImageTests.swift](../../../../ios/Tests/RemoteKitTests/ToolImageTests.swift) 覆盖六种呈现态、2 并发 FIFO 队列、去重与重试、24 MiB / 32 条 LRU 淘汰、`unknown-method` 熔断、换会话 `generation` 隔离以及非 `/` 路径门控。
