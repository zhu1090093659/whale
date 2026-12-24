# Agent Note: 观察按对象身份绑定，不按"是否已挂"

Status: implemented

## Problem

App 里有两处 `withObservationTracking`：一处守着共享快照（小组件与分享扩展读的那份文件），一处守着 Live Activity 的卡。它们的行为是同一个：**观察只对"当时手上那个对象"生效，触发一次就失效**，所以每次触发之后都要重挂。

两处的守卫原来都是 `Bool`（`sharedSnapshotWatchArmed` / `watchArmed`）。而 `Bool` 回答的是"挂过没有"，不是"挂在谁身上"。这个区别在 `applyOrigin` 上暴露：换宿主会**重建 store**（`store = wired.sessions`），旧观察仍然指向被丢弃的那个对象，而守卫仍是 `true`——于是 `armSharedSnapshotWatch` 直接早返回，**这个进程余生都不会再挂**。用户能看到的是：小组件停在旧宿主的最后一次答案上，实况卡再也不出现。而且它伪装成"设备问题"，验收时最容易误判。

## Decision

**绑定按对象身份。** 新增值类型 [RemoteKit/WatchBinding.swift](../../../../ios/Sources/RemoteKit/WatchBinding.swift)，内部只存 `ObjectIdentifier?`，提供三个动作：

- `needsArming(for:)`：没挂过 **或** 挂的是另一个对象时为真——第二个分支正是 `Bool` 答不出的那个；
- `armed(_:)` / `release(_ object:)`：登记与释放都带身份，**迟到回调只能解绑它自己那次 arm**（无参释放会让旧 store 的迟到回调解绑新 store，复验方用真对象探针实测到过一次变化两条回调）；
- `disarm()`：不分身份地放弃，只给"主动放弃这次 arm"的两个调用点（换店重绑、`stop()`）。

在 `AppModel` 里落成一个入口：`rebindSharedSnapshot(reason:)` = 释放旧绑定 → 取消在途写 → 强制写一次快照 → 重挂 → 把 Live Activity 驱动指向当前 store；`beginSharedSnapshot` 就是它的 launch 形态，`applyOrigin` 换完 store 调它。驱动侧同时记 `cardStore`：身份不一致就把旧卡以 `reason: "host replaced"` 结束掉——**换宿主后同名 id 不是同一个回合**，不该拿新账本重新解释一张旧卡。

## Alternatives considered

**每次变化都无脑重挂，不要守卫。** 落选：`withObservationTracking` 的回调在变化**前**触发（这时新值还读不到），无守卫会在一次变化里挂出多条观察，且换店前后两条观察都可能活着——把"漏挂"换成"重挂"是一种更吵的坏。

**用世代计数器（generation）。** 暂不选：它能根治"同一对象挂两次"的残留（复验方实测 `PROBE-FIRES=2`），但引入一个需要所有 arm 点同步维护的整数；当前重复调度被 750 ms 节流 + 内容比对兜住，不会写出两份不同的快照。等真的观察到问题再上。

**把 store 做成不可变、换宿主就重建整个 AppModel。** 落选：AppModel 还持有日志、密钥、缓存与导航，重建它的代价远大于重挂两个观察，而且会把"换宿主"变成"重启 App"。

**让观察持有弱引用、由 store 自己通知。** 落选：`@Observable` 的观察是按读取登记的，没有"订阅某个对象生命周期"的入口；自己包一层会变成第二套观察机制。

## Consequences

- 换宿主之后，小组件文件与实况卡跟着**新** store 走；同宿主重连（`namesSameHost` 早返回）不重挂，因为对象没换。
- 残留一条：同一对象 arm 两次确实会有两条回调（实测 2 次触发）。现在两条各自点名同一对象，第一次 `release` 清绑定、第二次成 no-op；不重复写快照由节流与内容比对兜住。
- 规则本身进了 `swift test`（`WatchBindingTests` 5 条，含"迟到的 release 不得解绑新对象"——改回无参释放会在那一条上失败）；但"App 里每个 arm 点都传了当时那个对象"只能读代码 + 真机验，测试覆盖不到 App target。
- 这条缺陷是**独立验收**抓出来的，不是自测发现的：它只在"用户改过宿主地址"这条路径上出现，而那条路径在自测里从来没人走过。
