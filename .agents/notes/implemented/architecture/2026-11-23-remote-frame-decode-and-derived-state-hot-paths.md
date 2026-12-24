# Agent Note: Remote 二轮热路径：帧解码、工具建卡与界面派生状态

Status: implemented

## Problem

[上一轮](2026-11-17-remote-hotpath-and-safety-optimization.md) 之后，对 Remote/ 全量代码再做一次只读勘察并逐条对照源码，量出十一处仍在每个流式批次、每次界面求值或每条入站帧上重复付出的工作。读数来自无头基准 `make bench`（release，本机 Apple M5）与仓库外的对照程序，括号里是改动前的值：

1. **入站帧解码**：[Envelope.swift](../../../../ios/Sources/RemoteKit/Envelope.swift) 用 `JSONDecoder` 解 [JSONValue](../../../../ios/Sources/RemoteKit/JSONValue.swift)，而它的 `Codable` 初始化对每个节点按六个类型逐个 `try?`，每次失败都构造并抛出一个错误。`decode-frame`：1,000 条 entry 的帧 29.7 ms，20,000 条的 4.1 MB 帧 636 ms，每条入站帧都走。
2. **工具卡片对大结果的整串查找**：[ToolPresenters.swift](../../../../ios/Sources/RemoteKit/ToolPresenters.swift) 的 `contains`、反向 `range(of:)`、为取第一行的 `split` 都按图素簇走整串，且在主 actor 上建卡。100 KB 的 read 结果 3.7 ms。
3. **run_code 卡片**：`innerCalls` 先把程序摊成 `[Character]`，再在每个字符位置新建一个 `Array("tools.")`。17 KB 程序 1.2 ms。
4. **正文段的键比较**：[DSProseRunView.swift](../../../../ios/App/DSProseRunView.swift) 的键装着 `[ProseParagraph]`，比较落到 `AttributedString` 逐字素；正在增长的段每次 flush 都是新解析的新存储，为了决定「不重建」先把整段比一遍（1,708 字符 0.17 ms，8,540 字符 0.79 ms）。
5. **协议日志**：[LogView.swift](../../../../ios/App/LogView.swift) 开页与下拉时把整份日志读进内存再切全部行，只为取最后 60 行，同步在主 actor（12 MiB：415 到 520 ms）；[EventLog.swift](../../../../ios/Sources/RemoteKit/EventLog.swift) 对每帧做两次 `String.count`（2 MiB 帧 13.9 ms，在承载连接心跳的那个 actor 上）。
6. **未锚定线程**：`SessionStore.unanchoredThreads` 每次界面求值对整条转录建一次 Set（20,000 行 0.106 ms）。
7. **看板落盘**：[BoardStore.swift](../../../../ios/Sources/RemoteKit/BoardStore.swift) 每采纳一份看板就在主 actor 上同步做整板编码、两次原子写与 meta 读回（300 张卡 2.69 ms）。上一轮把解析移出了主 actor，写这一端留在原地。
8. **注入上下文行**：[InjectedContext.swift](../../../../ios/Sources/RemoteKit/InjectedContext.swift) 的作者判定为了回答一个布尔值做整块 parse 与复制（每行每次重绘 0.22 ms），`summary` 把正文走两遍。
9. **团队与小组页面**：团队收件箱每画一行就重建整张「看板到 issue」的镜像索引（300 张卡、50 行：一帧 29.9 ms）；小组详情页每个成员行重建整张 agent 透镜表（20 行 3.12 ms）；卡片详情页的标签候选每键入一个字符就全板重算。
10. **团队中枢重连**：[TeamHubModel.swift](../../../../ios/App/Team/TeamHubModel.swift) 在 `connect()` 返回时就把重连预算清零，而 `connect()` 只打开 socket，升级成败要到下一帧才知道。被中枢拒绝的升级于是每秒重连一次，每次一条新的 URLSession 与 TLS 连接。
11. **卡片池**：[UISurfaceView.swift](../../../../ios/App/UISurfaceView.swift) 的等同分支已经用字符串精确比较证明文档没变，却仍调 `acquire` 把整份文档再哈希一遍（256 KiB 上限 147 微秒）。

另有两处具体缺陷：小组详情页一条无障碍标识符把插值写成了字面量，所有未绑定成员共用一个标识符；issue 详情页挂着一条函数体只有注释的 `onChange`。还有一处契约与实现不符：通知分类摘要的文档与测试都写「16 位十六进制」，实现输出的是哈希自身的宽度，约十六分之一的 key 是 15 位。

