# Agent Note: 名册补齐分页漏掉的子代理 runs

Status: implemented

## Problem

DSH 0.4.0-alpha.1 与当前 dsh-remote-bridge 的名册仍返回完整的 `parentSessionId` / `origin`，子会话快照也可读，但 Whale 只从父会话首屏的 `subagent/catalog` 建立 Subagent runs。对实时宿主最近 20 场有子代理的父会话做只读扫描时，12 场的首屏漏掉了至少一条 catalog，共 51 条名册子会话没有进入 runs；其中一场的 22 条全部缺席。这些回答全部 `hasMore=true`，即分页裁掉旧 catalog 时客户端没有补偿。

同一宿主还公告 `session.deep-history.v1`，但运行中的旧桥产物仍调用 Alpha 已删除的 `session/page`，返回 `gateway/invocation-unavailable`。Whale 只把 `unknown-method` 判为不支持，因此没有使用已有的 `session.history` 回退。dsh-web 源码 `e1d4a9698` 已改用 `session/events`，但源码修复不能替代客户端对端点缺席的降级。

## Decision

- [SubagentThread.swift](../../../../ios/Sources/RemoteKit/SubagentThread.swift) 增加名册恢复：只收当前会话的直接子级，且必须同时满足 `parentID == selectedSessionID` 与 `origin == subagent`。打开新页、恢复 resident、名册 reset / delta 后都按 childID 幂等补齐，已有 call 锚点、标签、回复和展开状态不被重写。纯名册行没有 callId，先作为 unanchored run 出现。
- 名册状态有独立归属：名册可以双向对齐自己标记的 running / restored，也可接管已 restored 的非终态行；live catalog / reply 到达后由 live 接管，迟到的 idle 名册不得把 live running 降回 restored。历史 settle / failed 能收敛名册拥有的 running，而 settled / failed 终态不再被名册反向覆盖。
- 名册的 `updatedAt` 不冒充 `createdAt`，所以纯名册 run 不显示虚构的耗时；也不另发 `session.snapshot` 或历史请求。普通 fork 只有 parent 没有 subagent origin，明确不进入 runs。
- [SessionHistory.swift](../../../../ios/Sources/RemoteKit/SessionHistory.swift) 的历史页保留解码出的 threads，但页内孤立 relay 产生的 running 只代表切片局部，先归一为历史 restored。[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 即使该页没有普通转录行也合并 catalog，随即用当前名册重建运行态；旧历史因此真正补回 callID / label / createdAt，并随工具卡锚点消除重复的无锚点入口，而不会伪造当前 running。
- 同一文件将裸 `invocation-unavailable` 与 `gateway/invocation-unavailable` 纳入既有“不支持深历史”判定。SessionStore 按会话记住降级，用同一 before 游标改走 `session.history`；普通传输错误仍走失败提示，不清空首屏。

## Alternatives considered

- **继续只信 catalog，或为首屏缺项自动翻完旧历史。** 落选：自动翻页有既有上限，22 条全漏的会话只有一页最新转录，无法保证找回；还会为了建立一个列表额外读取整场历史。名册已经提供同一宿主权威父子关系，不需要这笔流量。
- **把所有有 parentSessionId 的行都当子代理。** 落选：协议同时用它表达 fork；会把 Topic threads 错混进 Subagent runs。
- **用 updatedAt 填 createdAt 以便显示耗时。** 落选：最近更新时间不是创建时间，会让时长成为假数据。
- **只修宿主 `session/page`，客户端不处理 invocation-unavailable。** 落选：宿主最新源码已经修好，但运行产物可能尚未重载；客户端已有 legacy 历史面，端点明确缺席时应当使用它。

## Consequences

名册恢复不新增 wire 请求，也不改变协议能力表。纯名册 run 的标题先退回 child id 尾段，待 catalog 到达后补标签与锚点；这是比整个 run 消失更小的展示降级。深历史的 legacy 回退仍受该接口既有窗口限制，因此更新并重载 dsh-web 插件以加载 `session/events` 仍是宿主侧的正修，客户端回退不是替代品。

验证：`xcrun swift test --filter SubagentThreadTests` 为 42 tests / 6 suites 全绿，覆盖名册去重、排除 fork、保留 catalog 元数据、打开父会话恢复首屏漏项、名册 running 停止、live / 终态优先级、旧历史锚点自愈与 relay-only 页的三种名册时序；`xcrun swift test --filter DeepHistory` 为 12 tests / 3 suites 全绿，覆盖 Alpha 端点撤回后按同游标走 legacy 并读完整历史。dsh-web 最新源码的 `wire.spec.ts`、`deep-history.spec.ts`、`subagent-address.spec.ts` 共 25 tests 全绿。修订后的完整 `xcrun swift test` 为 899 tests / 164 suites 全绿，`make structure` 与 `git diff --check` 通过。
