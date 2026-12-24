# Agent Note: 手机端把 agent 的整页界面画进会话

Status: implemented

## Problem

到 §34 为止，手机端的会话只有三种形状：文本、工具卡、以及提问卡。agent 没有任何办法把"一块界面"交进会话——`ask_user_question` 只能给问题加选项，装不下图表、表单或列表操作；而桌面端也只有工具卡的既定渲染。于是同一个 agent 在 Mac 上和在手机上能表达的东西是两套，用户想"点着用"的那类回复（按目录看占用、按时间看内存曲线）在手机上只能变成一段文字。

协议侧的决定（能力名、事件、两个方法、宽限窗口、沙箱表）写在 [protocol-v1](../../../../docs/protocol-v1.md) 的 §35，取舍总账在 [方案](../../../../docs/plan-interactive-replies.md)。本记录只讲**客户端这一半为什么是这个形状**。

## Decision

**能力**：`ui.v1` 与 `ui.list.v1` 追加在 `hello.cap` 数组末尾，既有 22 项一个位置都不动。数组顺序在 12 个测试文件里被逐字冻结，这次全部按"既有项原样 + 末尾两项"更新，形态仍是整帧/整数组/精确切片——绊线还是绊线。

**卡挂靠既有 `tool-call` 行，不新增 `TranscriptItem.Kind`。** `ui.present` 的工具调用本来就会在转录里留一行，卡与行的连接就是 `callId == 该行的 callID`（宿主用自己的 ToolCallId，不另铸 id）。新增一种 Kind 会打穿 `SessionDetailView` 五处穷举 switch，而收益只是"卡不寄生在工具卡里"。

**HTML 不进 transcript blob。** 转录缓存是"整段 `[TranscriptItem]` 的 JSON blob 一行"，一张卡最多 256 KiB，塞进去会让每次保存都搬它。卡因此另开 `ui_surface(key, savedAt, payload)` 表，一行一卡，键就是 `"<sessionId>/<callId>"`；旧缓存靠 `CREATE TABLE IF NOT EXISTS` 自动获得这张表，没有给任何既有 Codable 加字段，所以老库不会因为这次改动整条 decode 落空。

**退休只有三条判据**：宿主说 `settled`、`ui.event` 被回 `ui-unknown`、或一次满足 §24.3 四条件的 `ui.list` 应答里没有它。其余未知错误码一律不退休——码表是开放的，把陌生码读成"没了"会拆掉一张宿主还在等的卡。`ui.list` **只退休、不收养**：宿主会向每条声明了 `ui.v1` 的新连接重放它仍持有的卡，收养等于给同一张卡造第二个来源。

**`state` 严格解析，其余字段降级。** 缺 `state` 或读到没学过的词就丢帧，不像提问那样默认 `open`：这个字段单独决定"画卡还是删卡"，猜错任一边都比丢掉一行更贵。

**渲染是受控 WKWebView，沙箱逐条落地**（§35.7 那张表）：只放行客户端自己那一次 `loadHTMLString`，此后一切主帧导航取消；`createWebViewWith` 返回 nil；content rule 封 `http:/ws:/wss:/ftp:/file:`，编译不出就整卡不渲染；每卡一个非持久站点数据；`dshui` 是唯一消息通道且只在 open 卡上注册（settled 卡根本没有这条通道，所以"只读"不是外观而是事实）；自动播放关，相机/麦克风/定位/剪贴板读取一律拒；release 不可调试；文档超 256 KiB 直接不画。子帧按"跨文档跳转"一并拒——比"子资源允许 https"更严，这条已回写进 §35.7。

**活体渲染进程有上限。** 历史里每一行都是候选，所以进入视口才实例化、离开视口按 LRU 释放（默认 3 个），视口里的卡永不驱逐——宁可让活体数瞬时超过上限，也不给正在看的卡换成白框。

**卡头只有字、没有控件。** 两种状态都不放原生按钮：open 的操作在页面里（agent 自己摆的按钮），settled 什么都不该能按。动作失败走 store 既有的 `report` → banner，不新造提示控件。

