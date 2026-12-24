# Agent Note: 手机开始吃线路上的增量回答（§15 delta.v1）

Status: implemented

## Problem

§15 落地之前，这个 app 的两条全量读（`session.list`、`board.snapshot`）每次刷新都把整份身体重新下载一遍。上一轮的[磁盘缓存](2026-10-18-ios-launch-cache-and-settings-tab.md)把"重复渲染"和冷启动的等待解决了，但字节没有省下——名册改一行，问一次仍是 850 行。协议现在改了：桥按连接记住它上一次发出去的那一份，客户端声明 `delta.v1` 并在请求里带上 `since`，回答变成 `reset` / `delta` 两形状之一（`docs/protocol-v1.md` §15）。

随之而来的不是"解析一个新字段"，而是三条以前不存在的状态责任：`since` 从哪来、增量能否落在眼前的这份基底上、以及增量之后缓存里那份"整份体"还写不写得出来。

## Decision

- **token 跟缓存一起存，存在 `meta.json` 的条目里**（`LaunchCacheMeta.Entry.token`）。不放进封套：封套描述的是那两段字节，而 token 描述的是"这份字节相对于宿主的位置"，两者生命周期相同但含义不同；Settings 那段读的也正是这份记录。空串就是"没有基底"，照存不误——宿主收回基底（超出容量、策略性 reset）时，唯一能把话说清楚的方式就是用空串盖掉旧 token。
- **每次请求都从记录里重新读 token，不在内存里另存一份**。清除缓存与切换 origin 都只走 `launchCache.clear()`，内存副本是唯一可能活过那次清除的东西；"清掉缓存就没有 since"因此是构造上成立的，而不是靠调用方记得同步。代价是每次读名册多一次 `meta.json` 解码。
- **增量走 `RowMerge.applyDelta`，与全量合并在同一个类型里**：changed 的 id 原地替换（回答不带顺序，所以不从它发明顺序），removed 的 id 离开，没提到的行保持原值。`unknown`（回答点名而手上没有的 id）不是错误，是一个判断依据：调用方据此决定"这是新行"还是"这不是我的基底"。
- **无法落地的增量回退一次整份，而不是半份**。名册侧的条件是 `unknown` 非空；板侧多一条更硬的规则——delta 的 revision 低于手上那份就直接丢弃（宿主只是落后，没有可修的东西），等于或高于才应用。整份重问只做一次：第二次仍然对不上就保留原样并把错误说出来（`errorMessage`），不展示一份半新半旧的名册。
- **缓存里那两段字节仍然是"整份"**，即使这次回答是增量。增量没有提到的行从上一份整份体里原样带过来（`WireRows`：id → 宿主原始 JSON），绝不从 `RemoteSession` / `BoardTask` 重新编码——那些字段只是这个客户端读得懂的部分，重新编码等于悄悄丢字段。名册写回 `{"sessions":[...]}`；板把新的 tasks 与 revision 拼回宿主那份 snapshot 对象（`BoardStore.cachedSnapshotBody`），权限上限、卡片默认值、调度器这些不在增量里的部署字段因此不会被吃掉。
- **每个回答一行 ACTION，带 mode、计数与真实帧字节**。字节来自 `BridgeClient.requestMeasured`——接收路径上 `text.utf8.count` 穿过 waiter 带上来，而不是重新编码 body 量一遍（那量的是本客户端的 JSON，不是线路的）。`reset` 在 §15.2 里没有 changed/removed 键，所以那一行报 `rows=`，不编两个 0。
- **老 host / 老 body 一律读成 reset**：`mode` 缺失、为 `"reset"`、或是没听过的值，三者对读者是同一件事。`since` 只在 token 非空字符串时才放进请求，所以 `""`、`null`、数字永远不会上线（§15.3 说它们本来也等于没给）。
- **`BoardTransport.boardSnapshot(since:)` 是协议要求，不是扩展便利**:默认实现只是在同一个协议扩展里给出。写成非 requirement 的扩展方法会走静态派发，任何实现了它的 conformer 都会被静默绕过——本次实现时就撞了一次，测试里表现成"fake 一次都没收到 since"。

**诚实边界**：这台机器上没有一台跑 §15 的宿主，所以真机/模拟器上的 `delta` 渲染拿不到。DEBUG 侧唯一能造状态的夹具是 `BoardFixture`（整份快照），造一个能吐增量的夹具要改 `Remote/App/` 下本次变更边界之外的文件，因此没有做；增量的落地证据是 `DeltaAnswerTests` 的 12 条单测，加上它自己写出的两行 ACTION（`mode=reset rows=3, 186B` 与 `mode=delta changed=1 removed=1, 105B`）。`reset` 与老 host 的行为另有单测钉住。

## Alternatives considered

- **把 token 放进每个 scope 的封套（`roster.json` / `board.json`）**。读起来少一次文件，但会逼着每次刷新都解码整段 body 才能拿到一个 30 字节的字符串；而且 Settings 的字节数、行数、sync 时刻本就来自 `meta.json`，把"这份体接在哪"拆到另一个文件只会让两个文件互相矛盾。落选。
- **增量之后不写 body，只更新 token**。省掉"把增量拼回整份"这套逻辑，但 Settings 的行数与磁盘上那份体就对不上了——那个屏幕上的数字会变成谎话，而这正是上一轮明确要避免的那一句话。落选。
- **增量之后把行重新编码成 JSON 写回缓存**。代码最短，但这等于给缓存造第二份形状：宿主发过而本客户端没读的字段会从磁盘上消失，而没有任何东西能发现。落选（与上一轮"缓存体=宿主原样字节"的决定冲突）。
- **内存在内存里另存一份 token，随写随更新**。少一次磁盘读，但清除缓存/切换 origin 都发生在 `AppModel`，它只调 `launchCache.clear()`；内存副本会活过去，于是"清掉缓存"之后下一次请求仍带着一个旧基底。落选。
- **第二次仍对不上时展示合并了一半的列表**。至少屏幕上"有东西"，但那份列表不对应任何一个真实基底，用户会照着它做决定。落选。
