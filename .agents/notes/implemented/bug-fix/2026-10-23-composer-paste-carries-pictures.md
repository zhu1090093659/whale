# Agent Note: 粘贴把剪贴板里的图也带进草稿条

Status: implemented

## Problem

反馈是"输入框不支持粘贴文字和图片"。实测（Duo，iOS 27.1，Debug 产物）把它拆成了两件不一样的事：

- 纯文本剪贴板：长按输入框出 `[粘贴, 自动填充]`，点粘贴文本真的进框（值 0 → 17 字符）。文本粘贴本来就是通的。
- 纯图片剪贴板（`hasImages=true hasStrings=false`）：长按菜单是 `[选择, 全选, 自动填充]`，**根本没有「粘贴」项**。系统不把图片当作这个文本视图的可粘贴内容，所以长按这条路对图片不存在。
- 图文混排剪贴板：菜单有「粘贴」，点后只落文本，图片被静默丢弃——chips 仍为空，无 alert、无报错、无日志。

第三件是真正的缺陷：操作者按了粘贴、图片没进来、界面什么也没说。另外 [SessionDetailView.swift](../../../../ios/App/SessionDetailView.swift) 里输入框的可编辑性是 `link.isLive && selectedSessionID != nil`，链路一断连"能写能粘"都没有了。

## Decision

两条入口，落地同一个附件通路：

1. **手势这条路补上 UIKit 丢掉的那一半。** [ComposerControls.swift](../../../../ios/App/ComposerControls.swift) 的 `ComposerDraftTextView` 覆写 `paste(_:)`：先 `super.paste` 保住文本的原路（文本行为一字不改），再在 `hasImages` 为真时才读 `UIPasteboard.general.images`，把图片交给 composer。**纯文本粘贴不读图**——`hasImages` 是免弹窗的探针，为一张不存在的图去读剪贴板是唯一可能把授权弹窗推到一次纯文本粘贴前面去的读法。
3. **长按菜单补一条自己的动作。** 系统不把图片当作文本视图的可粘贴内容，所以它的项里没有「粘贴」；`ComposerDraftTextView` 的 delegate 实现 `textView(_:editMenuForTextIn:suggestedActions:)` 与 iOS 26 的 `…ForTextInRanges:` 两个形态，剪贴板有图时在系统项之后追加一条 `Paste Image`，执行的正是同一个 `onPasteImages`。无图时返回 nil，菜单与系统原本给的一字不差。

2. **面板这条路给纯图片一个入口。** `AttachmentSourceSheet` 新增 Paste 行（`DSGlyph(.copy)`，与配对页的 Paste 同一 glyph），`pasteAvailable: UIPasteboard.general.hasImages` 为假时置灰，footer 用一句话说明为什么灰（不只靠颜色）。

图片一律变成 `DraftAttachment`：`PasteboardImport.drafts(from:)` 把 `UIImage` 按 `jpegData(0.9)` 编码后交给既有的 `AttachmentLoader`，再按 `AttachmentLimits.maxBase64Bytes` 拒收超限的那张并给出原因。相册、相机、文件列表与粘贴因此走同一个 chip、同一套校验、同一个上传点。

同时把"草稿是本地缓冲"这件事说完：`isEditable` 去掉 `link.isLive`（保留"选了会话"），`attachmentsEnabled` 去掉 `isLocked` 里的链路与配对项（附件在发送前只是 App 里的字节），未配对提示文案随之改成真话。

## Alternatives considered

- **只做面板 Paste 行。** 纯图片有入口，但图文混排的长按粘贴仍然静默丢图，缺陷留一半。
- **只覆写 `paste(_:)`。** 纯图片剪贴板下系统压根不给「粘贴」项，这条路上没有任何手势可覆写。
- **改 `canPerformAction`，让系统的「粘贴」项在纯图片时出现。** 等于替系统重定义什么可粘贴，并与文本视图的默认行为分叉；改成追加一条自己的动作，系统的项一个不动。
- **保留原始字节（PNG 不重编码）。** 画质更好，但剪贴板里的图没有 picker 替我们筛过类型与体积，HEIC/TIFF/RAW 之类会直接变成一条发不出去的 chip。
- **粘贴后图片内嵌进正文（富文本草稿）。** 要改草稿模型与线路，超出这次的范围。
- **给 Paste 行做私有行样式或新图标。** 与既有三行同契约即可（同一 `Label` + `DSGlyph(15)` + `DS.Typography.l1` + `.disabled`）；同一动作换第二个隐喻被 L6 否。

## Consequences

- **粘贴的图统一成 JPEG（0.9），透明通道会丢。** 与相机路径一致；相册选原图仍保留原格式。
- **纯图片时长按菜单现在有 `Paste Image`，但系统自己的「粘贴」项仍然不会为图片出现。** 那是系统行为，本次没有改 `canPerformAction`；追加的这一项是 composer 自己的动作，剪贴板无图时不出现。面板那一行继续存在，两处落到同一个 `onPasteImages`。
- **面板的 `pasteAvailable` 是 sheet 构建时读的一次。** sheet 开着时剪贴板变了不会自我刷新。
- **本轮没有触控验证。** 本机没有 Simulator.app 窗口可点（`open` 报 Unable to find application，`simctl` 无点击），面板行与手势都由 DEBUG 钩子 `-WhalePaste`/`-WhalePasteAct` 调同一个函数替代；真实触控由后续 UI 用例补。实测读数：图片通路 chips 0 → 1，混排 draft=23 字符且 chips 0 → 1，纯文本 chips 0 → 0，离线（live=false）editable=true 且 chips 0 → 1。
- 构建：`xcodebuild -scheme Whale -sdk iphonesimulator` Debug 通过；`make structure` 通过。
