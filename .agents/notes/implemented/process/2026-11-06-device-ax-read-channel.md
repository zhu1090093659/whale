# Agent Note: Read-only device accessibility channel via external poki-native helper

Status: implemented

## Problem

真机调试轨道默认走 CoreDevice 无线通道，通过装包、启动与 `devicectl` 截图三步取证，而 `xcodebuild test` 驱动的 `WhaleUITests` 在无线环境下受本机 DTX 间歇性故障影响，多次停在 runner 引导阶段 `code 74`（见 [2026-11-02-wireless-device-lane.md](2026-11-02-wireless-device-lane.md)）。截图只能提供最终像素位图，无法直接获取无障碍角色（role）、未被 UI 省略号截断的完整无障碍标签（label）以及逻辑坐标框（frame）。

第三方工具 `poki` 提供了通过 RemoteXPC `accessibility` 服务直连真机读取无障碍树的预编译二进制 `poki-native`，但存在两项约束：第一，`poki` 采用 `AGPL-3.0-only` 许可证，其源码与预编译产物不能进入本仓库；第二，`poki-native` 的设备发现层强依赖 `usbmuxd`（要求局域网广播 `_apple-mobdev2._tcp.local` 或物理 USB 连接），无法像 `devicectl` 那样直接消费 `_remotepairing._tcp.local`。我们需要在不污染仓库许可证边界、不启动 XCTest runner、也不把截图当数据源的前提下，建立可判定失败分层的真机只读 AX 读取通道。

## Decision

1. **仓库内只保留零依赖调用脚本，AGPL-3.0-only 二进制严格隔离在未跟踪目录**：在仓库新增 [scripts/device-ax.mjs](../../../../scripts/device-ax.mjs)，通过子进程标准输入输出向 `poki-native` 发送单次 `ax_tree` 请求并解析返回 JSON；`poki-v0.1.0-macos-arm64.tar.gz` 及其解包产物全部存放在已被 [.gitignore](../../../../.gitignore) 忽略的 `.scratch/poki/` 下，绝不入库。
2. **直连 `accessibility` 服务只读拉取，不挂载 DDI、不以截图充当数据源**：请求固定为只读 `ax_tree`，不建立 `displayservice` 会话，也不在日常读取前调用 `bin/prepare-device.mjs` 挂载 DDI；`devicectl` 截图仅在取证时作为独立视觉对照件，不作为无障碍树的数据源。
3. **显式划分失败层级并保留无线默认规则**：脚本对 `usbmuxd` 发现层失败（`device not found`）、DDI / UI Automation 不可用、`displayservice` 会话错误与 JSON 解析失败做显式归类；针对该设备上 `foreground_app.bundle_id` 返回 `null` 的已知空缺，通过 `pid` 关联 `devicectl device info processes` 与 `apps` 的安装容器路径做实前台身份；无线状态下因缺少 `_apple-mobdev2._tcp.local` 导致的发现层阻塞按实情记入证据，单次取证经用户当次授权使用一次性 USB 连接完成，不改变 [2026-11-02-wireless-device-lane.md](2026-11-02-wireless-device-lane.md) 与 [AGENTS.md](../../../../AGENTS.md) 中「此后真机调试一律用无线」的仓库规则。通道规格、实测耗时与证据清单见 `docs/evidence/2026-11-06/README.md`。

## Alternatives considered

