# Agent Note: 名册与任务板留在手机上，并给 app 一个 Settings 页

Status: implemented

## Problem

协议 v1 只有两个全量体：`session.list` 与 `board.snapshot`。它们在每次冷启动都要整份付一次——真机记录里 850 行的名册一次 1530–2613ms（2026-10-16 证据（`docs/evidence/2026-10-16-suspend-resume.log`）），任务板是同一量级——而且回答跟上次完全一样时，手机仍要把整份数组重新赋给屏幕。协议没有增量，这一点不是这次变更能改的。

第二个缺口是存储本身没有落脚点：链接读数在状态面板里，连接、日志、版本也都在那里，但"缓存占了多少、什么时候存的、能不能清"没有任何地方回答。

## Decision

- **缓存形状**：`Application Support/Whale/cache/` 下两个 Codable JSON 体加一份记录：`roster.json`、`board.json`、`meta.json`。每个体的封套是 `{version, savedAt, payload}`；`payload` 保持 `JSONValue` 原样，也就是 host 发来的那段字节，回读时走与实时回答**同一个 parser**。这样缓存不可能与线路形状漂移——漂移了就没有东西能发现它。写是同目录 `.tmp` 再 rename：唯一关心这次写的时刻，正是 app 可能被杀掉的时刻。
- **读失败即没有缓存**：文件缺失、被截断、版本不是本 build 的、目录被沙箱拒绝，一律返回"没有"，不上报、不影响启动；版本不对的文件顺手删掉（它永远不可能再可读，留着只会让记录继续声称一次不存在的同步）。app 的行为与缓存存在之前逐字一致。
- **缓存优先，但不冒充实时**：`AppModel.start()` 在 dial 之前 hydrate 两个体；`SessionStore.rosterIsCached` / `BoardStore.snapshotIsCached` 精确表示"屏幕上这份来自磁盘，且此后没有实时回答把它换掉"。名册的渲染门禁改由 `link.isLive || store.rosterIsCached` 承担（两行，见 `SessionListView`）；链接状态本身不动，导航栏的标记继续如实说链接。"屏幕上的是存档"这句话只出现在 Settings 的存储段，不往列表上加横幅。
- **行级合并（`RowMerge`）**：按 id 合。内容没变的行走缓存里的那个值原样保留，只有真变了才替换；一次回答与缓存完全一致时连数组赋值都跳过。线路仍然是权威：新全量里没有的行离开屏幕（磁盘上的副本留到下一次全量为止）。
- **板的单调 revision 规则不变，且优先于缓存**：缓存 rev 9、实时回答 rev 8 时留缓存——比缓存更早的规则不能因为缓存存在而失效。只有被 adopt 的那份体才写盘，否则缓存会被写回一个更旧的账本。
- **每次成功刷新后写盘并更新 `meta.json`**：每个 scope 的行数/卡片数、文件字节、写入时刻。Settings 的字节数从文件本身量，不信记录；记录里没有一个现存文件时那条目不上报——那会是这个屏幕上唯一一句不真实的话。
- **换 host 清缓存**：那两个体属于上一个 host，在另一个 host 名下画出来是对一个从未说过这话的 host 的断言。判据是 host 而不是文本——`LaunchCache.namesSameHost` 比 scheme/host/port（主机名不分大小写，写出的默认端口等于没写）；同一个 host 不清缓存、也不重建 store，只让现有 client 重连（`AppModel.applyOrigin`）。见下面 2026-10-18 的收窄。
- **开关只管读**："Load from cache on launch" 只决定启动时读不读；关掉它不会偷偷停掉写盘，删除只由 Clear cache 负责。
- **Settings 两段**：Storage（每个 scope 行数/大小/最后同步、Clear cache 带确认、开关）与 connection 入口（Connection & diagnostics、DEBUG 的日志、版本）。状态面板保持原样。

**诚实边界**：这套东西省掉的是**重复下载与重复渲染**，不是带宽——请求仍然是一个全量列表。字节级 delta 需要 host 与协议扩展（未来 §15），这次没有做；Settings 的存储段里也写了这一句，免得上面的字节数被读成省下来的流量。

**2026-10-18 取代其中一句**：上面那句"请求仍然是一个全量列表"在 §15 落地后不再成立——客户端现在声明 `delta.v1` 并在请求里带 `since`，宿主的回答可能是增量（见 [手机开始吃线路上的增量回答](2026-10-18-ios-wire-delta-answers.md)）。其余决定不变：缓存体仍是整份、逐字节来自宿主，行的合并与 revision 规则照旧。

**2026-10-18 收窄其中一句**：上面"清缓存"的判据从"字段里的文本变了"收窄为"名字指向另一个 host"。触发它的是一次真机记录（同一 origin 删掉缓存（`docs/evidence/2026-10-18-same-origin-wipes-the-cache.log`））：20:47:08 那次启动把 651 行名册与 317 张卡从磁盘画好了（`CACHE roster painted from disk`、`CACHE board painted from disk`），29 秒后一次与当前**完全相同**的 Apply and reconnect 走进重建分支——`launchCache?.clear()` 删掉两个体、`makeStores` 换掉两个 store（`LINK state=closed` 后重新 dial），屏幕上那份名册随 store 一起消失；20:52 的启动因此连一行 `painted from disk` 都没有，只剩一次全新的 `roster cache saved`。这次点击恰好是"链接不通"时唯一会去点的按钮，也是那份离线副本最值钱的时刻。现在同一个 host 只换 socket（`store.reconnect()`），名册、任务板、磁盘副本都留着；换 host 的行为一字未改。两个方向的代价都写成了单测（`LaunchCacheOriginTests`）：把同一个 host 读成两个会白丢一份副本，把另一个 host 读成同一个会把它的行留在屏幕上，所以读不懂的名字一律算"另一个 host"。

验证（2026-10-18，模拟器 `Wordbook Demo`，名册体就是真机上那份副本）：离线启动时名册照常画出 654 行，链接标记仍说自己没连上（截图（`docs/evidence/2026-10-18/ui-2026-10-18-cached-roster-offline.png`））；点一次与当前同名的 Apply and reconnect 之后，那份体仍在盘上、仍被当作存档画着，`savedAt` 停在点击之前的 20:56:12，且链接自始至终没连上（截图（`docs/evidence/2026-10-18/ui-2026-10-18-cache-after-same-origin-apply.png`））；改动前的实现会在这一步删掉两个体并换掉两个 store，同一次读数会变成 `Nothing cached yet`，那句存档提示也会消失。真机重装同一份构建后，启动日志为 `CACHE roster painted from disk: 654 row(s)`。

## Alternatives considered

- **同 origin 也重建 client**（这次改动前的实现）。语义上说得通——"重连就是一条新连接"——但代价是清缓存加清屏，而它唯一的触发场景正是链接不通、操作者最需要屏幕上有存档的时刻。落选。
- **复用对话缓存的 SQLite 路线**（`TranscriptCache`，系统 libsqlite3）。对话缓存是一张表、按会话增量写；这两个体是整份替换、按 id 合并，JSON 文件更小，也不必为此加一次 schema 迁移。落选。
- **给 `RemoteSession` / `BoardTask` 直接加 `Codable`，缓存自己的模型**。那会造出第二份形状，与线路不一致时没有任何东西能发现；而且模型字段一改，旧缓存就变成一次静默的错读。落选。
- **不合并，整份替换**。行没变也换值，"不再重渲染"这个收益就只剩一半。落选。
- **按 origin 分子目录缓存**。更严谨，但多一层目录与一次迁移；这次选择在 origin 变更时清掉。若将来要同时养多个 host，这条会被重新提起。