## Decision

逐项独立提交，保行为：

- **帧解码**走一次 `JSONSerialization` 加 [JSONValue.fromSerialized](../../../../ios/Sources/RemoteKit/JSONValue.swift) 的逐 case 转换。`JSONValue` 的 `Codable` 实现原样保留（它是公开契约）。数字的 case 由 `NSNumber` 的 `intValue` 与 `doubleValue` 是否相合决定（所以 `1.0`、`-0.0`、`1e5` 是 `.int`），布尔靠 CFBoolean 类型判断，±infinity 拒绝；10 MiB 判定仍在解析之前，错误文案不变。`EnvelopeTests` 用两张固定语料表（`agreementFixtures` 必须一致、`divergenceFixtures` 必须分歧）加 400 份种子随机文档把边界钉住，另有一条用例断言两张表不相交。

  等价性的边界要说准（这一条是独立验收纠正过的）：协议帧携带的每一种数字形状两条路线给出同一个值——`seq`、时间戳、id 这些整数字面精确到 `Int64.max`。**三类形状两条路线读法不同**，都不在帧会出现的范围内，逐条钉在 `documentsTheThreeDivergences` 里：带小数点或指数的整数超 2^53（`9007199254740993.0` 旧路径是 `int(9007199254740993)`，新路径取最近的 Double；`9223372036854775807.0` 因为 `intValue` 钳位反而成了 `int`，旧路径是 Double）；小数写到超过 Double 精度（`1.0000000000000000000000001`、`-1033363627564537813.8`，旧路径截成读到的整数，新路径保留小数）；字符串值以 U+FEFF 开头（序列化解析器把它当标记丢掉，旧路径保留）。第四类是同一条旧差异：重复键里被丢弃的那个值含非法转义时新路径整篇拒绝。
- **工具建卡**用一个文件内的字节扫描器 `ByteScan`（memchr 找候选、memcmp 定值，匹配边界两侧遇到非 ASCII 字节时交回 `Character` 判定），信封六个标签一趟扫完，第一行只物化第一行，退出码倒序比较。`firstLine`、`exitNote` 改 internal 以便与旧实现做差分（数百份随机与结构化文档，另加 12 万随机串与定向语料）。换行的三处判定统一走 `isNewlineCharacter`：LF 必须自身起、且止于一个 Character。按 UAX #29 的规则次序，除 CR LF 之外 LF 永远独占一个 Character，所以这道闸门是防御性的，不是行为修复。
- **run_code 卡片**直接在程序自身的 `String` 上走索引，`SourceScan` 的两个游走泛化为 `BidirectionalCollection`，`tools.` 前缀常量化、逐字符比较。
- **正文段**的键改成「不可变快照的身份 + 字号 + 档位」（`ProseRunSnapshot`，`==` 即 `===`）。取消旧的 64 KiB 单段缓存门槛，改为只按成本进 4 MiB 的 `NSCache`：否则超过门槛的大段每次求值都会换一个身份、每次重建，比旧路径更差。
- **协议日志**：`EventLog.lastLines(count:)` 从文件尾按 8 KiB 窗口在字节上回扫换行、只解码尾段，十条测试以旧实现为基准逐字节比对；`body(_:)` 先用 `utf8.count` 判上界，只对确实超限的帧算一次精确 `count`。
- **未锚定线程**：规则收进 [ThreadAnchors](../../../../ios/Sources/RemoteKit/SubagentThread.swift)，按「转录被写过几次」记忆，计数放在 `transcript` 的 `didSet` 这一个漏斗里，而不是分散到二十多个写入点。一条 200 步的随机操作序列逐步断言缓存结果等于朴素实现；把 `didSet` 掏空后该测试在第 22 步变红。
- **看板落盘**：编码与写盘移到一条串行后台链（与 `transcriptWrite`、`cardWrite` 同构，同一条链保序），只写被采纳的 body，token 与 body 成对捕获；§15 的 base 另在 actor 上留一份 `adoptedToken`，否则 `since` 会落后于磁盘一步——`DeltaAnswerTests` 的帧序列断言直接抓出了这一点。
- **注入上下文行**：新增 `InjectedContext.isInjected(_:sourceKind:)` 只做形状判定，与 `parse` 共用 `frameBody`、`skillBlock` 两处唯一实现，并用对照测试把「`isInjected` 为真」与「`parse` 非空」钉成同一个集合；`summary` 改为一次 Character 遍历。
- **团队与小组页面**：镜像索引提成 `WorkItemJoin` 值类型，每次界面求值现算一次再传给各行（不跨帧缓存，随当次快照派生）；`TeamMirrorLink.parse` 加首行前缀早退；小组详情页一次建透镜表再按成员名查，删掉已无调用者的 `agentLens(forMember:)`；标签候选收进视图状态，在出现时与看板快照变化时重建。
- **团队中枢重连**：只有在这条连接上确实收到过一帧之后才清零预算。
- **卡片池**：新增 `UISurfacePool.touch(_:)`，等同分支只刷新 LRU 时间戳与可见标记。
- **两处缺陷**：标识符改为插值；空的 `onChange` 删除（这一屏经 `store.issue(id:)` 读 `@Observable` 的 `issues`，状态变化仍会重绘）。
- **摘要契约**：修契约那一侧。实现不动，文档与测试改成「1 到 16 位小写十六进制、同一 key 跨进程稳定、从不补零」。
- **基准车道**新增七个场景：`card-read-nometa`、`card-bash`、`inner-calls-17k`、`decode-frame`、`unanchored-threads`、`board-persist`、`injected-context`；[Scenarios.swift](../../../../ios/Sources/RemoteKitBench/Scenarios.swift) 的说明从「四条用户路径」订正为「四条路径加后续各轮的诊断场景」。

