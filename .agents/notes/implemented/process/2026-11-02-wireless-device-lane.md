# Agent Note: 真机 iOS 调试轨道改为默认无线

Status: implemented

## Problem

真机调试轨道过去只定下「调试与验收只在真机、不用模拟器」，命令使用原始 UDID 直连形式（`00008150-001C225C3EBB401C`，参见 [2026-10-19-device-only-debugging.md](2026-10-19-device-only-debugging.md)）。由于原始 UDID 直连在底层实际依赖 USB 隧道，它让真机链路带上了一个此前未被言明的隐含前提：必须保持 USB 连线。

2026-11-02 08:24 实测触发了该问题：USB 连接掉线后，`xcrun devicectl list devices` 将设备列为 `unavailable`（`connectionProperties.tunnelState = unavailable`）。此时执行 `xcrun devicectl device install app --device 00008150-…` 连续两次报 `CoreDeviceError 4016`（"device is not able to fulfill the requested usage assertion requirements"），整条轨道因 USB 隧道离线而停摆。

然而在同一台设备、同一个时刻，改用 `--device iPhone.coredevice.local` 后，应用安装顺利完成（`exit=0`，输出 `App installed`）；随后执行截图也成功得到 1206×2622 的 PNG 图像；再改用 `--device 00008150-001C225C3EBB401C.coredevice.local` 截图同样成功。实测表明，USB 连接断开并不意味着设备离线，局域网内的 CoreDevice 无线通道依然健康；`xcrun devicectl list devices` 显示的 `unavailable` 仅代表 USB 隧道状态，不能作为设备完全不可用的断线证据。

## Decision

2026-11-02 当场确认：本仓真机调试轨道此后默认走无线（CoreDevice 的 mDNS 名字），不再以「先插线」为前提。

### 1. 核心操作统一采用 UDID 拼接的 mDNS 域名
装机、启动与截图三条命令的 `--device` 参数一律采用稳定且抗改名的 `00008150-001C225C3EBB401C.coredevice.local`，具体命令清单见 [AGENTS.md](../../../../AGENTS.md) 的「调试与验收：真机 iPhone 17 + 折叠形态用 Duo 模拟器」一节，本记录不再重复罗列命令本身。

### 2. 名字选型收敛至 UDID 派生域名
`iPhone.coredevice.local` 与 `00008150-001C225C3EBB401C.coredevice.local` 均出自 `xcrun devicectl list devices --json-output` 的 `connectionProperties.potentialHostnames`。本仓统一采用按 UDID 拼接的域名（`00008150-001C225C3EBB401C.coredevice.local`），因为设备名 `iPhone` 属于可变展示属性，一旦设备被重命名，按名字拼接的域名立即失效；而 UDID 具有硬件不变性，派生的 mDNS 域名不会因设备改名而失效。

### 3. 划定 UI 测试通道边界与排障阶梯
- `xcodebuild test` 的 `-destination` 参数依然只支持原生 UDID（`platform=iOS,id=00008150-001C225C3EBB401C`）。无线环境下该自动化用例通道没有成功读数：2026-11-02 两次尝试均停留在 runner 引导阶段（`exited with code 74 before establishing connection`），此现象与本机既有的 DTX 间歇性问题一致，并非无线独有缺陷。
- 全局 harness 记录（`~/.dsh/harness/ios-device-and-signing.md`）中关于「先改回 USB 重试」的修复阶梯，在本仓此后只作为 code 74 出现时的一次性诊断手段，不再作为真机调试的默认前提。
- 真机验证默认依赖装机、启动、截图三项操作获取闭环证据，UI 测试用例维持可选证据定位。

## Alternatives considered

- **保持 USB 为默认**：落选。2026-11-02 整条轨道因一根线掉线而停摆即是实例。UDID 直连强绑定于 USB 隧道，拔线或 USB 连接断开就会导致命令报 `CoreDeviceError 4016`；将其设为默认不仅保留了物理线缆带来的单点脆弱性，也无法享受局域网无线通道已验证可用的连通性。
- **只用设备名 `iPhone.coredevice.local`**：落选。设备名是可修改的展示属性，一旦在系统中更改设备名称，该域名立即失效，导致所有自动化脚本与调试命令中断。
- **两个名字都写进流程**：落选。同一个事实存在两套命令口径，必然导致后续脚本、文档与使用习惯发生漂移。

## Consequences

- 本仓真机调试脱离对物理 USB 线缆的默认依赖，日常装包、进程启动与截图完全在局域网无线通道下闭环。
- `xcrun devicectl list devices` 中的 `unavailable` 状态不再被作为设备离线误判；若使用原生 UDID 出现不可用错误，首要动作为换用 `00008150-001C225C3EBB401C.coredevice.local` 重试，而非怀疑设备连接或物理重新插拔。
- UI 自动化用例在无线下的局限性被明确记录：因 DTX 间歇性故障可能导致 code 74，不强制要求每轮用例绿灯，验证证据以截屏与应用运行为核心。
- `~/.dsh/harness/ios-device-and-signing.md` 的「插回 USB」仅保留为针对 runner 引导失败的一次性诊断手段。
