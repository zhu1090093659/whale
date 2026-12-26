# Agent Note: Android 从主界面返回同一会话时复用内存中的对话

Status: implemented

## Problem

Android 已有 Room 对话缓存，也能在离线或重启后用 `paintCachedTranscript` 画回旧行。但窄屏从消息页返回主界面会走 `closeSelectedSession()`，立刻把 `transcript` 清空；再进入同一会话时，`openSession` 先让状态回到 `HistoryStatus.LOADING`，随后才在挂起点从 Room 读整包 JSON、解析 `TranscriptItem`，最后无论缓存是否存在都显示一次刷新态。结果是一次同进程内的返回再进入也会看到完整空白加载；对话较大时，JSON 解码还会把这段空白拉长。磁盘缓存解决了“有没有”，没有解决“来回一次为什么还要等”。

## Decision

1. `TranscriptController` 保留最近 4 个会话的已解析 `CachedTranscript`（访问序 LRU）。`persistCacheLocked` 每次生成磁盘快照时同步更新这一层；关闭会话前先把节流缓冲里的流式增量落进当前状态并强制留一份快照，因此刚看到的最后几行不会因为立即返回而丢失。
2. `paintCachedTranscript` 先查内存快照，命中时不再调用 Room 的 `loadTranscript`，也不等待任何挂起点；未命中才退回原有磁盘读取。画回的行直接进入 `HistoryStatus.READY`。LRU 只缓存对话行，不跨进程，进程重启仍走 Room。
3. 打开会话时由 `paintCachedTranscript` 返回是否命中。命中后 `loadSnapshot` 以 `quiet` 模式发增量请求，不改 `aligning`、不显示全屏 Loading 或刷新胶囊；它仍使用缓存里的 `lastSeq` 发 `session.snapshot sinceSeq`，宿主的新增行和状态继续校正。没有缓存或显式重试仍沿用原来的可见加载态。

## Alternatives considered

- 只依赖现有 Room 缓存：落选。数据虽在，首次读盘与 JSON 解码仍是挂起调用，且重置状态已经先显示空白；这不满足“点回来立即是刚才那一屏”。
- 返回主界面时保留 `selectedSessionId` 和活动订阅：落选。主界面会继续把该会话当成“当前打开”，推送、未读、恢复链和宽屏行为都会改变；只为了不重画不值得改这些语义。
- 命中缓存后完全不请求宿主：落选。离开期间宿主可能已有新消息，当前机制能用 `sinceSeq` 很小地补齐；静默校正比假装数据仍然最新安全。
- 把内存缓存做成无限 Map：落选。长对话行包含大文本，LRU 上限 4 条即可覆盖用户实际来回切换，同时给内存一个明确上界。

## Consequences

- 同一进程内，从消息页返回主界面再点回最近访问的会话会立即显示已有对话，不再因 Room 读盘/解析或 Loading 重置出现空白；宿主刷新在后台完成，失败时仍由既有 banner 提示。
- 关闭会话会额外做一次缓存序列化/写入；流式节流缓冲会先落地，因此立即返回看到的是更接近最后状态的快照。
- 跨进程重启、超过最近 4 个会话或 Room 数据被清理时，继续使用原有磁盘缓存/网络基线路径。
- 回归测试 `reopeningRecentSessionPaintsMemoryImmediatelyAndRefreshesQuietly` 锁定：第二次进入不读 Room、立刻有旧行、`READY` 且不显示 `aligning`，并且下一次快照仍携带旧基线的 `sinceSeq`。