## Alternatives considered

- **保留 `JSONDecoder`，只在解析前加结构预检**（上一轮的做法）：慢的根源是逐值解箱时抛出的错误，不是解析入口。落选。
- **上一轮否决 `JSONSerialization` 的理由**（「会把大整数转成 Double/NSNumber，破坏整数精度保证」）与实测不符，本记录取代该结论：整数字面在两条路线上都精确到 `Int64.max`，侦察在 302 KB 合成帧上量到 2.7 倍，本轮在基准里量到 3.4 到 4.3 倍。差异写进了测试（见上文三类加重复键那一类）；协议里的 id、`seq`、时间戳都是整数字面，四类都不是帧会出现的形状。**没有做的一件事**：为了消掉这几类差异而改成按字面文本判整，本机量过四种做法，最接近的一种（按 `NSNumber` 的 `stringValue` 判整）在 3.2 MB 帧上把 117 ms 拖到 143 ms（慢 22%），差异数仍与现在相同——不值。
- **自写 JSON 解析器**：能用词法保住全部精度，但等于在本包里造第二个 JSON 实现。落选。
- **未锚定线程的失效方式**：在各写入点显式失效，漏一处就是「子代理线程不显示」；增量维护锚点集需要对行数组做 diff；用数组缓冲区地址当键，原地追加时地址不变。三者都落选，选了 setter 这一个漏斗。
- **看板落盘每次各起一个 `Task.detached`**：无序，后采纳的可能先落盘。只把 token 留在磁盘：`since` 比磁盘慢一步。两者都落选。
- **正文段身份**：新建按源串 intern 的全局表，永不淘汰即无界增长；保留 64 KiB 门槛只换键，会让大段每次求值重建。两者都落选。
- **名册行的名字只解析一次并共享**（`Roster.sections` 的 label、hasName、工作区短名）：做了，也量了——有搜索一档稳定快 5% 到 6%，无搜索落在噪声内，因为这条管线被排序、分组与大小写不敏感包含主导。收益不值两个新类型和一条重复 id 的退路，整条撤回，没有进主干。
- **摘要补零到 16 位**：做了又撤回。补零会改掉约十六分之一 key 的分类标识符，升级前已投递、仍在通知中心的提问通知会失去动作按钮；为一个只写在注释里的承诺付出真实行为代价不值。改修文档与测试。
- **`summary` 改成 UTF-8 字节计数**：更快，但 `String.count` 是字素簇数，中文与 emoji 正文的数字会变，属于文案变更。落选；选了一次 Character 遍历。
- **流式三档阈值的 `String.count` 换成 `utf8.count`**：会让中文行提前落档。只把 release 里无人读取的那一次计数挪进 `#if DEBUG`。
- **标签候选在 `.task(id:)` 里同步**：`.task` 在视图上屏之后才异步执行，第一帧的候选是空的、第二帧才有。落选，改在出现时同步执行。
- **把换行处的字素边界闸门当成缺陷修复**：验收时举的几个例子（前置字符、组合标记紧挨着换行）实测在旧实现上并不分叉。落选「按 bug 记账」的写法；闸门照加，但它只是把「LF 必须是独立的 Character」写成显式谓词，不再依赖一条不写在代码里的规则。

