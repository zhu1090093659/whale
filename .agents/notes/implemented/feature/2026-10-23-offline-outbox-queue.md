# Agent Note: 离线发送进队列，链路回来再按序发出

Status: implemented

## Problem

同一轮反馈暴露了两件事。第一，composer 没有任何图片粘贴通路：纯图片剪贴板下长按输入框，系统编辑菜单里根本不出现"粘贴"项；图文混排时点粘贴只落下文本，图片被静默丢掉，既不报错也不进附件条。第二，链路不 live 时发送能力整个消失——[SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 的 `canSend` 与 `isLocked` 第一项都是 `!link.isLive`，[SessionStore.swift](../../../../ios/Sources/RemoteKit/SessionStore.swift) 的 `send` 里也硬拒并报 not connected。

用户在这一轮把口径改成：离线也要能写，写了就排队，恢复连线后自动发出去。于是队列成了必须品，而不是"把草稿留在输入框里等重连"那种更小的做法。

## Decision

[Outbox.swift](../../../../ios/Sources/RemoteKit/Outbox.swift) 新增 `OutboxEntry` / `OutboxAttachment`；`send` 在链路不 live 时改为入队并返回 true，草稿与附件条随入队清空——它们已经是队列的东西，留在输入框里会在重连那一刻再发一次。

规则按用户定案写死，不做自适应：

1. **全队 FIFO，一次一条。** `pumpOutbox` 只允许队头在飞，且要等上一条的 `turnRunning` 落下才发下一条。
2. **失败即停，不重试不跳过。** 宿主拒绝一条就把 `failure` 写在条目上并落盘，屏幕上那行转红（复用既有 `isError` 通道），原因同时进 `composerError`。跳过等于静默丢掉操作者写的内容，自动重试则会把同一条重复发出去。
3. **落盘复用 `pending_card` 表**，新增 `kind="outbox"`，写走既有的 `enqueueCardWrite` 串行链。更新子句只动 payload、不动 `savedAt`，所以标失败不会把被堵住的那条挪到队尾；读取 `ORDER BY savedAt ASC, rowid ASC`，同一瞬间写入的两条靠 rowid 定序。
4. **`requestID` 在入队时铸造并落盘。** §10 的 `requestId` 是宿主的幂等键：帧发出后、删行前进程死掉，重启重发会被宿主去重；发送时才铸 id 就会把同一句话投递两次。
5. **待发行是投影，不是第二份数据。** 行是 `kind == .user` 且 `delivery != nil`；基线整体替换 transcript 后由 `repaintOutboxRows` 按队列重画（先删所有待发行，再按序补），所以基线既不会留下假的已发行，也不会让队列中的内容消失。
6. **回显只让待发行转正。** `applyUserMessage` 命中带 delivery 的同文本行就地清掉 delivery 并 return，不看 ledger 的判定——会话切换会重置 ledger，而"一句话一行"才是画待发行的理由。发出路径同样先找那行再补 turn，不新增行。

## Alternatives considered

- **失败就跳过，继续发后面。** 队列不堵，但会静默丢掉那条内容；用户否掉。
- **失败自动重试若干次。** 更省心，但同一条内容可能被投递两次，本地行与宿主的 accepted 对不上。
- **只放内存不落盘。** 实现更小，可"重连后自动发"这个承诺正好跨过 iOS 挂起与回收 App 的那段时间，内存态等于违背它。
- **新起一张 outbox 表。** 既有 `pending_card` 的两个转变（逐条写、解配对时全清）与队列完全一样，且已存在的库不必重建就能多一种 kind。
- **待发行只在面板显示计数。** 用户已经写了内容并按了发送，它应当像一条消息一样在转写里，只有数字会让人怀疑到底发没发。
- **按会话各排一队。** 本轮取保守解：全队严格 FIFO，队头属于未打开的会话时等那个会话，不跳过。代价写在下面。

## Consequences

- **队头可能堵在一个没打开的会话上。** 离线写给了 A 会话、重连时开着 B 会话，队列不会推进，直到打开 A。这是本轮接受的保守解，不是定案；要改成就地发或分会话排队，得先决定"宿主上另一个会话的 turn-end 事件本页收不到"这件事怎么处理。
- **失败态是持久的，出口只有一个人：操作者自己丢。** 重启后仍是停止态（重启不是重试），队列永不自行重试；失败行上的丢弃控制调 `discardOutboxEntry(id:)`，内存、盘上、转写三处一起删。**不提供「重试」入口**——重试与定下的失败语义正相反。
- **没有超时。** 宿主接受了 prompt 却永不发 `turn-end` 时，队列会停在那一条，与"等上一条 turn 结束"的规则一致。
- **`accepted: false` 仍按既有语义算已发**，队列没有对它做特殊处理，与 live 路径保持一致。
- 验证：`cd Remote && xcrun swift test --filter RemoteKitTests` 全绿（957 tests / 129 suites），七条用例对应入队不触网、重启恢复、按序各发一次、失败停队保留其后、回显转正无第二行、turn 中不发第二条、斜杠行不入队。
