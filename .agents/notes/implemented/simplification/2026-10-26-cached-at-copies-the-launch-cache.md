# Agent Note: 两个 CachedAt 复制了启动缓存自己的记录

Status: implemented

## Problem

启动缓存的时间戳曾经有两个家。

第一个家在磁盘上：[LaunchCache.swift](../../../../ios/Sources/RemoteKit/LaunchCache.swift) 每写一份 body 就把时间写进同目录的 `meta.json`，字段是 `LaunchCacheMeta.Entry.savedAt`（:47），由 `meta()`（:235）现读，注释写明「The numbers the Settings tab shows」。第二个家是两个 store 内存里的副本：[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 的 `rosterCachedAt` 和 [BoardStore.swift](../../../../ios/Sources/RemoteKit/BoardStore.swift) 的 `snapshotCachedAt`。两份副本的注释都自称是给设置页读的，它们也确实是在 `hydrateRoster` / `hydrateFromCache` 里从 `envelope.savedAt` 抄过来的。

设置页并没有读它们。[SettingsView.swift](../../../../ios/App/SettingsView.swift) 在 `.task` 与两处 `.onChange` 里刷新 `meta`，读的是 `model.cacheMeta`；[AppModel.swift](../../../../ios/App/AppModel.swift) 的 `cacheMeta` 每次都从磁盘现读，注释给了这条口径的理由：「Read from the files every time rather than remembered: the cache directory is the record, and a copy in memory could only drift from it」。时间戳最终由 `scopeRow` 从 `meta.entry(scope)` 取出。

落地前的复算（`grep -rn --include=*.swift '<名字>' Remote`）：`rosterCachedAt` 全仓 8 命中——声明 1 ＋ 赋值 4 ＋ [LaunchCacheTests.swift](../../../../ios/Tests/RemoteKitTests/LaunchCacheTests.swift) 的断言 3；`snapshotCachedAt` 全仓 5 命中——声明 1 ＋ 赋值 4，连测试都没有读者。App / Widgets / ShareExtension / UITests / RemoteKitBench 全部 0 命中。

代价是两份必须跟着改的副本：8 个赋值点，加上两段继续向读者宣称一个并不存在的消费者的注释。而它们表达的事实已经被 `LaunchCache` 的记录拥有——这不是两个不同的事实，是同一个事实的第二次抄写。

## Decision

一件事只有一个家：缓存时间戳只活在磁盘上的 `LaunchCacheMeta`，内存里不留副本。

1. `SessionStore.rosterCachedAt` 删除，连同 `hydrateRoster` 里那处 `envelope.savedAt` 赋值，以及 `forgetCachedRoster`、`adoptRoster`、`session.list` delta 分支里的三处置 `nil`。
2. `BoardStore.snapshotCachedAt` 删除，连同 `hydrateFromCache` 里那处赋值，以及 `forgetCachedSnapshot`、快照采纳分支、delta 分支里的三处置 `nil`。
3. `LaunchCacheTests` 里三行对 `rosterCachedAt` 的断言删除；缓存分支本身仍由同文件的 `rosterIsCached` / `snapshotIsCached` 与 `meta().entry(...)` 断言覆盖。
4. `rosterIsCached` / `snapshotIsCached` 不动：它们有真实读者（`SettingsView` 的两处 `.onChange` 与一处判断），而且说的是另一件事——「屏幕上这份是磁盘画的」而不是「磁盘上那份何时写的」。

## Alternatives considered

- **保留两个属性，在注释里改成「留给将来的设置页读数」**：落选。`AppModel.cacheMeta` 的注释已经明确选了相反口径（磁盘是记录，内存副本只会漂移），留着等于给同一个事实保留第二个家，而且下一任维护者仍会去追一个不存在的消费者。
- **反过来改设置页去读 `store.rosterCachedAt`**：落选。那会把「文件何时写的」从磁盘记录挪到内存值上，读数从此和文件脱钩；而且 `AppModel.clearCache()` 之后 `cacheMeta` 变成 `.empty`、读数正确地说「没有缓存」，内存副本却只会是 `nil` 且语义含糊——同一个界面会出现两种口径。
- **只删 `snapshotCachedAt`，留下 `rosterCachedAt`**：落选。两者是同一机制的两份拷贝，留一半只是把同一个判断推迟到下一次。

## Consequences

- 验收事实（2026-10-26 实跑）：`git grep -n -E 'rosterCachedAt|snapshotCachedAt' -- Remote/` 计数为 0；不带 `git` 的 `grep -rn` 在整个 `Remote/` 下仍有命中，但只落在 `Remote/.build/` 的旧编译产物（`SessionStore.o`、`BoardStore.o`、`*.swiftmodule` 等二进制），源码树为 0。两个口径不同，写清楚免得下一个人复算时以为漏了。
- 设置页 Storage 段的内容不变：读数本来就来自 `AppModel.cacheMeta`，`scopeRow` 取的是 `meta.entry(scope)`，这条路径一行未改。本轮没有取真机截图（本任务未授权真机 lane），证据是读数路径未改加上结构校验与 `swift test`。
- 缓存的三个转折（hydrate / adopt / forget）仍被测试覆盖：`rosterIsCached` 与 `snapshotIsCached` 的取值断言、以及 `meta().entry(...)` 的读数断言都在，删掉的只是「存了一份同样的时间戳」这件事。
- 删 `public private(set)` 成员会从 `@Observable` 的观察面上移除一个字段。今天没有视图读它，因此没有刷新依赖会断——这一点由上面 0 命中的复算保证。
- 若将来设置页要区分「这次启动何时画的」与「文件何时写的」，需要重新引入一个派生属性；那时它应当从 `LaunchCacheMeta` 派生，而不是再存一份。这条写进记录，免得下次又抄一遍。
- 本记录里的行号会继续漂，位置以 `grep` 为准，不以本文件为准。
