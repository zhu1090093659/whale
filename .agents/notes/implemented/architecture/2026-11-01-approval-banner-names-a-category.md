# Agent Note: 审批横幅上的两颗按钮，靠载荷里的一个分类名才画得出来

Status: implemented

## Problem

客户端那一半早就做完了：`RemoteKit/NotificationDecisions.swift:193` 里静态注册着审批分类 `dev.dsh.Whale.category.approval`（两颗按钮：批准 /
拒绝），动作分发、标识符解析、运行时拨号、store 的 shipped 路径全在。但真机上一颗按钮都没出现，原因在**载荷**这一侧：iOS 只在通知的
`categoryIdentifier` 命中一条已注册分类时才画按钮，而它唯一的来源是 `aps.category`。桥（`~/code/dsh-web` 的
`packages/dsh-remote-bridge/src/core/push.ts`）发出去的载荷只有 `aps.alert` 与 `aps.sound`，没有这个键——横幅永远停在只会导航的那一种。

这条缺口写在[通知上的一颗按钮就是一个决定](../feature/2026-10-31-external-channel-decisions.md)的缺口一节，并按那次变更的结论留给宿主补。
**这不是一条新的能力决策**：客户端能力已交付，本次只回答三件事——为什么扩、扩了什么、怎么保证不多出别的。

## Decision

**一、§28.4 的载荷由六键改成七键，多出来的 `aps.category` 只有审批带。** 协议 [§28.4](../../../../docs/protocol-v1.md) 现在把两类载荷并排写着：
回合结束 / 异常结束 / 提问那三类逐字不变（六键），审批多一个 `aps` 自己的成员 `aps.category`，取值逐字
`dev.dsh.Whale.category.approval`。**其余事件不带这个键**——不是空串、不是 `null`，是整个键缺席：一个空串会是「有分类，但分类叫空」的第二种说法，
而平台对它的处理与缺席并不相同。

**二、桥只逐字转发这一个名字。** 它在 `push.ts:62` 是一条常量 `PUSH_APPROVAL_CATEGORY`，在 `buildPushNotification` 里按
`event === 'approval'` 展开（`push.ts:231`）。桥不解释按钮说什么、不做分类的存在性检查、不因为客户端版本而改写：名字归客户端所有，桥是搬运工。
分类也因此不跟着会话走——审批的分类是**一条静态注册**，被这台手机收到的每一条审批共用。

**三、兼容性是一句加法，加的是「缺席即老行为」。**

- **老桥 + 新客户端**：载荷没有这个键，横幅没有按钮，点开照旧导航——与今天逐字节相同。
- **新桥 + 老客户端**：多的那个 `aps` 成员按 APNs 的规矩照旧投递，老客户端不认识它，也不必认识；载荷的编码归 APNs，不由本章定。
- **因此不改 `proto`、不改 `minor`、不加能力名**：这是既有载荷里的一个可选成员，不是握手可协商的东西，也不是新方法。

## Alternatives considered

- **客户端按 `st` 自己造分类。** 做不到：`aps.category` 是平台读取的唯一入口，客户端在通知落地那一刻没有钩子去改它（唯一的钩子是服务端扩展，见下一条）。
- **`aps.mutable-content` + Notification Service Extension 在落屏前改写 `categoryIdentifier`。** 本次落选。它真正服务的对象是**提问**：
  选项按钮只有客户端知道，缓存里存 `question.request` 原始帧，落屏前把分类改成按卡片注册的那一条——那一格仍然留给将来。审批不需要它：
  分类是静态的，载荷里的 `s` 就是主体，为它引入一个扩展进程与一份缓存，收益为零。
- **把分类名塞进 `url` 的查询串让客户端自己认。** 落选：§28.4 把 `url` 冻成一种形态（`whale://session/<id>`），它是导航用的，平台也不读它。
- **让宿主把选项文案写进载荷，好让提问也长按钮。** 落选：与 §28.4 的隐私条正面冲突（载荷过苹果的服务器、落在锁屏、进通知历史），选项也是会话内容。
- **给每条审批注册一个按审批 id 分名的动态分类。** 落选：载荷里没有审批 id（只有会话 id 与事件名），注册名与载荷名对不上。后两条在上面的旧记录里已经否过一次，本次结论不变。

## Consequences

- **直连投递的审批，真机上现在有条件出现「批准 / 拒绝」两颗按钮**：载荷带上分类，客户端静态注册命中即画。证据是 `dsh-web` 的
  `packages/dsh-remote-bridge/tests/push.spec.ts` 新增用例（`operator names the approval category so a banner can draw its two buttons`），
  该文件 24 条全过、整个包 1019 条全过（2026-11-01 实跑）。
- **中继这一路也带上了那个分类名，因此走中继的审批同样有条件出现两颗按钮。** 中继的载荷由服务端自己拼（`Server/go/internal/api/apns.go`
  的 `buildAlertPayload`），它按 `event == "approval"` 自补 `aps.category`、其余事件整个键缺席；桥发给它的请求体仍是原来那四项、不必多传字段
  （`host/relay.ts` 的 `buildRelayNotification`）——分类与 `event` 一一对应，服务端自己算得出来。`docs/account-and-subscription.md` §10.6
  里那句「与桥的直连载荷逐字一致」也已按实际改掉。机制、测试与取代关系见
  [走中继的审批横幅也带上了那个分类名](2026-11-01-relay-approval-payload-names-its-category.md)（commit `74eb97f`），实际口径以那条与 §10.6 为准。
- **提问事件仍然没有按钮**，这是设计不是缺口：每个提问的按钮是它自己的选项，只有客户端知道，而载荷不许带正文。
- **本仓一行 Swift 都没改**：分类注册、动作分发与决策路径保持交付时的样子；本次只动 §28.4 与这条记录。
- **测试钉住的是三件事**：审批载荷恰好等于「六键 + `aps.category`」、取值逐字等于客户端注册的那一条、以及其余三个事件里 `category` 这个**键不存在**
  （用 `in` 判，不用 `undefined` 判——后者会放过 `category: undefined` 这种半吊子写法，而它序列化出来是缺席、在对象上却不缺席）。
- **未做真机验证**：本条只证明载荷里有这个键、客户端早就注册了它。「横幅上有两颗按钮、按下去真的批准了」仍然需要一台解锁的真机与一次真实 APNs 投递
  （本仓没有 `.p8`，见[推送只送「有事发生」，不送状态](2026-10-21-push-channel-notification-not-state.md)）；真机是独占资源，本次未占用。