- **将 `poki-native` 预编译二进制或源码提交进仓库**：落选。`poki` 为 `AGPL-3.0-only` 许可，把二进制或源码纳入版本控制会跨越仓库许可证边界并膨胀工作树；将其留在 [.gitignore](../../../../.gitignore) 忽略的 `.scratch/poki/` 内并由独立脚本经 `stdio` 调用即可满足本机取证需求。
- **继续通过 `xcodebuild test` 启动 XCTest runner 读取界面树**：落选。XCTest 每次需拉起 `dev.dsh.WhaleUITests.xctrunner` 并建立 DTX 会话，不仅耗时长，还会撞上无线轨道下已记录的 `code 74` 引导失败（见 [2026-11-02-wireless-device-lane.md](2026-11-02-wireless-device-lane.md) 与 [2026-10-19-real-device-xctest-readiness.md](../testing/2026-10-19-real-device-xctest-readiness.md)）。
- **用 `devicectl` 截图配合 OCR 或视觉模型替代无障碍树读取**：落选。像素图无法还原被 UI 单行省略号截断的完整文案、无文字纯图标控件的无障碍标签，以及英文无障碍 `label` 与中文界面占位符之间的映射关系；截图只能作为同场景对照件，不能替代 AX 树本身。
- **每次读取前固定执行 `bin/prepare-device.mjs` 挂载 DDI**：落选。`ax_tree` 仅依赖 `accessibility` 服务，不需要 `displayservice`；无条件挂载 DDI 会引入额外的前置步骤与故障面。
- **为迁就 `poki-native` 的 `usbmuxd` 发现机制而将仓库真机轨道改回默认插线**：落选。CoreDevice 无线通道（`_remotepairing._tcp.local`）已能稳定承载装包、启动与截图（见 [2026-11-02-wireless-device-lane.md](2026-11-02-wireless-device-lane.md)）；`_apple-mobdev2._tcp.local` 缺失仅影响依赖 `usbmuxd` 的外部工具发现设备，属于单次取证时向用户申请一次性 USB 连接的例外情形，不应回退全局无线约定。（2026-11-06 拔线实测后修正：这不是「单次例外」，而是该通道的固定形态，见 Consequences 第二条。）

## Consequences

- 仓库新增一条秒级（helper 内部 1 秒出头）的真机只读无障碍树采集入口 [scripts/device-ax.mjs](../../../../scripts/device-ax.mjs)，可在不重签名、不启动 XCTest runner 的情况下获取当前屏幕元素的 role、label 与逻辑点 frame，并将原始响应与耗时自动归档至证据目录。
- 该通道受限于 `poki-native` 的 `usbmuxd` 发现层：当真机在局域网只广播 `_remotepairing._tcp.local` 而不广播 `_apple-mobdev2._tcp.local` 时，无物理 USB 连接会立即在发现层报 `device not found`；脚本会直接点名该层级，避免将其误判为应用或 UI Automation 故障。
- 在该设备上 `foreground_app.bundle_id` 实测为 `null`，调用方确认前台应用身份时不能依赖 `bundle_id` 字段非空，需结合 `pid` 与 `devicectl` 的进程及应用容器信息做交叉核验。
- **无线不可用已成定论（2026-11-06 拔线实测）**：同一时刻 `xcrun devicectl list devices` 仍报 `available (paired)`，而 `idevice_id -n` 为 0、mDNS 只有 `_remotepairing._tcp.local` 2 条 PTR、`_apple-mobdev2._tcp.local` 0 条 PTR；`node scripts/device-ax.mjs --label wireless` 在 17 ms 内停在 `helper/发现层`。两条无线栈互不相通：CoreDevice 走 RemotePairing，usbmuxd 只认 mobdev2。macOS 26/27 的 Finder 设备页已无「在 Wi-Fi 上显示此 iPhone」开关，Mac 侧偏好也没有对应键（`com.apple.AMPDevicesAgent` 仅有 `WirelessBuddyID`），所以这条通道无法靠配置改成无线——它是插线专用，取证时需连 USB。
- **`bundle_id` 为 null 不是本 App 的个案**：复跑时前台换成第三方 App（同花顺 `IHexin`，pid 9466）同样返回 `bundle_id: null` 并给出 50 个元素，说明这是该设备 AX 返回值的固定空缺，与目标 App 无关。
- **正文可读性已验证（2026-11-06 插线复测，`--label expanded-probe`）**：助手消息正文以「一段一个 `StaticText`」进入 AX 树，`label` 完整无截断——同一屏读到 126 字与 94 字两个段落，末句与原始发言逐字一致（UI 只在单行溢出时用省略号，AX 侧保留全文），段落 `frame.height` 为 113.67 / 43.67 pt。此前 25 元素的树读不到正文，是因为列表内容全部折叠、屏幕上本来就没有正文，不是 AX 的能力缺口，也不是解析缺陷。折叠卡片由用户点开后的正文是否同样入树本轮未单独复测（需向真机注入点击），但按同一条渲染即入树的规律应无差别——**这一句是推断，不是实测**。
