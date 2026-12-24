# Agent Note: UITests 的助手收进一个 support 文件，@MainActor 的类除外

Status: implemented

## Problem

`Remote/UITests` 有 18 个被跟踪文件、7076 行，里面全是能单独跑的 `*UITests.swift`，没有一个共享 support 文件。于是每个用例类要「截一张图、起个名字、留成永久附件」时，只能在自己的文件里重写一遍同样的六行：

```swift
private func shot(_ name: String) {
  let attachment = XCTAttachment(screenshot: app.screenshot())
  attachment.name = name
  attachment.lifetime = .keepAlways
  add(attachment)
}
```

这段正文曾经有 15 份逐字相同的副本（`ComposerUITests.swift` 一个文件里放了四个用例类，所以它自己占三份），合计 90 行。

同一种抄写还发生在另一个助手上：读 `ProcessInfo` 启动变量的 `variable(_:)` 有 6 份，其中 5 份返回 trim 后的值，`LiveCardPushUITests` 那 1 份返回原值。同一个「取一个启动变量」的动作，两套语义并存，谁都没坏，所以没有门禁会指出它。

代价不在行数，在改动的时候：附件命名规则、或者「失败时把 `app.debugDescription` 一起附上」这种改动，曾经要在 15 个地方各来一次。`variable` 已经证明这种改动会做漏——它是 5:1，且没有任何一条用例红过。

## Decision

新增 UITestSupport.swift (`Remote/UITests/UITestSupport.swift`, retired)，放两条协议和它们的扩展：

- `WhaleUITestApp` 要求 `var app: XCUIApplication! { get }`，扩展在 `Self: XCTestCase` 上给出 `shot(_:)`。15 份副本里有 14 份合成这一份，正文逐字搬：`lifetime = .keepAlways` 与 `add(attachment)` 都没有动。
- `WhaleUITestStartup` 没有要求，扩展给出 `static func variable(_ name: String, trim: Bool = true) -> String?`。6 份副本合成这一份：5 份 trim 版本走默认值，`LiveCardPushUITests` 的 3 处调用点写明 `trim: false`，保留它返回原值的行为。

16 个用例类在类声明上各加一致性声明（`: XCTestCase, WhaleUITestApp`，需要启动变量的再加 `, WhaleUITestStartup`），共 21 处。目击者的 `var app: XCUIApplication!` 必须去掉 `private`——编译器要求 property 'app' must be declared internal because it matches a requirement in internal protocol——所以 16 处声明从 `private var app` 变成 `var app`，属性仍然留在各自的类里。除 `LiveCardPushUITests` 的 3 处 `trim: false` 与 `TurnsHistoryUITests` 里一处原本没写 `Self.` 的调用改成 `Self.variable(...)` 之外，调用点不动。

`LiveCardPushUITests` 是唯一的例外，它留着自己的 6 行 `shot`。那个类本来就标了 `@MainActor`（文件头写着为什么），而 main actor 隔离的存储属性不能目击非隔离的协议要求，编译器报 conformance of 'LiveCardPushUITests' to protocol 'WhaleUITestApp' crosses into main actor-isolated code（#ConformanceIsolation）。它的启动变量仍然来自 `WhaleUITestStartup`——那条协议不对 `app` 提任何要求，所以它照样遵循。

拆成两条协议，是因为 `SessionPerformanceUITests` 驱动多个应用（`launchApp()` 的返回值各不相同），没有单一的 `app` 能当协议目击者，它只需要启动变量。

两条协议都保持非隔离。UI 用例的手写助手因此留在非隔离一侧：`XCTestCase.setUp()` 在 SDK 里是非隔离的，把类标成 `@MainActor` 之后，`setUp()` 体里调用自家的 main actor 助手会被判 `sending 'self' risks causing data races`。这条路试过并回退了，见 `## Alternatives considered`。

[Remote/project.yml](../../../../ios/project.yml) 的 `WhaleUITests` 目标用整目录扫描（`sources: - path: UITests`），所以 spec 不用改。但已提交的 [Whale.xcodeproj/project.pbxproj](../../../../ios/Whale.xcodeproj/project.pbxproj) 是显式文件清单：新增源文件必须重生成一次（`cd Remote && xcodegen generate`），否则 `WhaleUITests` target 里没有这个文件，找不到 `shot` 与 `WhaleUITestApp`，编不过。

