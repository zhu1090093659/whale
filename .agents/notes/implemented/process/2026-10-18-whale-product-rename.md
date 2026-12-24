# Agent Note: 遥控器改名为 Whale，bundle id 换成一个全新的身份

Status: implemented

## Problem

[Remote/](../../../../ios/) 里那个 iOS 客户端一直叫 DSHRemote，展示名是「DSH Remote」。这个名字把两件事挤在一起：
它既是仓库的代号（DSH），又只是「遥控器」这一角色；而这一角色已经由 [docs/protocol-v1.md](../../../../docs/protocol-v1.md)
定义了完整的线路语义，客户端本身只是它的一个实现。产品侧最终选了 Whale 作为对外名字，并要求**维护者与用户看到的每个
地方都说 Whale**，同时**线路一个字节都不改**：改名不是协议变更，客户端自称仍然是 `ios/0.1`。

这次也顺带把 bundle identifier 从 `dev.dsh.DSHRemote` 换成 `dev.dsh.Whale`——名字换了而标识符留着旧名，会让
装机的包、Keychain 条目和崩溃日志继续指向一个已经不存在的产品。

## Decision

- **产品名与工程名**：`Remote/project.yml` 的 `name`、App 目标、UI 测试目标都改为 `Whale` / `WhaleUITests`；
  `PRODUCT_NAME: Whale`，`PRODUCT_BUNDLE_IDENTIFIER: dev.dsh.Whale`（测试包 `dev.dsh.WhaleUITests`），
  `TEST_TARGET_NAME: Whale`。工程由 `cd Remote && xcodegen generate` 重新生成并提交
  [Remote/Whale.xcodeproj](../../../../ios/Whale.xcodeproj)；旧的 `DSHRemote.xcodeproj` 同一次删除，
  因为树里留第二份能构建的工程，迟早有人构建错那一份。
- **纯产品名的符号跟着改**：`@main` 的 `DSHRemoteApp` → `WhaleApp`，文件同步改名；entitlements 文件
  `DSHRemote.entitlements` → `Whale.entitlements`，其 Keychain access group 改为 `dev.dsh.Whale`。
  描述行为的类型一个都没动。
- **展示名**：`App/Info.plist` 的 `CFBundleDisplayName` 与 `CFBundleName` 都是字面量 `Whale`（后者原来是
  `$(PRODUCT_NAME)`；改成字面量是为了让 plist 自己就能读懂，不再依赖构建设置）。
- **DEBUG 启动参数的命名空间**：`-DSHRemote*` 前缀去掉了旧代号，改成产品名（`-WhaleOrigin`、`-WhaleBoardWrite` 等），
  对应的 `UserDefaults` 键与 UI 测试里用的环境变量同批改；`Automation.swift`、`UITests/` 与 README/验收文档里
  教人怎么敲的命令一起改，否则文档教的是敲不响的参数。
  改名提交当次实际落成的是 `-DWhale*`（首字母 D 从 `DSH` 缩写里漏了下来），随后的机械变更把它规范成 `-Whale*`：
  参数全部照旧换字面量，语义与键位不变。
- **身份字符串**：`SecretStore.appService` 从 `dev.dsh.DSHRemote` 改为 `dev.dsh.Whale`——Keychain service 与
  app 身份一致，代价见 Consequences。
- **门禁**：`scripts/check-structure.sh` 的 `REQUIRED_FILES` 指向 `Remote/Whale.xcodeproj/project.pbxproj`；
  [README.md](../../../../README.md) 与 [Remote/README.md](../../../../ios/README.md) 的名字、工程路径、scheme、
  bundle id、启动参数全部同步。

## Alternatives considered

**保留 bundle id `dev.dsh.DSHRemote`，只改展示名。** 这样老用户的配对凭证与 Keychain 条目原地可继续用，代价是
设备上、日志里、崩溃报告里永远留着一个已经不是名字的名字；改名被要求的是「维护者与用户看到的每个地方」，而
bundle id 恰恰是用户看不到、但所有工具都会看到的那一处。产品明确要求换 id，接受一次性重装。

**保留 `-DSHRemote*` 启动参数前缀，只改产品名。** 那些参数是 DEBUG-only 的驱动入口，不属于产品词汇；但它们在
README 与验收记录里是教人照敲的命令，留着就等于让人继续敲一个已经不属于这个产品的名字。改前缀后 UI 测试与文档
一起改，机械且可验证。

**顺手把 `docs/` 与历史记录里的旧名一并抹掉。** 被否：`docs/ui-liquid-glass*`、`docs/evidence/*` 与
`.agents/notes/**` 记录的是旧名下发生过的事，抹掉就是伪造历史。只在它们给出「今天还要敲」的命令（启动参数、
工程路径、scheme）时改字面量，其余原样保留。

**用 `RemoteKit` 的 `clientName` 也跟着改名以示一致。** 被否：`ProtocolV1.clientName` 是冻结线路的一部分
（`ios/0.1`），改名等于让宿主看到一个它没协商过的客户端标识；产品改名不是协议变更。

## Consequences

- **这是一次重装，不是升级**：新 bundle id 在设备上是一个全新的 app。旧的 `dev.dsh.DSHRemote` 会继续留在
  SpringBoard 上（图标名仍是旧展示名），直到手动删除；两份可以并存。配对凭证存在旧 app 的 Keychain 作用域与
  UserDefaults 里，不会迁移过来，新 app 首次启动是未配对状态，需要重新走一次配对（重新 mint 一次性 token）。
- Keychain service 字符串跟着变成 `dev.dsh.Whale`，旧条目在旧 app 删除后由系统回收；没有迁移代码，也不打算写。
- 启动参数换了命名空间，任何外部脚本/笔记里写死的 `-DSHRemote*` 会静默失效（`UserDefaults` 读不到值，driver
  不启动）；`-DWhale*` 那一版同样不再被读。本仓内已全部改到 `-Whale*`，仓外的东西不在这次范围内。
- 线路不变：`ProtocolV1.clientName` 仍是 `ios/0.1`，宿主不需要跟着发版。
- `Remote/App/DesignSystem.swift` 与其中的颜色 token 一律没碰：主题化是下一趟独立变更，两边同时改会冲突。
- `make check` 的结构门禁是唯一会因旧工程路径而失败的地方，已同步；之后若再改工程路径，记得它也硬编码了一份。
