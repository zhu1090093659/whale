# Agent Note: 能力取代通配 profile——Whale 改为团队托管签名

Status: implemented

## Problem

2026-10-21 之前，Whale 用团队的通配 profile（`iOS Team Provisioning Profile: *`）签名，并在 [Remote/README.md](../../../../ios/README.md) 里把这条写成规则：**不要传 `-allowProvisioningUpdates`**，因为通配 profile 已经覆盖这个 bundle id，让 Xcode 去管配置只会改动账号里的 profile。

这条路在"要把 App 接进 iOS 生态"的第一天就断了。通配 profile 能覆盖的是"只要不需要具体 App ID 的 bundle id"，而地基这一批同时要三样必须挂在具体 App ID 上的东西：

1. App Group `group.dev.dsh.Whale`：主 App 与两个扩展共享一个容器，快照才能从 App 传到小组件与分享扩展；
2. Push Notifications（`aps-environment`）：P4 推送那一阶段的授权，且它是唯一会改变"这个 bundle id 能用哪个 profile"的 entitlement；
3. 两个扩展自己的 bundle id（`dev.dsh.Whale.WhaleWidgets`、`dev.dsh.Whale.WhaleShare`），它们各自是独立 App ID。

同时还有一条信息缺口：仓库里没有任何地方写清"构建依赖账号里的哪些对象"，于是第一个撞上这件事的人只能从头再查一遍。这就是 [docs/plan-ios-platform.md](../../../../docs/plan-ios-platform.md) §7 第 1 条把"App Group 在本机自动签名下能不能签出来"列为最先验证的假设的原因。

## Decision

**签名交给团队托管（team P7595YVTRB），并由自动签名负责 App ID、能力与 profile。**

- `Remote/project.yml` 是唯一真源：主 App 与两个扩展三个 target 都带 App Group，主 App 另带 Push；新增 `WhaleWidgets`（`com.apple.widgetkit-extension`）与 `WhaleShare`（`com.apple.share-services`）两个 target，并 `embed: true` 进主 App 的 PlugIns。
- 构建命令改为带 `-allowProvisioningUpdates`，用独立派生目录 `build/dd-foundation`；README 的 Build 段按事实重写（英文，与该文件一致），并链接回本记录。
- 能力意图写在工程里，而不是只写在 entitlements 文件里：Xcode 从 `TargetAttributes.SystemCapabilities` 读取"这个 target 要哪些能力"，而 XcodeGen 无法表达这一项（它会把嵌套字典写成字符串）。所以 `project.yml` 用 `options.postGenCommand` 在生成之后写这个属性；`cd Remote && xcodegen generate` 因此仍然一次产出自洽的工程。
- 账号侧的作用域被刻意限制在三个 App ID 上：`dev.dsh.Whale`、`dev.dsh.Whale.WhaleWidgets`、`dev.dsh.Whale.WhaleShare`。账号里其它东西（例如 `app.wordbook.ios` 的 profile）一个都没动。

**已经由 `xcodebuild -allowProvisioningUpdates` 在账号侧做成的事实（2026-10-21 实测）：**

| 对象 | 结果 |
|---|---|
| App ID `dev.dsh.Whale` | 已建；Push 能力已生效（profile 里 `aps-environment = development`） |
| App ID `dev.dsh.Whale.WhaleWidgets` / `.WhaleShare` | 已建 |
| profile | 三个 `iOS Team Provisioning Profile: <bundle id>`，有效期 1 年，含本机开发证书与测试设备 |
| App Group | **能力已开，组为空**：三个 profile 的 `com.apple.security.application-groups` 都是 `[]` |

**唯一没做成的一步：App Group 标识符本身。** `xcodebuild` 会建 App ID、能力、设备与 profile，但不会注册 App Group 标识符，于是 profile 带着空组回来，构建停在

```
error: Provisioning profile "iOS Team Provisioning Profile: dev.dsh.Whale" doesn't match
the entitlements file's value for the com.apple.security.application-groups entitlement.
```

这一步必须由人在开发者后台做（步骤写在 [Remote/README.md](../../../../ios/README.md) 的 Build 段）。本记录交付的状态是**带 App Group 声明的诚实失败**，不是能编过的降级版本。

## Alternatives considered

**继续用通配 profile：去掉 App Group、不开 Push。** 落选：那等于把 P1-P3 的能力从地基里删掉——小组件与分享扩展读的就是这个容器，而两个扩展本身就是独立 App ID，通配 profile 一样带不了。为了让构建变绿而删掉能力，是把失败藏起来。

**关掉自动签名，手工管理 profile。** 落选：profile 进不了仓库，换台机器就得手工重装；自动签名至少让"App ID 与能力从工程里长出来"这件事可复现，代价只是需要一次 portal 操作。

**让 `SharedSnapshotStore` 在容器不可用时退回 Documents 目录。** 落选：扩展进程读不到 App 的 Documents，那等于把一个必然静默失败的写路径写进架构。现在容器不在就抛 `containerUnavailable`，主 App 把它记进日志（`SNAP` 行），分享扩展把"不可达"直接显示出来。

**用 App Store Connect API 或第三方工具注册 App Group。** 不可行：App Group 标识符不在 App Store Connect API 的范围内；另一条路（fastlane 的 portal 客户端）要用 Apple ID 密码加二次验证登录，等于替账号持有人登录。这类动作必须由人做，或由人明确授权代做。

## Consequences

- **构建命令变了**：不再能省 `-allowProvisioningUpdates`；派生目录按 lane 分开（`build/dd-foundation`），别和其它 lane 抢产物。README Build 段与 [docs/plan-ios-platform.md](../../../../docs/plan-ios-platform.md) §9 的口径一致。
- **`xcodegen generate` 多了一步后处理**：`options.postGenCommand` 写 `TargetAttributes.SystemCapabilities`。绕过它生成工程，能力记录就丢，签名退回通配 profile 并再次失败。手改 `Whale.xcodeproj` 同理不成立。
- **账号侧还有一步没做**：注册 `group.dev.dsh.Whale` 并挂到三个 App ID。做完之前，真机构建停在签名步骤，这是有意的状态。
- **未证明**：注册之后构建是否一次通过（本轮没做这一步）；真机安装与 `whale://` 深链（设备锁屏，`devicectl` 连续三次回 4016）。另一次受控实验证明过"去掉 App Group 声明后其余链路全通"——三个 target 编过、两个扩展装进 `PlugIns/`、主 App 的 `aps-environment` 进了签名——这说明挡路的只有 App Group 标识符这一个 portal 对象。
- **隐私与作用域**：Push 只改签名，不改行为；没有 `UIBackgroundModes`，也没有后台 socket，[Remote/App/Info.plist](../../../../ios/App/Info.plist) 里那条否决性注释依然成立。