**没有宿主也能验。** 本机的宿主不服务 `ui.v1`，所以加了 DEBUG-only 的夹具桥（`-WhaleUIFixture open|settled`）：它用**同一个** `UISurface` 类型、同一份 key，走真 store、真沙箱、真卡，release 编译掉。

## Alternatives considered

**assistant 文本里的保留 fenced 块（```dsui）由 App 解析。** 只改本仓、任何版本的宿主今天就能用。落选：桌面端会看到裸 JSON，且流式到达时要处理半截规格——一条通道的形状被传输时序绑架。

**原生组件闭集（agent 给 JSON 规格，App 用 SwiftUI 画）。** 外观最一致、没有 JS 沙箱。落选：它要求我们替 agent 决定"画得出来什么"，而截图那种交互密度注定要不停扩组件；这等于把表达力锁在客户端的发布节奏上。

**新增 `TranscriptItem.Kind.uiCard`，让卡成为一等行。** 结构上最干净。落选：五处穷举 switch 与快照渲染都会跟着动，而卡本来就有自己的行（工具调用那一行），收益不抵风险面。

**把 256 KiB / 8 KiB 两个上限也放在客户端兜一层。** 看起来更安全。落选：§35.2 明写拒收在发起端——客户端拒收等于让 agent 白等一张永远不来的卡。

**把 HTML 塞进 transcript blob，省一张表。** 落选：见上方 Decision 的字节账。

**`ui.list` 也收养行（照 §24.6 的提问）。** 落选：提问当初需要收养，是因为推送能点名一道没人重放的题；这里没有那个缺口，宿主对新连接一律重放仍持有的卡。

## Consequences

- **WebKit 第一次进这个 App**：`project.yml` 显式声明 `WebKit.framework`，两条 lane 的 `otool -L` 都能看到它。包体与冷启动增量本轮没量，属未测。
- **两端沙箱不完全一致**：子帧手机端拒、桌面端没有等价拦截点；剪贴板两端都只拒读。§35.7 给的是判据，不是同一段代码。
- **池的 3 个活体上限只有代码级证据**：本轮 UI 用例只有一张卡，同屏 4 卡的驱逐路径没跑出来。
- **无行可挂的卡走会话尾部**：PTC 里 `ui.present` 是嵌套调用，宿主给的 ToolCallId 属于那次内层调用，而转录只为外层 `run_code` 开行（实测父会话 100 条 `tool/call` 全是 `run_code`），所以 `callID` 匹配永远落空。这类 `open` 卡因此渲染在转录末尾（同一张卡视图、同一沙箱、同一个池），已结算且无行的不补尾部卡。结算后它靠 `UISurfaceDocuments` 记住的 HTML 变成只读快照（卡头 `Settled`、没有 `dshui` 通道），与行内卡同一条视图。**新卡会自己进视野**：尾部队列新增 key、且窗口本来就在尾部、且手指不在玻璃上时，滚到这张卡（`reduceMotion` 下无动画；结算、变快照、集合变小都不触发）。**三条已知代价**：`Jump to the latest` 的目标仍是最后一行 row，卡在它下方，所以离开尾部期间到达的卡按 Jump 回来会停在卡上方；记忆只有 24 页且只在进程内，超过 24 张或重启进程之后，无行卡连快照都不剩（行内卡此时退回普通工具卡）；`UISurfaceDocuments` 只记 HTML 不记 title，所以结算后的尾部卡头退回 “Interactive card”。 另外，夹具实测到一条既有行为：单次大插入 44 行时 `ScrollViewReader.scrollTo(last, .bottom)` 落在估算位置（约差 10 行），逐行 append 才收敛到真尾——这解释了真机长会话里尾钉偶尔差几行的余量。
- **夹具与真宿主之间还有一跳没被 UI 用例覆盖**：夹具跑在死端口上，`sendUIEvent` 的最后一跳被 §35.1 的能力门挡住（App 日志里那行 `not sent: this host announced no ui.v1` 就是证据），真宿主上的 `ACTION ui.event … type=…` 要等宿主重启后由端到端验收补。
- **`Remote/README.md` 的测试数过期**（写着 758/104，实测 1201/161）。本轮不改，属文档债。