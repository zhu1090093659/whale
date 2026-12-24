# Agent Note: 空白实况卡的真因是无穷宽度，不是数据

Status: implemented

## Problem

锁屏实况卡出现过整张空白：白板一张，头像、计数行、行、计时全都没有（真机截图（`docs/evidence/2026-10-22/live-card-blank-lock-screen.webp`））；同一时刻灵动岛紧凑条上「只读 attributes」的左半边（头像 + 会话名）画得出来，「读 state」的右半边是空的（同刻截图（`docs/evidence/2026-10-22/live-card-island-pill-empty-trailing.webp`））。

**这一轮先按两个假说修过，都没有改变像素**：收养卡强制重绘（系统确实会把旧卡交还，驱动确实收养），以及解码宽容（`asOf` 的 Unix 秒、`statusLine` 缺失）。两条都成立、都保留，但它们不是这个症状的原因——修完锁屏依旧白板。

真因由**真机渲染探针**量出来。锁屏卡无法拍照（devicectl 黑帧），扩展日志要 root，于是给三个呈现各加了一条 DEBUG 探针，把「视图被要求画时看到的 state、isStale、明暗、以及被提议的尺寸框」写进扩展自己的容器，再用 `devicectl device copy from` 拉回（探针摘录（`docs/evidence/2026-10-22/live-card-render-probe.txt`））。探针一次就分清了三种可能：

```
lock-body scheme=light stale=false phase=running running=1 rows=0 line=[Running] name=[灵动岛横幅与实时活动修复]
lock-size +inf x 74
```

视图在跑、数据全对、明暗两套都画、没有崩溃——但**整张卡按无穷大宽度布局**，高度却是正常的 74。宽度为什么无穷：卡角上的 `Text(timerInterval:)` 报告一个**极大的理想宽度**（代码注释里早有这句观察），而它挂着 `.fixedSize(horizontal: true)`——那个巨大数值于是变成布局的**真实宽度**，HStack 整行按无穷宽排开，全部落到 360pt platter 之外，玻璃上只剩白底板。灵动岛紧凑条右侧空着是同一个计时器的同一个毛病。

## Decision

**一、计时器不再用 `fixedSize`，改成有界盒。** 锁屏角上的时钟、灵动岛展开条右槽、紧凑条右槽三处，都换成 `.frame(maxWidth: clockWidth, alignment: .trailing)`（新增 `SessionActivityLockMetrics.clockWidth` 64、`SessionActivityIslandMetrics.Expanded.clockWidth` 56、`Compact.clockWidth` 56）。盒子比任何计时段都宽，且是行在量尺寸时真正看到的宽度——无穷大从源头消失。

**二、宽度规则搬进 `Layout`。** 新增 `SessionActivityCardWidth`（RemoteKit）：有限提案就吃满（时钟仍贴右缘），无界提案退回内容理想宽度。这是唯一能看到「提案本身」的位置，也是量测阶段唯一能被系统读成 platter 尺寸的答案。卡根那层 `.frame(maxWidth: .infinity)` 撤掉。

**三、保留上一轮的两条防御并写清它们的边界。** 收养重绘（`Slot.needsFreshRender`）解决的是「系统更新后交还旧卡、旧像素不被刷新」；解码宽容解决的是 §29.3 警告过的「坏 `asOf` 让整卡解不出来」。它们各自封的是另外两个入口，本轮不再宣称它们是白板的原因。

**四、DEBUG 探针留在代码里。** 这个面在本机拍不了照、日志要 root，探针是唯一的诊断通道（`WidgetProbe` + `WidgetSizeProbe`，全部 `#if DEBUG`）。它第一次上线时自己把扩展崩了三次（`Int(CGFloat.infinity)` 陷阱），修成 `isFinite` 守卫后才安全——这段教训写进探针注释，免得下一个人重犯。

## Alternatives considered

**只把 `fixedSize` 换成 `frame(maxWidth:)`，不加 `Layout`。** 落选：量测阶段的无界提案依然存在，任何一处没兜住都会重演；`Layout` 是唯一能显式回答「无界提案」的位置。

**删掉计时器。** 落选：计时是这张卡要说的事实之一（§29.3 的 `startedAt` 就是为它存在），删它是能力删减。

**继续只靠仓外 `ImageRenderer` 样张验收。** 落选：那个 harness 用**有限宽度**提案（360pt）渲染，正好绕过这次的真因——一整轮都没发现白板就是它漏掉的证据；真机探针补的是这个盲点。

**相信「卡片是白底白字」的猜测。** 落选：探针显示明暗两套都画、badge 是图片也会显形，且崩溃/解码都已排除；数字（`+infx74`）才是指认凶手的那一条。

## Consequences

- 宽度从 `+infx74` 变成 **374x74**（探针，修前/修后同机同法），卡的内容落回 platter 内。
- 灵动岛紧凑条右槽与展开条右槽同时修好——宝宝截图里那半条空黑在同一轮里被解释并修掉。
- 三处计时器各多一个 `clockWidth` 预算数字；`SessionActivityLockMetrics` 与 island 的两个 metrics 枚举因此多一档，注释写明了它是「盒子」不是字号。
- `SessionActivityLockBody` 的根从一条 frame 链改成 `SessionActivityCardWidth { column … }`；`column` 是新的私有属性，正文排版规则一字未改。`swift test` 899 例全绿（含按源码断言 `SessionActivityFaceViews` 形状的用例）。
- **仍未证明**：锁屏卡的最终视觉要人眼确认（本机拍不了），探针只能证明「尺寸回到有限并且视图在跑」；深浅色锁屏下的对比度沿用上一轮的未证明项。
- 仍记在案的其它边界：iOS 26 的 `ActivityAuthorizationError.visibility`（App 不可见时开不出卡，重试在可见后自愈）；打包宿主 app.asar（10-17）没有实况桥；`dsh-web-push` 夹具仍发中文 `statusLine`。
- 会话环境限制：CodeGraph 分页命名空间不存在（检索走 grep/read）；web 搜索提供者未注册；裸 `swift` 工具链缺失（`make test` 自带工具链不受影响）。