## Consequences

受控对照，本机 Apple M5（10 核、16 GiB）、macOS 27.0.1、Swift 6.4 release（-O），每场景 1 次不计数 warm-up 加 7 样本取中位；改动前后各 5 轮（`make bench` 三轮，之后两轮直接运行两版二进制并交替），下表取 5 轮中位数的中位数。本机是日常在用的桌面机，运行时负载在 9 到 18 之间，所以未改动的既有场景只作回归对照：

| 场景 | 改动前 | 改动后 | 比值 |
|---|---|---|---|
| `decode-frame` 典型帧（203 KB） | 29.7 ms | 8.7 ms | 3.4 倍 |
| `decode-frame` 尾部帧（4.1 MB） | 636 ms | 148 ms | 4.3 倍 |
| `card-read-nometa`（100 KB 结果） | 3.7 ms | 0.025 ms | 约 146 倍 |
| `inner-calls-17k` | 1.20 ms | 0.43 ms | 2.8 倍 |
| `context-author`（18.7 KB 正文） | 0.221 ms | 0.0011 ms | 约 200 倍 |
| `context-summary` | 0.146 ms | 0.109 ms | 1.34 倍 |
| `unanchored-threads`（20,000 行）命中 | 0.106 ms（旧规则） | 0.0003 ms | 与行数无关 |
| `board-persist`（300 张卡） | 2.69 ms（在主 actor 上） | 2.49 ms（移到后台链） | 工作量不变，换了线程 |

既有场景（render、codable、page-and-prepend、stream、gated、anchors 等）的差异多在正负 15% 之内、方向不一，与基准车道自己记录的「同一份代码跨轮次可差 10 到 20%」一致，判为噪声。流式两组场景的最小值慢了 8% 到 15%，其代码路径（`TranscriptStreaming.swift`）本轮零改动，在本机负载下无法进一步区分二进制布局效应与噪声，如实记在这里。

仓库外对照程序量到的 App 层读数（无法进入无头基准）：正文段键的单次比较 0.17 ms 与 0.79 ms 降到计时器分辨率以下；12 MiB 日志的尾读 0.15 到 0.42 ms，整读 415 到 520 ms；2 MiB 帧的 `body` 13.9 ms 降到 4.5 ms；团队收件箱一帧 29.9 ms 降到约 0.15 ms；小组详情页一帧 3.12 ms 降到 0.21 ms。

留下的边界与未证明的部分：

- 帧解码保留上面两条差异；峰值内存变成 NS 对象树与 Swift 树并存，没有实测。
- 转录每被写一次，其后的第一次求值仍会重扫锚点集（20,000 行 0.11 ms）；流式落地就是一次写，所以命中不属于流式期，只属于没有改动行的那些求值。
- 看板缓存改异步之后，读文件的一方要等写链；只有测试需要（`flushBoardWrites()` 是 internal）。应用被系统在采纳后几毫秒内杀掉时，磁盘上是上一份成对的 body 与 token。
- 日志尾读按 `0x0A` 分行；旧实现对 CRLF 文件不分行。`EventLog` 自己只写 `\n`，不受影响。
- `UISurfacePool` 没有自动化用例（App 目标不在 `swift test` 的编译范围内），卡片池那条靠代码路径论证与 App 目标编译。
- 全部 App 层改动都是逻辑层的，没有真机、模拟器或截图证据；编译检查用的是 `xcodebuild build-for-testing -destination 'generic/platform=iOS Simulator' CODE_SIGNING_ALLOWED=NO`。
- 侦察阶段量过、本轮判定不值得做而只记录的：BridgeClient 的 URLSession 从不 invalidate（量级未能证明）、TransportTiming 的 closes 字典只增不减（几十字节一条）、相对时间格式化器每次现造（约 10 微秒一次，缓存会引入时间漂移风险）、名册页每次界面求值全量重算（先要量出每秒求值次数）。