`wait(_:_:)` 这次没有合并，6 份留在各自文件里。它们不是同一份正文：AuditRegression 与 SessionHeader 是「超时就 `XCTFail`」，Composer 的三份与 TaskBoard 是「超时后先 `app.tap()` 再等 5 秒」——多一次真实点击，会改变后续断言看到的状态；默认超时也有 60/20/30 三种。合并任何一种都会改掉一部分用例的失败路径，那已经不是机械搬移，所以它留在这里，不假装被做掉了。

## Alternatives considered

- **把助手收进一个 `XCTestCase` 扩展，按 `shot(_:of: app)` 传参**：落选。它要求把一百多处 `shot(` 调用点全部补一个 `of: app`，diff 比删掉的重复还大，而收益相同。协议加扩展让调用点零改动。
- **改成一个 `WhaleUITestCase` 基类，把 `app` 也收上去**：落选。那样 16 个类各自的 `var app` 必须删掉才能不遮蔽基类属性，多 16 处删除，换来的是同一组助手；协议版本把属性留在各自类里。
- **只挂一条协议，把 `variable` 也放在 `WhaleUITestApp` 上**：落选。`SessionPerformanceUITests` 没有单一 `app`，无法满足要求；为了让它合进来而给它加一个没人读的 `app` 属性，是拿状态换去重。
- **只把副本的正文抄成一模一样，仍然文件内各一份**：落选。这正是改动前的样子；`variable` 的两种语义说明「靠人力保持一致」已经失效过一次。
- **连 `wait` 一起合并**：落选。六份有三种正文、三种默认超时，合并会改变失败路径的行为，见 `## Decision` 最后一段。
- **把两条协议和 16 个用例类都标 `@MainActor`**：落选。`XCTestCase.setUp()` 在 SDK 里是非隔离的，标了 `@MainActor` 的类在 `setUp()` 体里调用自家的 main actor 助手会被判 `sending 'self' risks causing data races`，十个类都得改写 `setUp`。实测走到这一步就炸了，于是回退到非隔离一侧。
- **什么都不做**：落选。`make test` 只跑 RemoteKit 包，编译器与门禁都不会看见 UITests 里的重复，这笔账没有别的还法。

## Consequences

- 可重复执行的判据：`grep -rn 'private static func variable' Remote/UITests` 为 0；`grep -rn 'private func shot' Remote/UITests` 只剩 `LiveCardPushUITests.swift` 一处，理由就是上面那条 #ConformanceIsolation。
- 编译判据：`xcodebuild -project Whale.xcodeproj -scheme Whale -sdk iphonesimulator -destination "generic/platform=iOS Simulator" -derivedDataPath build/dd-accept build-for-testing` 退出码 0，日志里没有一条编译器 `error:`。
- 用例覆盖面没有变：删掉的只有声明，没有动任何 `func test`。每条用例的 `app` 仍是 `setUp` 里那个同一个 `XCUIApplication`。
- 目击者的 `app` 必须是 internal，`private` 不被接受——这是访问级别的要求，不是风格问题。16 个类的属性因此各自少了一个 `private`，可见性只在测试 target 内扩散，对 App 没有影响。
- 随 14 份声明一起删掉了 9 处各自的 doc 注释——它们只是同一件事的不同措辞。留下的那一份写在共享扩展上；`LiveCardPushUITests` 那份则写明它为什么不走共享，免得下一个人再试一遍。
- `variable` 的正文此后只有一处，`trim` 是唯一保留的分歧点。再要一种语义就往这个参数上长，不要再抄一份正文。
- `wait` 仍是 6 份，`shot` 与 `variable` 以后的改动不会自动到它那里。统一它之前要先决定失败路径要不要带那一次 `app.tap()`。
- spec 不用改，产物要重生成：`grep -c UITestSupport Remote/Whale.xcodeproj/project.pbxproj` 应 ≥ 1（重生成前是 0）；漏这一步，`WhaleUITests` target 找不到 `shot` 与 `WhaleUITestApp`。
- 别按错方向修：`WireTestSupport.swift` 在 `Remote/Tests/RemoteKitTests/`，走 SwiftPM 目录扫描，重生成后 `grep -c WireTestSupport Remote/Whale.xcodeproj/project.pbxproj` 仍是 0——它出现在 pbxproj 里才是错的。
- 本记录不承诺整套 UITests 的绿：编译通过不等于用例仍绿，真机跑 UI 用例是可选证据，见 [真机已备 XCTest](../testing/2026-10-19-real-device-xctest-readiness.md)。
