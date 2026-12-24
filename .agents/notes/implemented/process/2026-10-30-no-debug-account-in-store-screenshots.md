# Agent Note: 商品图一律不用 debug 账号

Status: implemented

## Problem

2026-10-30 取 App Store 商品图时，按 [ASC 人工清单](../../../../docs/asc-manual-checklist.md) §2.6 的口径用 `-WhaleSignedIn 1` 启动 App，把界面切进了 Debug Account
态。截出来的设置页同时带着 `Debug Account`、`Pairing didn't load`、`Couldn't load your plan`、
`Subscriptions need a signed-in account` 四条失败态文案。这不是渲染 bug，是调试登录态被当成商品图拍了下来。

用户当天明确更正：设备上 Whale 里已经登录了真实 Apple 账号，不要再制造 debug 账号。

## Decision

- **对外截图（App Store 商品图、订阅审核截屏、任何要交出去的证据）不带调试登录参数。**
  `-WhaleSignedIn`、`-WhaleBootstrapToken` 以及任何会把 App 切进调试登录态的启动参数一律不加，只沿用设备上已有的真实登录态；需要指定宿主时最多加 `-WhaleOrigin`。
- **设置页不作为商品图。** 账号行、档位、配对与订阅的失败态都在那一屏；商品图拍的是 App 在做什么（会话列表、对话主界面、任务/小队/团队），价格与档位由商品页正文与订阅本身说明。
- **截前先看账号行。** 只要画面里出现 `Debug Account`，立即停止、不拍、不提交，并如实报告 App 当时处于哪种登录态。
- 本节取代 [ASC 人工清单](../../../../docs/asc-manual-checklist.md) §2.6 里「启动参数加 `-WhaleSignedIn 1` 截图」的做法，仅限截图用途；那条口径对本地 StoreKit 价格验证仍然有效。

## Evidence

- 作废的一批：`build/appstore-shots-2026-10-30/device/device-03-settings-account.png` 与
  `duo/duo-03-settings-account-price.png`，两张都在设置页里同时出现上述四条失败态。
- 用户 2026-10-30 指令：「不要再使用 debug 账号了，我在里面登录了真实账号的」。

## Alternatives considered

- **继续用 debug 账号，后期把账号行打码。** 否决：商品图里的遮盖本身是缺陷，审核看到的是提交的原图，不是打过码的导出。
- **改用沙盒 Apple 账号登录。** 否决：沙盒账号只在购买链路里有意义，设备登录仍需人工交互，得到的仍不是真实账号态。
- **干脆不拍设置页。** 采纳为补充条款而不是替代：它降低了踩雷概率，但没有解决「启动参数制造假登录态」这个根因。

## Consequences

- 商品图反映的是用户真实看到的界面，代价是少了「档位 + 真实价格」那类证据图；这类图改用 ASC 订阅审核截屏单列，或在真实账号登录态下另取。
- 截图流程多一步「先看账号行」，失败态不会再被当成合格产物带出去。
## 补充：模拟器 lane 的例外（2026-10-30 当晚追加）

用户明确允许在**模拟器**上用演示账户取图。边界仍按上面三条执行：

- `-WhaleSignedIn 1` 只允许出现在 `simctl` 的模拟器 lane，真机一律不加；
- 画面里出现 `Debug Account` 的那一屏（设置页）依旧不进商品图；
- 当晚在 Duo 上取到的那张因「会话标题多为中文 + 状态栏被 CoreSimulator 转成横向」被否决，未上传 —— 演示账户本身不是否决理由，画面缺陷才是。
