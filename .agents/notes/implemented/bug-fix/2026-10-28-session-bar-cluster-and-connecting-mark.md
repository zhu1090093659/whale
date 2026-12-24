# Agent Note: 链接记号进同一枚胶囊，connecting 用旋转记号

Status: implemented

## Problem

2026-10-28 用户拿着会话页导航条的两张截图报了两件事：

1. 「会话界面的最右侧这个状态图标与它左侧两个按钮放到一个框去」——会话页的 trailing 簇当时是"一枚胶囊 + 一枚裸点"：页面自己的 item（topic thread 的 `+` 与 readout 菜单）用着 bar 的共享背景，chrome 注入的 `StatusDotControl` 却在 item 上写了 `.sharedBackgroundVisibility(.hidden)`，于是绿点落在胶囊之外、贴着条的右缘。
2. 「会话的connecting状态只使用这种旋转的图标」——`LinkPresentation` 把 `.connecting` 映射成 `.accent`，而紧凑记号对非 warning/danger 的一律画实心点，于是"还没有结论"的那个状态画成了一枚看起来像结论的蓝点。

两处都有旧测量撑腰：`RootView.swift` 里那条 hidden 的注释说共享胶囊把记号撑到 53pt、名册的过滤胶囊是 44pt；`SessionListView.swift` 那条说名册的 `+` 也 hidden，否则"一个簇两种视觉语言"。这两条在各自那一页成立，合起来却正好造出用户看到的那一幕。

## Decision

1. chrome 的 `StatusDotControl` 不再藏共享背景；名册 `+` 的那条 hidden 一并删掉（只删一处会把"胶囊一枚 + 裸点一枚"重新造出来）。结果：每页的 trailing 簇是一枚胶囊——会话页 [topic thread, readout 菜单, 链接记号]，名册 [+, 链接记号]，任务板 [New task, 链接记号]。
2. `DSStatusDot` 新增 `isConnecting`：记号在 `isSyncing || isConnecting` 时是 `ProgressView(.mini)`。两个参数而不是一个，因为两句话不同——`isSyncing` 是"已连上、正在重新对齐"（会在无障碍文本后追加 ", re-syncing"），`isConnecting` 是"还在拨号"，只说旋转本身、不附加后缀。
3. 名册那条"两个等大圆"的旧理由随之作废：胶囊成员由平台排版，不再有 53 与 44 两种尺寸并列。

## Evidence

真机 iPhone 17（`00008150-001C225C3EBB401C`），Debug 装机后 `--payload-url` 直达：

- 会话页：`whale://session/<id>` → 导航条右侧是一枚胶囊，内含 message-plus、省略号、绿点三件。
- 名册：`whale://` → 一枚胶囊，内含 `+` 与绿点。
- connecting：`--terminate-existing` 后第一帧抓到的是"胶囊内只有旋转记号"的渲染，即 `.connecting` 的那一档已经是旋转而不是蓝点（同一帧里 socket 还没 `hello`）。
- 未证明：connecting 档的持续性（拨号窗口只有几百毫秒，抓到的是一帧）；深色外观；UI 测试套件未跑（`RootBarUITests` 的同排断言只锁基线，不受胶囊宽度影响）。

## Alternatives considered

- **只删 chrome 那一条 hidden**：名册会变成"共享胶囊里一枚点 + 裸 `+`"，正好是 2026-10-21 那条测量描述的缺陷，所以成对删。
- **让页面自己画记号、chrome 让位**：需要把 `Chrome` 从页面 body 传进 toolbar 内容，而 toolbar 由导航条托管、读环境会 trap（2026-10-16 实测），为一个视觉分组引入这条跨层管道不划算。
- **connecting 复用 `isSyncing` 一个参数**：省一个字段，但会让无障碍文本在拨号时念出 "re-syncing"，把两件事说成一件。
